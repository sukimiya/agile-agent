package io.github.sukimiya.agileagent.memory.items;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;

import io.github.sukimiya.agileagent.memory.MemoryProperties;
import io.github.sukimiya.agileagent.memory.MemoryScope;
import io.github.sukimiya.agileagent.memory.recall.MemorySettingsService;
import reactor.core.publisher.Mono;

/**
 * User memory inventory overview ({@code user_memory_profiles}). The stored text is the full overview: a
 * mechanical render of ACTIVE user-level items, or the full text a consolidation opportunity wrote. It is not
 * cut to {@code app.memory.profile.max-tokens}. A per-message selection is made later and is not written back.
 * {@code authored} marks a model-written overview so a later item rebuild does not replace it with a render.
 */
@Component
public class ProfileService {

    private final DatabaseClient db;
    private final MemoryItemRepository items;
    private final MemorySettingsService settings;
    private final ProfileCache cache;

    public ProfileService(DatabaseClient db, MemoryItemRepository items, MemorySettingsService settings,
            ProfileCache cache, MemoryProperties props) {
        if (props == null) {
            throw new IllegalArgumentException("memory properties are required");
        }
        this.db = db;
        this.items = items;
        this.settings = settings;
        this.cache = cache;
    }

    /** Empty when cross-conversation is off (no read). */
    public Mono<Optional<Profile>> current(MemoryScope scope) {
        return settings.crossConversationEnabled(scope).flatMap(on -> {
            if (!on) {
                return Mono.just(Optional.empty());
            }
            return loadStored(scope, true).flatMap(opt -> {
                if (opt.isEmpty()) {
                    return Mono.just(Optional.empty());
                }
                var row = opt.get().profile();
                return cache.get(scope, row.version())
                        .map(Optional::of)
                        .switchIfEmpty(Mono.defer(() -> cache.put(row).thenReturn(Optional.of(row))));
            });
        });
    }

    /** The stored overview text, including when cross-conversation is off. Empty when there is no valid row. */
    public Mono<String> storedOverview(MemoryScope scope) {
        return loadStored(scope, true).map(opt -> opt.map(stored -> stored.profile().content()).orElse(""));
    }

    /**
     * Rebuilds a mechanical overview from ACTIVE user-level items, in full. No-op empty content when
     * cross-conversation is off (does not write). A model-written overview is left as stored.
     */
    public Mono<Profile> rebuild(MemoryScope scope) {
        return settings.crossConversationEnabled(scope).flatMap(on -> {
            if (!on) {
                return Mono.just(new Profile(scope, "", 0, 0));
            }
            return loadStored(scope, true).flatMap(existing -> {
                if (existing.isPresent() && existing.get().authored()) {
                    var profile = existing.get().profile();
                    return cache.invalidate(scope).then(cache.put(profile)).thenReturn(profile);
                }
                return items.findActiveUserLevel(scope).collectList().flatMap(list -> {
                    String content = render(list);
                    long builtThrough = list.stream().mapToLong(MemoryItem::revision).sum();
                    return upsert(scope, content, builtThrough, false)
                            .flatMap(profile -> cache.invalidate(scope).then(cache.put(profile)).thenReturn(profile));
                });
            });
        });
    }

    /**
     * Stores the overview a consolidation opportunity wrote, in full. This does not clip to a token cap and does
     * not depend on the cross-conversation switch.
     */
    public Mono<Profile> replaceOverview(MemoryScope scope, String content) {
        String text = content == null ? "" : content.strip();
        return items.findActiveUserLevel(scope).collectList().flatMap(list -> {
            long builtThrough = list.stream().mapToLong(MemoryItem::revision).sum();
            return upsert(scope, text, builtThrough, true)
                    .flatMap(profile -> cache.invalidate(scope).then(cache.put(profile)).thenReturn(profile));
        });
    }

    /**
     * After a user forgot or deleted an item: a mechanical overview is re-rendered in full from the remaining
     * ACTIVE user-level items; a model-written overview loses lines that still contain the forgotten or deleted
     * text and is not replaced by a shortened copy of itself. Derived index notes that contain that text are
     * cleared. Without a snapshot only the cache is invalidated.
     */
    public Mono<Void> refreshSnapshot(MemoryScope scope) {
        return loadStored(scope, true).flatMap(opt -> {
            if (opt.isEmpty()) {
                return cache.invalidate(scope);
            }
            return Mono.zip(items.findActiveUserLevel(scope).collectList(), removedTexts(scope))
                    .flatMap(t -> {
                        var active = t.getT1();
                        var removed = t.getT2();
                        String next;
                        boolean authored;
                        if (!opt.get().authored()) {
                            next = render(active);
                            authored = false;
                        } else {
                            next = excise(opt.get().profile().content(), removed);
                            if (next.isBlank() && !active.isEmpty()) {
                                next = render(active);
                                authored = false;
                            } else {
                                authored = true;
                            }
                        }
                        long builtThrough = active.stream().mapToLong(MemoryItem::revision).sum();
                        return clearNotes(scope, removed)
                                .then(upsert(scope, next, builtThrough, authored))
                                .flatMap(profile -> cache.invalidate(scope).then(cache.put(profile)));
                    });
        }).then();
    }

    /**
     * Soft-deletes the snapshot ({@code is_valid = 0}, row and text kept, never read) and drops its cache entry
     * (user "delete my profile"). A later rebuild reuses the row with a higher version.
     */
    public Mono<Void> softDelete(MemoryScope scope) {
        return db.sql("UPDATE user_memory_profiles SET is_valid = 0, authored = 0, updated_at = CURRENT_TIMESTAMP(6)"
                        + " WHERE tenant_id = :tenantId AND subject = :subject")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .fetch().rowsUpdated()
                .then(cache.invalidate(scope));
    }

