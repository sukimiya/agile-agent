package io.github.sukimiya.agileagent.memory.dream;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.connection.R2dbcTransactionManager;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.reactive.TransactionalOperator;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.sukimiya.agileagent.memory.MemoryMetrics;
import io.github.sukimiya.agileagent.memory.MemoryModel.TokenUsage;
import io.github.sukimiya.agileagent.memory.MemoryProperties;
import io.github.sukimiya.agileagent.memory.MemoryScope;
import io.github.sukimiya.agileagent.memory.SourceType;
import io.github.sukimiya.agileagent.memory.ToolRecordSanitizer;
import io.github.sukimiya.agileagent.memory.context.TokenEstimator;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamDecision.IndexNote;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamDecision.InvalidOutputException;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamDecision.ItemWrite;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamMaterials.ClosedItem;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamMaterials.Experience;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamMaterials.IndexView;
import io.github.sukimiya.agileagent.memory.dream.AutoDreamMaterials.ItemView;
import io.github.sukimiya.agileagent.memory.items.ItemStatus;
import io.github.sukimiya.agileagent.memory.items.MemoryItem;
import io.github.sukimiya.agileagent.memory.items.MemoryItemRepository;
import io.github.sukimiya.agileagent.memory.items.MemoryItemSourceRepository;
import io.github.sukimiya.agileagent.memory.items.ProfileService;
import io.github.sukimiya.agileagent.memory.jobs.ClaimedJob;
import io.github.sukimiya.agileagent.memory.jobs.ConsolidationQuota;
import io.github.sukimiya.agileagent.memory.jobs.JobType;
import io.github.sukimiya.agileagent.memory.jobs.MemoryJobWorker;
import io.github.sukimiya.agileagent.memory.judgement.ValidatedAction.SourceRef;
import io.github.sukimiya.agileagent.memory.judgement.WriteGovernance;
import io.github.sukimiya.agileagent.memory.recall.MemorySettingsService;
import io.github.sukimiya.agileagent.memory.storage.MessagePayloadCodec;
import io.github.sukimiya.agileagent.memory.summary.SummaryJobHandler;
import io.github.sukimiya.agileagent.service.LlmClient;
import io.github.sukimiya.agileagent.service.TenantLlmClientResolver;
import io.r2dbc.spi.ConnectionFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * One autoDream opportunity ({@link JobType#AUTODREAM}). The model sees experiences, the derived index, L1 items
 * and the inventory overview, and may write only those derived products or decide to change nothing. A
 * {@code NO_CHANGE} decision completes the job. Original messages are never updated.
 */
@Component
public class AutoDreamJobHandler {

    private static final Logger log = LoggerFactory.getLogger(AutoDreamJobHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<ItemStatus> UPDATABLE = Set.of(ItemStatus.ACTIVE, ItemStatus.CANDIDATE,
            ItemStatus.CONFLICT, ItemStatus.INACTIVE);
    private static final int RESTORE_NEEDLE = 8;

    public record DreamModel(LlmClient client, String model) {}

    private final DatabaseClient db;
    private final TransactionalOperator transactions;
    private final AutoDreamProgress progress;
    private final MemoryItemRepository items;
    private final MemoryItemSourceRepository sources;
    private final ProfileService profiles;
    private final MemorySettingsService settings;
    private final Function<String, Mono<DreamModel>> models;
    private final MemoryProperties props;
    private final MemoryMetrics metrics;
    private final MemoryJobWorker worker;
    private final ConsolidationQuota quota;

    @Autowired
    public AutoDreamJobHandler(DatabaseClient db, ConnectionFactory connectionFactory, AutoDreamProgress progress,
            MemoryItemRepository items, MemoryItemSourceRepository sources, ProfileService profiles,
            MemorySettingsService settings, TenantLlmClientResolver resolver, MemoryJobWorker worker,
            MemoryProperties props, MemoryMetrics metrics, ConsolidationQuota quota) {
        this(db, connectionFactory, progress, items, sources, profiles, settings,
                tenant -> resolver.resolveModel(tenant).zipWith(resolver.resolvePresetAndKey(tenant),
                        (model, preset) -> new DreamModel(model.client(), preset.preset().model())),
                worker, props, metrics, quota);
    }

    public AutoDreamJobHandler(DatabaseClient db, ConnectionFactory connectionFactory, AutoDreamProgress progress,
            MemoryItemRepository items, MemoryItemSourceRepository sources, ProfileService profiles,
            MemorySettingsService settings, Function<String, Mono<DreamModel>> models, MemoryJobWorker worker,
            MemoryProperties props, MemoryMetrics metrics, ConsolidationQuota quota) {
        this.db = db;
        this.transactions = TransactionalOperator.create(new R2dbcTransactionManager(connectionFactory));
        this.progress = progress;
        this.items = items;
        this.sources = sources;
        this.profiles = profiles;
        this.settings = settings;
        this.models = models;
        this.props = props;
        this.metrics = metrics;
        this.worker = worker;
        this.quota = quota;
        if (props.getAutoDream().isEnabled()) {
            worker.register(JobType.AUTODREAM, this::handle);
        }
    }

    public static String dedupeKey(String conversationId, long throughSequence) {
        return "autodream:" + conversationId + ":" + throughSequence;
    }

    public static String payload(long throughSequence) {
        return "{\"throughSequence\":" + throughSequence + "}";
    }

    private Mono<Void> handle(ClaimedJob job) {
        var usageAcc = new long[3];
        return Mono.fromCallable(() -> JSON.readTree(job.payload()).path("throughSequence").asLong(-1))
                .flatMap(through -> through < 0
                        ? Mono.error(new IllegalArgumentException("AUTODREAM payload without throughSequence"))
                        : run(job, through, usageAcc))
                .then(Mono.defer(() -> settle(job.scope().tenantId(), usageAcc)));
    }

    private Mono<Void> settle(String tenantId, long[] usageAcc) {
        if (quota == null || usageAcc[2] <= 0) {
            return Mono.empty();
        }
        return quota.settle(tenantId, props.getConsolidation().getReserveTokens(),
                new TokenUsage(true, usageAcc[0], usageAcc[1], usageAcc[2]));
    }

    private Mono<Void> run(ClaimedJob job, long through, long[] usageAcc) {
        var scope = job.scope();
        String conversationId = job.conversationId();
        return progress.dreamedThrough(scope, conversationId).flatMap(position -> {
            if (position >= through) {
                return Mono.empty();
            }
            return live(scope, conversationId).flatMap(live -> {
                if (!live) {
                    return advance(scope, conversationId, position, through);
                }
                return settings.crossConversationEnabled(scope).flatMap(cross -> models.apply(scope.tenantId())
                        .flatMap(model -> load(scope, conversationId)
                                .flatMap(materials -> call(model, materials, usageAcc)
                                        .flatMap(raw -> apply(scope, conversationId, cross, model.model(), raw))
                                        .then(advance(scope, conversationId, position, through)))));
            });
        });
    }

    private Mono<Void> advance(MemoryScope scope, String conversationId, long expected, long through) {
        return progress.advance(scope, conversationId, expected, through)
                .flatMap(ok -> ok ? Mono.empty() : Mono.error(new IllegalStateException("AUTODREAM watermark moved")));
    }

    private Mono<Boolean> live(MemoryScope scope, String conversationId) {
        return db.sql("SELECT is_valid FROM sessions WHERE id = :id AND tenant_id = :tenantId AND user_id = :subject")
                .bind("id", conversationId).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> ((Number) row.get("is_valid")).intValue() == 1)
                .one()
                .defaultIfEmpty(false);
    }

    Mono<AutoDreamMaterials> load(MemoryScope scope, String conversationId) {
        var dream = props.getAutoDream();
        return experiences(scope, conversationId, dream.getMaxExperiences(), dream.getMaxExperienceTokens())
                .zipWith(index(scope, conversationId, dream.getMaxIndexEntries(), dream.getMaxIndexTokens()))
                .zipWith(itemViews(scope, conversationId, dream.getMaxItems(), dream.getMaxItemTokens()))
                .zipWith(closed(scope, conversationId, dream.getMaxItems()))
                .zipWith(overview(scope, dream.getMaxOverviewTokens()))
                .map(t -> {
                    var experiencesAndIndex = t.getT1().getT1().getT1().getT1();
                    var index = t.getT1().getT1().getT1().getT2();
                    var itemViews = t.getT1().getT1().getT2();
                    var closedItems = t.getT1().getT2();
                    var overview = t.getT2();
                    return new AutoDreamMaterials(experiencesAndIndex, index, itemViews, closedItems,
                            overview.text(), overview.cut());
                });
    }

    private Mono<String> call(DreamModel model, AutoDreamMaterials materials, long[] usageAcc) {
        var options = new LlmClient.CallOptions(props.getAutoDream().getMaxOutputTokens(), true);
        return model.client().chatStream(AutoDreamPrompt.messages(materials), List.of(), options)
                .collectList()
                .map(events -> {
                    String text = "";
                    for (var event : events) {
                        if (event instanceof LlmClient.LlmEvent.Completed completed) {
                            text = completed.fullText() == null ? "" : completed.fullText();
                        } else if (event instanceof LlmClient.LlmEvent.Usage usage && usageAcc != null) {
                            usageAcc[0] += usage.promptTokens();
                            usageAcc[1] += usage.completionTokens();
                            usageAcc[2] += usage.totalTokens();
                        }
                    }
                    return text;
                })
                .defaultIfEmpty("")
                .timeout(props.getAutoDream().getJobTimeout())
                .doOnError(e -> {
                    if (metrics != null) {
                        metrics.autoDreamFailed(e instanceof TimeoutException ? "TIMEOUT" : "MODEL_ERROR");
                    }
                });
    }

    private Mono<Void> apply(MemoryScope scope, String conversationId, boolean cross, String model,
            String raw) {
        AutoDreamDecision decision;
        try {
            decision = AutoDreamDecision.parse(raw);
        } catch (InvalidOutputException e) {
            if (metrics != null) {
                metrics.autoDreamFailed("INVALID_OUTPUT");
            }
            return Mono.error(e);
        }
        if (decision.kind() == AutoDreamDecision.Kind.NO_CHANGE) {
            if (metrics != null) {
                metrics.autoDreamCompleted("NO_CHANGE");
            }
            return Mono.empty();
        }
        return blockedTexts(scope, conversationId).flatMap(blocked -> writeAll(scope, conversationId, cross, model,
                decision, blocked)).doOnSuccess(v -> {
                    if (metrics != null) {
                        metrics.autoDreamCompleted("WRITE");
                    }
                });
    }

    private Mono<Void> writeAll(MemoryScope scope, String conversationId, boolean cross, String model,
            AutoDreamDecision decision, List<String> blocked) {
        int budget = props.getAutoDream().getMaxWrites();
        var steps = new ArrayList<Mono<Void>>();
        int left = budget;
        if (decision.overview() != null) {
            if (left <= 0) {
                reject("OVER_CAP");
            } else {
                steps.add(writeOverview(scope, decision.overview(), blocked));
                left--;
            }
        }
        for (var item : decision.items()) {
            if (left <= 0) {
                reject("OVER_CAP");
                break;
            }
            steps.add(writeItem(scope, conversationId, cross, model, item, blocked));
            left--;
        }
        for (var note : decision.indexNotes()) {
            if (left <= 0) {
                reject("OVER_CAP");
                break;
            }
            steps.add(writeNote(scope, note, blocked));
            left--;
        }
        return Flux.fromIterable(steps).concatMap(step -> step).then()
                .as(transactions::transactional);
    }

    private Mono<Void> writeOverview(MemoryScope scope, String overview, List<String> blocked) {
        String text = ToolRecordSanitizer.sanitize(overview);
        if (WriteGovernance.containsBlockedPii(overview) || WriteGovernance.containsBlockedPii(text)) {
            reject("PII");
            return Mono.empty();
        }
        if (restores(text, blocked)) {
            reject("RESTORES_DELETED");
            return Mono.empty();
        }
        return profiles.replaceOverview(scope, text).then();
    }

    private Mono<Void> writeItem(MemoryScope scope, String conversationId, boolean cross, String model,
            ItemWrite write, List<String> blocked) {
        if (write.content() == null || write.content().isBlank()) {
            reject("CONTENT_REQUIRED");
            return Mono.empty();
        }
        MemoryItem.Assertion assertion;
        try {
            assertion = MemoryItem.Assertion.valueOf(write.assertion().trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            reject("BAD_ASSERTION");
            return Mono.empty();
        }
        String content = ToolRecordSanitizer.sanitize(write.content());
        if (WriteGovernance.containsBlockedPii(write.content()) || WriteGovernance.containsBlockedPii(content)) {
            reject("PII");
            return Mono.empty();
        }
        if (restores(content, blocked)) {
            reject("RESTORES_DELETED");
            return Mono.empty();
        }
        var ids = write.sourceMessageIds() == null ? List.<String>of() : write.sourceMessageIds();
        return loadSources(scope, ids).flatMap(loaded -> {
            if (loaded.rejected() != null) {
                reject(loaded.rejected());
                return Mono.empty();
            }
            boolean userAssertion = assertion == MemoryItem.Assertion.USER_STATED
                    || assertion == MemoryItem.Assertion.USER_CONFIRMED;
            boolean allUser = !loaded.sources().isEmpty()
                    && loaded.sources().stream().allMatch(s -> s.sourceType() == SourceType.USER_INPUT);
            if (userAssertion && !allUser) {
                reject("NON_USER_USER_STATED");
                return Mono.empty();
            }
            if (write.targetItemId() == null) {
                if (loaded.sources().isEmpty()) {
                    reject("SOURCES_REQUIRED");
                    return Mono.empty();
                }
                String itemConversation = cross ? null : conversationId;
                var item = MemoryItem.newItem(scope, itemConversation, safeType(write.itemType()), content,
                        ItemStatus.ACTIVE, assertion, null, WriteGovernance.capConfidence(assertion, null), 0, model,
                        "autodream");
                return items.save(item).then(sources.saveAll(item.id(), loaded.sources()));
            }
            return items.findById(scope, write.targetItemId()).flatMap(opt -> {
                if (opt.isEmpty()) {
                    reject("TARGET_NOT_FOUND");
                    return Mono.empty();
                }
                var current = opt.get();
                if (current.status() == ItemStatus.DELETED || current.status() == ItemStatus.FORGOTTEN
                        || !UPDATABLE.contains(current.status())) {
                    reject("TARGET_CLOSED");
                    return Mono.empty();
                }
                if (write.expectedRevision() == null || current.revision() != write.expectedRevision()) {
                    reject("STALE_REVISION");
                    return Mono.empty();
                }
                return items.casUpdate(scope, current.id(), current.revision(), current.status(), content, assertion,
                        null, "autodream").flatMap(ok -> {
                            if (!ok) {
                                reject("STALE_REVISION");
                                return Mono.empty();
                            }
                            return loaded.sources().isEmpty() ? Mono.empty()
                                    : sources.saveAll(current.id(), loaded.sources());
                        });
            });
        });
    }

    private Mono<Void> writeNote(MemoryScope scope, IndexNote note, List<String> blocked) {
        if (note.chunkId() == null || note.note() == null) {
            reject("NOTE_REQUIRED");
            return Mono.empty();
        }
        String text = ToolRecordSanitizer.sanitize(note.note());
        if (WriteGovernance.containsBlockedPii(note.note()) || WriteGovernance.containsBlockedPii(text)) {
            reject("PII");
            return Mono.empty();
        }
        if (restores(text, blocked)) {
            reject("RESTORES_DELETED");
            return Mono.empty();
        }
        return db.sql("UPDATE memory_chunks SET derived_note = :note WHERE id = :id AND tenant_id = :tenantId"
                        + " AND subject = :subject AND is_valid = 1 AND EXISTS (SELECT 1 FROM sessions se"
                        + " WHERE se.id = memory_chunks.conversation_id AND se.tenant_id = memory_chunks.tenant_id"
                        + " AND se.user_id = memory_chunks.subject AND se.is_valid = 1)")
                .bind("note", text).bind("id", note.chunkId()).bind("tenantId", scope.tenantId())
                .bind("subject", scope.subject())
                .fetch().rowsUpdated()
                .doOnNext(n -> {
                    if (n != 1) {
                        reject("CHUNK_NOT_WRITABLE");
                    }
                })
                .then();
    }

    private void reject(String reason) {
        log.info("memory.autodream rejected reason={}", reason);
        if (metrics != null) {
            metrics.autoDreamRejected(reason);
        }
    }

    private Mono<LoadedSources> loadSources(MemoryScope scope, List<String> ids) {
        if (ids.isEmpty()) {
            return Mono.just(new LoadedSources(List.of(), null));
        }
        return Flux.fromIterable(ids).concatMap(id -> db.sql("SELECT m.id, m.conversation_id, m.source_type, "
                        + MessagePayloadCodec.messageColumns("m") + ", se.is_valid AS session_valid,"
                        + " m.is_valid AS message_valid FROM chat_messages m JOIN sessions se"
                        + " ON se.id = m.conversation_id AND se.tenant_id = m.tenant_id AND se.user_id = m.subject"
                        + MessagePayloadCodec.messageJoin("m")
                        + " WHERE m.id = :id AND m.tenant_id = :tenantId AND m.subject = :subject")
                .bind("id", id).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> {
                    if (((Number) row.get("session_valid")).intValue() != 1
                            || ((Number) row.get("message_valid")).intValue() != 1) {
                        return new LoadedSources(List.of(), "DELETED_SOURCE");
                    }
                    String body = payloadBody(MessagePayloadCodec.messageText(row));
                    String excerpt = body.length() <= 200 ? body : body.substring(0, 200);
                    return new LoadedSources(List.of(new SourceRef(row.get("id", String.class),
                            row.get("conversation_id", String.class),
                            SourceType.valueOf(row.get("source_type", String.class)),
                            ToolRecordSanitizer.sanitize(excerpt))), null);
                })
                .one()
                .defaultIfEmpty(new LoadedSources(List.of(), "SOURCE_MISSING_OR_FOREIGN")))
                .collectList()
                .map(parts -> {
                    var sources = new ArrayList<SourceRef>();
                    for (var part : parts) {
                        if (part.rejected() != null) {
                            return part;
                        }
                        sources.addAll(part.sources());
                    }
                    return new LoadedSources(sources, null);
                });
    }

    private Mono<List<String>> blockedTexts(MemoryScope scope, String conversationId) {
        Mono<List<String>> messages = db.sql("SELECT " + MessagePayloadCodec.messageColumns("m")
                        + " FROM chat_messages m" + MessagePayloadCodec.messageJoin("m")
                        + " WHERE m.conversation_id = :c AND m.tenant_id = :tenantId AND m.subject = :subject"
                        + " AND m.is_valid = 0")
                .bind("c", conversationId).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> payloadBody(MessagePayloadCodec.messageText(row)))
                .all().collectList();
        Mono<List<String>> closed = db.sql("SELECT content FROM memory_items WHERE tenant_id = :tenantId"
                        + " AND subject = :subject AND status IN ('DELETED', 'FORGOTTEN')")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .map((row, meta) -> row.get("content", String.class))
                .all().collectList();
        return messages.zipWith(closed, (a, b) -> {
            var out = new ArrayList<String>();
            out.addAll(a);
            out.addAll(b);
            return out.stream().filter(s -> s != null && s.strip().length() >= RESTORE_NEEDLE).toList();
        });
    }

    private static boolean restores(String text, List<String> blocked) {
        if (text == null || text.isBlank()) {
            return false;
        }
        for (var needle : blocked) {
            if (needle != null && needle.strip().length() >= RESTORE_NEEDLE && text.contains(needle.strip())) {
                return true;
            }
        }
        return false;
    }

    private Mono<List<Experience>> experiences(MemoryScope scope, String conversationId, int maxCount, int maxTokens) {
        return db.sql("SELECT m.id, m.role, m.source_type, " + MessagePayloadCodec.messageColumns("m")
                        + " FROM chat_messages m JOIN sessions se ON se.id = m.conversation_id"
                        + " AND se.tenant_id = m.tenant_id AND se.user_id = m.subject AND se.is_valid = 1"
                        + " JOIN chat_turns t ON t.id = m.turn_id AND t.status = 'COMPLETED'"
                        + MessagePayloadCodec.messageJoin("m")
                        + " WHERE m.conversation_id = :c AND m.tenant_id = :tenantId AND m.subject = :subject"
                        + " AND m.is_valid = 1 ORDER BY m.sequence DESC LIMIT :limit")
                .bind("c", conversationId).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .bind("limit", maxCount)
                .map((row, meta) -> new Experience(row.get("id", String.class),
                        row.get("source_type", String.class), row.get("role", String.class),
                        payloadBody(MessagePayloadCodec.messageText(row))))
                .all()
                .collectList()
                .map(newestFirst -> {
                    var chronological = new ArrayList<Experience>();
                    for (int i = newestFirst.size() - 1; i >= 0; i--) {
                        chronological.add(newestFirst.get(i));
                    }
                    while (chronological.size() > 1 && TokenEstimator.estimate(renderExperiences(chronological))
                            > maxTokens) {
                        chronological.removeFirst();
                    }
                    if (chronological.size() == 1
                            && TokenEstimator.estimate(chronological.getFirst().text()) > maxTokens) {
                        var only = chronological.getFirst();
                        chronological.set(0, new Experience(only.messageId(), only.sourceType(), only.role(),
                                SummaryJobHandler.truncate(only.text(), maxTokens)));
                    }
                    return List.copyOf(chronological);
                });
    }

    private static String renderExperiences(List<Experience> experiences) {
        var sb = new StringBuilder();
        for (var experience : experiences) {
            sb.append(experience.text()).append('\n');
        }
        return sb.toString();
    }

    private Mono<List<IndexView>> index(MemoryScope scope, String conversationId, int maxCount, int maxTokens) {
        return db.sql("SELECT c.id, c.turn_id, c.source_types, c.entities_json, c.derived_note, c.content"
                        + " FROM memory_chunks c JOIN sessions se ON se.id = c.conversation_id"
                        + " AND se.tenant_id = c.tenant_id AND se.user_id = c.subject AND se.is_valid = 1"
                        + " WHERE c.conversation_id = :c AND c.tenant_id = :tenantId AND c.subject = :subject"
                        + " AND c.is_valid = 1 ORDER BY c.to_sequence DESC LIMIT :limit")
                .bind("c", conversationId).bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .bind("limit", maxCount)
                .map((row, meta) -> new IndexView(row.get("id", String.class), row.get("turn_id", String.class),
                        row.get("source_types", String.class), row.get("entities_json", String.class),
                        row.get("derived_note", String.class), row.get("content", String.class)))
                .all().collectList()
                .map(rows -> {
                    var kept = fit(rows, maxTokens, view -> (view.content() == null ? "" : view.content())
                            + (view.note() == null ? "" : view.note()));
                    if (kept.size() == 1 && TokenEstimator.estimate(kept.getFirst().content()) > maxTokens) {
                        var view = kept.getFirst();
                        return List.of(new IndexView(view.chunkId(), view.turnId(), view.sourceTypes(),
                                view.entities(), view.note(),
                                SummaryJobHandler.truncate(view.content() == null ? "" : view.content(), maxTokens)));
                    }
                    return kept;
                });
    }

    private Mono<List<ItemView>> itemViews(MemoryScope scope, String conversationId, int maxCount, int maxTokens) {
        return db.sql("SELECT id, revision, item_type, assertion, status, content FROM memory_items"
                        + " WHERE tenant_id = :tenantId AND subject = :subject AND is_valid = 1"
                        + " AND status IN ('ACTIVE', 'CANDIDATE', 'CONFLICT', 'INACTIVE')"
                        + " AND (conversation_id IS NULL OR conversation_id = :c)"
                        + " ORDER BY updated_at DESC LIMIT :limit")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .bind("c", conversationId).bind("limit", maxCount)
                .map((row, meta) -> new ItemView(row.get("id", String.class),
                        ((Number) row.get("revision")).longValue(), row.get("item_type", String.class),
                        row.get("assertion", String.class), row.get("status", String.class),
                        row.get("content", String.class)))
                .all().collectList()
                .map(rows -> fit(rows, maxTokens, ItemView::content));
    }

    private Mono<List<ClosedItem>> closed(MemoryScope scope, String conversationId, int maxCount) {
        return db.sql("SELECT id, status FROM memory_items WHERE tenant_id = :tenantId AND subject = :subject"
                        + " AND status IN ('DELETED', 'FORGOTTEN')"
                        + " AND (conversation_id IS NULL OR conversation_id = :c)"
                        + " ORDER BY updated_at DESC LIMIT :limit")
                .bind("tenantId", scope.tenantId()).bind("subject", scope.subject())
                .bind("c", conversationId).bind("limit", maxCount)
                .map((row, meta) -> new ClosedItem(row.get("id", String.class), row.get("status", String.class)))
                .all().collectList();
    }

    private Mono<ShownOverview> overview(MemoryScope scope, int maxTokens) {
        return profiles.storedOverview(scope).map(text -> {
            if (text == null || text.isBlank()) {
                return new ShownOverview("", false);
            }
            if (TokenEstimator.estimate(text) <= maxTokens) {
                return new ShownOverview(text, false);
            }
            return new ShownOverview(SummaryJobHandler.truncate(text, maxTokens), true);
        }).defaultIfEmpty(new ShownOverview("", false));
    }

    /** Keeps the newest rows (the list is newest-first) that fit the token budget. */
    private static <T> List<T> fit(List<T> newestFirst, int maxTokens, Function<T, String> text) {
        var kept = new ArrayList<T>();
        long used = 0;
        for (var row : newestFirst) {
            long next = used + TokenEstimator.estimate(text.apply(row));
            if (!kept.isEmpty() && next > maxTokens) {
                break;
            }
            kept.add(row);
            used = next;
            if (used > maxTokens) {
                break;
            }
        }
        return List.copyOf(kept);
    }

    private static String payloadBody(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return "";
        }
        try {
            var node = JSON.readTree(payloadJson);
            var content = node.path("content");
            return content.isMissingNode() || content.isNull() ? "" : content.asText("");
        } catch (Exception e) {
            return "";
        }
    }

    private static String safeType(String itemType) {
        return itemType == null || itemType.isBlank() ? "FACT" : itemType.strip();
    }

    private record LoadedSources(List<SourceRef> sources, String rejected) {}

    private record ShownOverview(String text, boolean cut) {}
}