    public Mono<Void> invalidateCache(MemoryScope scope) {
        return cache.invalidate(scope);
    }

    private Mono<Optional<Stored>> loadStored(MemoryScope scope, boolean validOnly) {
        return db.sql("SELECT content, version, built_through, authored FROM user_memory_profiles"
                        + " WHERE tenant_id = :tenantId AND subject = :subject"
                        + (validOnly ? " AND is_valid = 1" : ""))
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> new Stored(new Profile(scope, row.get("content", String.class),
                        ((Number) row.get("version")).longValue(),
                        ((Number) row.get("built_through")).longValue()), truth(row.get("authored"))))
                .one()
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty());
    }

    private static boolean truth(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return false;
    }

    private Mono<Profile> upsert(MemoryScope scope, String content, long builtThrough, boolean authored) {
        return loadStored(scope, false).flatMap(opt -> {
            int flag = authored ? 1 : 0;
            if (opt.isEmpty()) {
                return db.sql("INSERT INTO user_memory_profiles (tenant_id, subject, content, version, built_through,"
                                + " authored, updated_at) VALUES (:tenantId, :subject, :content, 1, :built, :authored,"
                                + " CURRENT_TIMESTAMP(6))")
                        .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                        .bind("content", content).bind("built", builtThrough).bind("authored", flag)
                        .fetch().rowsUpdated()
                        .thenReturn(new Profile(scope, content, 1, builtThrough));
            }
            long next = opt.get().profile().version() + 1;
            return db.sql("UPDATE user_memory_profiles SET content = :content, version = :version,"
                            + " built_through = :built, authored = :authored, is_valid = 1,"
                            + " updated_at = CURRENT_TIMESTAMP(6)"
                            + " WHERE tenant_id = :tenantId AND subject = :subject")
                    .bind("content", content).bind("version", next).bind("built", builtThrough)
                    .bind("authored", flag).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                    .fetch().rowsUpdated()
                    .thenReturn(new Profile(scope, content, next, builtThrough));
        });
    }

    private Mono<List<String>> removedTexts(MemoryScope scope) {
        return db.sql("SELECT content FROM memory_items WHERE tenant_id = :tenantId AND subject = :subject"
                        + " AND status IN ('FORGOTTEN', 'DELETED')")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> row.get("content", String.class))
                .all()
                .filter(text -> text != null && text.strip().length() >= 2)
                .map(String::strip)
                .collectList();
    }

    private Mono<Void> clearNotes(MemoryScope scope, List<String> removed) {
        if (removed.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("SELECT id, derived_note FROM memory_chunks WHERE tenant_id = :tenantId AND subject = :subject"
                        + " AND derived_note IS NOT NULL AND is_valid = 1")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> new Note(row.get("id", String.class), row.get("derived_note", String.class)))
                .all()
                .filter(note -> containsAny(note.text(), removed))
                .concatMap(note -> db.sql("UPDATE memory_chunks SET derived_note = NULL WHERE id = :id"
                                + " AND tenant_id = :tenantId AND subject = :subject")
                        .bind("id", note.id()).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                        .fetch().rowsUpdated())
                .then();
    }

    /** Drops lines that contain a forgotten or deleted item's text. The remaining lines are not shortened. */
    static String excise(String overview, List<String> removed) {
        if (overview == null || overview.isBlank()) {
            return "";
        }
        var needles = removed.stream().filter(text -> text != null && text.strip().length() >= 2)
                .map(String::strip).toList();
        if (needles.isEmpty()) {
            return overview.strip();
        }
        var kept = new ArrayList<String>();
        for (String line : overview.split("\\R", -1)) {
            if (!containsAny(line, needles)) {
                kept.add(line);
            }
        }
        return String.join("\n", kept).strip();
    }

    private static boolean containsAny(String text, List<String> needles) {
        if (text == null) {
            return false;
        }
        for (var needle : needles) {
            if (needle != null && !needle.isBlank() && text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** Segmented profile text (偏好 / 身份 / 进行中 / 约束 / 其他). The full text is kept. */
    static String render(List<MemoryItem> items) {
        var sections = new LinkedHashMap<String, List<String>>();
        sections.put("偏好", new ArrayList<>());
        sections.put("身份", new ArrayList<>());
        sections.put("进行中", new ArrayList<>());
        sections.put("约束", new ArrayList<>());
        sections.put("其他", new ArrayList<>());
        for (var item : items) {
            String section = sectionFor(item.itemType());
            sections.get(section).add("- " + item.content().strip());
        }
        var sb = new StringBuilder();
        for (var e : sections.entrySet()) {
            if (e.getValue().isEmpty()) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append('[').append(e.getKey()).append("]\n");
            for (var line : e.getValue()) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString().strip();
    }

    private static String sectionFor(String itemType) {
        String t = itemType == null ? "" : itemType.trim().toUpperCase(Locale.ROOT);
        return switch (t) {
            case "PREFERENCE", "PREF" -> "偏好";
            case "IDENTITY", "ROLE", "PERSONA" -> "身份";
            case "IN_PROGRESS", "TASK", "PROJECT" -> "进行中";
            case "CONSTRAINT", "RULE", "LIMIT" -> "约束";
            default -> "其他";
        };
    }

    private record Stored(Profile profile, boolean authored) {}

    private record Note(String id, String text) {}
}
