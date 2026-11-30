package io.github.sukimiya.agileagent.memory.dream;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.sukimiya.agileagent.memory.ConversationRepository;
import io.github.sukimiya.agileagent.memory.MemoryMetrics;
import io.github.sukimiya.agileagent.memory.MemoryProperties;
import io.github.sukimiya.agileagent.memory.MemoryScope;
import io.github.sukimiya.agileagent.memory.MemoryTestFixture;
import io.github.sukimiya.agileagent.memory.MemoryTestStack;
import io.github.sukimiya.agileagent.memory.SourceType;
import io.github.sukimiya.agileagent.memory.context.TokenEstimator;
import io.github.sukimiya.agileagent.memory.items.ItemStatus;
import io.github.sukimiya.agileagent.memory.items.MemoryItemRepository;
import io.github.sukimiya.agileagent.memory.items.MemoryItemSourceRepository;
import io.github.sukimiya.agileagent.memory.items.ProfileService;
import io.github.sukimiya.agileagent.memory.items.ProfileCache;
import io.github.sukimiya.agileagent.memory.jobs.ConsolidationQuota;
import io.github.sukimiya.agileagent.memory.jobs.JobType;
import io.github.sukimiya.agileagent.memory.jobs.MemoryJobQueue;
import io.github.sukimiya.agileagent.memory.jobs.MemoryJobWorker;
import io.github.sukimiya.agileagent.memory.recall.ChunkRepository;
import io.github.sukimiya.agileagent.memory.recall.MemorySettingsService;
import io.github.sukimiya.agileagent.service.LlmClient;
import io.github.sukimiya.agileagent.util.NonBlockingIds;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;

class AutoDreamJobHandlerTest {

    static final Duration WAIT = Duration.ofSeconds(15);
    static final MemoryScope ALICE = MemoryTestStack.ALICE;
    static final ObjectMapper JSON = new ObjectMapper();

    MemoryTestFixture fixture;
    MemoryProperties props;
    MemoryMetrics metrics;
    MemoryItemRepository items;
    ProfileService profiles;
    MemoryJobQueue queue;
    MemoryJobWorker worker;
    AutoDreamJobHandler handler;
    final List<String> llmOutputs = new CopyOnWriteArrayList<>();
    final List<List<LlmClient.Message>> seen = new CopyOnWriteArrayList<>();
    String conversation;
    String userMsgId;
    String userPayload;

    protected MemoryTestFixture newFixture() {
        return MemoryTestFixture.h2();
    }

    @BeforeEach
    void setUp() throws Exception {
        fixture = newFixture();
        props = new MemoryProperties();
        props.getAutoDream().setEnabled(true);
        props.getConsolidation().setDailyTokenLimit(1_000_000);
        props.getProfile().setMaxTokens(40);
        metrics = new MemoryMetrics(new SimpleMeterRegistry());
        var db = fixture.databaseClient();
        items = new MemoryItemRepository(db);
        var sources = new MemoryItemSourceRepository(db);
        var cache = new ProfileCache(null, props);
        var settings = new MemorySettingsService(db, cache);
        profiles = new ProfileService(db, items, settings, cache, props);
        var quota = new ConsolidationQuota(db, props, metrics);
        queue = new MemoryJobQueue(db);
        worker = new MemoryJobWorker(db, () -> false, quota, props, metrics);
        LlmClient llm = new LlmClient() {
            @Override
            public Flux<LlmEvent> chatStream(List<Message> messages, List<ToolDefinition> tools) {
                return chatStream(messages, tools, new CallOptions(null));
            }

            @Override
            public Flux<LlmEvent> chatStream(List<Message> messages, List<ToolDefinition> tools, CallOptions options) {
                seen.add(List.copyOf(messages));
                String text = llmOutputs.isEmpty() ? "{\"decision\":\"NO_CHANGE\"}" : llmOutputs.getFirst();
                return Flux.just(new LlmEvent.Completed(text), new LlmEvent.Usage(11, 7, 18));
            }
        };
        handler = new AutoDreamJobHandler(db, fixture.connectionFactory(), new AutoDreamProgress(db), items, sources,
                profiles, settings, tenant -> reactor.core.publisher.Mono.just(
                        new AutoDreamJobHandler.DreamModel(llm, "fake-model")),
                worker, props, metrics, quota);
        conversation = seed();
    }

    private String seed() throws Exception {
        var c = NonBlockingIds.uuid();
        fixture.jdbc().update("INSERT INTO sessions (id, tenant_id, user_id, title, revision, created_at, updated_at)"
                + " VALUES (?,?,?,'t',1,CURRENT_TIMESTAMP(6),CURRENT_TIMESTAMP(6))",
                c, ALICE.tenantId(), ALICE.subject());
        fixture.jdbc().update("INSERT INTO chat_turns (id, tenant_id, subject, conversation_id, request_hash, status,"
                + " fence, created_at, updated_at, finished_at) VALUES ('turn-d',?,?,?,'hash','COMPLETED',1,"
                + " TIMESTAMPADD(MINUTE,-10,CURRENT_TIMESTAMP(6)), CURRENT_TIMESTAMP(6),"
                + " TIMESTAMPADD(MINUTE,-10,CURRENT_TIMESTAMP(6)))",
                ALICE.tenantId(), ALICE.subject(), c);
        userMsgId = "msg-d-user";
        userPayload = JSON.writeValueAsString(LlmClient.Message.user("我的工号是 W-5518，请用中文回答。"));
        fixture.jdbc().update("INSERT INTO chat_messages (id, tenant_id, subject, conversation_id, turn_id, sequence,"
                + " role, source_type, payload, created_at, updated_at) VALUES (?,?,?,?, 'turn-d', 1, 'user', ?, ?,"
                + " CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))",
                userMsgId, ALICE.tenantId(), ALICE.subject(), c, SourceType.USER_INPUT.name(), userPayload);
        fixture.jdbc().update("INSERT INTO memory_chunks (id, tenant_id, subject, conversation_id, turn_id,"
                + " from_sequence, to_sequence, content, source_types, created_at) VALUES ('chunk-d', ?, ?, ?, 'turn-d',"
                + " 1, 1, ?, 'USER_INPUT', CURRENT_TIMESTAMP(6))",
                ALICE.tenantId(), ALICE.subject(), c, "用户：我的工号是 W-5518，请用中文回答。");
        return c;
    }

    private void enqueue() {
        queue.enqueue(ALICE, conversation, JobType.AUTODREAM, AutoDreamJobHandler.dedupeKey(conversation, 1),
                AutoDreamJobHandler.payload(1)).block(WAIT);
    }

    private String messagePayload(String id) {
        return fixture.jdbc().queryForObject("SELECT payload FROM chat_messages WHERE id = ?", String.class, id);
    }

    private String chunkContent() {
        return fixture.jdbc().queryForObject("SELECT content FROM memory_chunks WHERE id = 'chunk-d'", String.class);
    }

    @Test
    void noChangeCompletesWithoutWritesAndIsNotRetried() {
        enqueue();
        assertThat(worker.runPending(5).block(WAIT)).isEqualTo(1);
        var job = fixture.jdbc().queryForMap("SELECT status, attempts FROM memory_jobs WHERE job_type = 'AUTODREAM'");
        assertThat(job.get("status")).isEqualTo("DONE");
        assertThat(((Number) job.get("attempts")).intValue()).isEqualTo(1);
        assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM memory_items", Integer.class)).isZero();
        assertThat(profiles.storedOverview(ALICE).block(WAIT)).isEmpty();
        assertThat(messagePayload(userMsgId)).isEqualTo(userPayload);
        assertThat(chunkContent()).isEqualTo("用户：我的工号是 W-5518，请用中文回答。");
        assertThat(fixture.jdbc().queryForObject(
                "SELECT dreamed_through_sequence FROM memory_index_progress WHERE conversation_id = ?", Integer.class,
                conversation)).isEqualTo(1);
        assertThat(worker.runPending(5).block(WAIT)).isZero();
        assertThat(seen).hasSize(1);
        assertThat(seen.getFirst().getFirst().content()).contains("什么都不改").contains("NO_CHANGE")
                .doesNotContain("必须合并这些").doesNotContain("必须删除这些");
    }

    @Test
    void unreadableOutputIsRetriedRatherThanTreatedAsNoChange() {
        llmOutputs.add("not-json");
        enqueue();
        assertThat(worker.runPending(5).block(WAIT)).isZero();
        var job = fixture.jdbc().queryForMap("SELECT status, last_error FROM memory_jobs WHERE job_type = 'AUTODREAM'");
        assertThat(job.get("status")).isEqualTo("PENDING");
        assertThat(job.get("last_error")).isEqualTo("InvalidOutputException");
        assertThat(fixture.jdbc().queryForObject(
                "SELECT COUNT(*) FROM memory_index_progress WHERE conversation_id = ?", Integer.class, conversation))
                .isZero();
    }

    @Test
    void writesDerivedResultsWithoutTouchingOriginals() throws Exception {
        var overview = "用户工号是 W-5518，并希望使用中文。" + "完整概要".repeat(40);
        llmOutputs.add(writeJson(overview, "USER_STATED", "工号是 W-5518", userMsgId, "更正后的工号是 W-5518"));
        enqueue();
        assertThat(worker.runPending(5).block(WAIT)).isEqualTo(1);

        assertThat(messagePayload(userMsgId)).isEqualTo(userPayload);
        assertThat(chunkContent()).isEqualTo("用户：我的工号是 W-5518，请用中文回答。");
        assertThat(fixture.jdbc().queryForObject("SELECT derived_note FROM memory_chunks WHERE id = 'chunk-d'",
                String.class)).isEqualTo("更正后的工号是 W-5518");
        var stored = profiles.storedOverview(ALICE).block(WAIT);
        assertThat(stored).isEqualTo(overview.strip());
        assertThat(TokenEstimator.estimate(stored)).isGreaterThan(40);
        var item = fixture.jdbc().queryForMap(
                "SELECT content, assertion, status, conversation_id FROM memory_items");
        assertThat(item.get("content")).isEqualTo("工号是 W-5518");
        assertThat(item.get("assertion")).isEqualTo("USER_STATED");
        assertThat(item.get("status")).isEqualTo("ACTIVE");
        assertThat(item.get("conversation_id")).isEqualTo(conversation);

        var chunks = new ChunkRepository(fixture.databaseClient(),
                new ConversationRepository(fixture.databaseClient(), JSON));
        assertThat(chunks.derivedNotesContaining(ALICE, List.of(conversation), "更正", 5).collectList().block(WAIT))
                .singleElement()
                .satisfies(note -> assertThat(note.note()).contains("W-5518"));
    }

    @Test
    void toolWebAndSummaryAreNotPromotedToUserStated() throws Exception {
        var toolId = message("msg-tool", 2, SourceType.TOOL_RESULT, "工具查到库存 12 件");
        var webId = message("msg-web", 3, SourceType.WEB, "网页上写着用户住在上海");
        var summaryId = message("msg-sum", 4, SourceType.MODEL_SUMMARY, "摘要说用户喜欢咖啡");
        llmOutputs.add(promotionJson(toolId, webId, summaryId));
        enqueue();
        assertThat(worker.runPending(5).block(WAIT)).isEqualTo(1);
        assertThat(fixture.jdbc().queryForObject(
                "SELECT COUNT(*) FROM memory_items WHERE assertion = 'USER_STATED'", Integer.class)).isZero();
        assertThat(fixture.jdbc().queryForObject(
                "SELECT COUNT(*) FROM memory_items WHERE assertion = 'USER_CONFIRMED'", Integer.class)).isZero();
        var inferred = fixture.jdbc().queryForMap(
                "SELECT assertion, content FROM memory_items");
        assertThat(inferred.get("assertion")).isEqualTo("INFERRED");
        assertThat(inferred.get("content").toString()).contains("库存 12 件");
        assertThat(messagePayload(toolId)).contains("工具查到库存 12 件");
    }

    @Test
    void doesNotRestoreDeletedOriginalsOrClosedItems() throws Exception {
        var deletedId = message("msg-deleted", 2, SourceType.USER_INPUT, "这段原文已经被删除不应写回");
        fixture.jdbc().update("UPDATE chat_messages SET is_valid = 0 WHERE id = ?", deletedId);
        var deletedPayload = messagePayload(deletedId);
        var closed = io.github.sukimiya.agileagent.memory.items.MemoryItem.newItem(ALICE, conversation, "FACT",
                "已被用户删除的条目", ItemStatus.DELETED, io.github.sukimiya.agileagent.memory.items.MemoryItem.Assertion.USER_STATED,
                0.5, 0.9, 1, "m", "r");
        items.save(closed).block(WAIT);
        fixture.jdbc().update("UPDATE memory_items SET status = 'DELETED', is_valid = 0 WHERE id = ?", closed.id());

        var root = JSON.createObjectNode();
        root.put("decision", "WRITE");
        root.put("overview", "把这段原文已经被删除不应写回又写进概要");
        var itemsNode = root.putArray("items");
        var created = itemsNode.addObject();
        created.put("itemType", "FACT");
        created.put("content", "这段原文已经被删除不应写回");
        created.put("assertion", "USER_STATED");
        created.putArray("sourceMessageIds").add(deletedId);
        var revived = itemsNode.addObject();
        revived.put("itemType", "FACT");
        revived.put("content", "已被用户删除的条目又回来了");
        revived.put("assertion", "USER_STATED");
        revived.put("targetItemId", closed.id());
        revived.put("expectedRevision", 1);
        revived.putArray("sourceMessageIds").add(userMsgId);
        llmOutputs.add(JSON.writeValueAsString(root));

        enqueue();
        assertThat(worker.runPending(5).block(WAIT)).isEqualTo(1);
        assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM memory_items WHERE content LIKE '%又回来了%'",
                Integer.class)).isZero();
        assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM memory_items WHERE id = ?", Integer.class,
                closed.id())).isEqualTo(1);
        var still = items.findById(ALICE, closed.id()).block(WAIT).orElseThrow();
        assertThat(still.status()).isEqualTo(ItemStatus.DELETED);
        assertThat(still.content()).isEqualTo("已被用户删除的条目");
        assertThat(profiles.storedOverview(ALICE).block(WAIT)).isEmpty();
        assertThat(fixture.jdbc().queryForObject("SELECT is_valid FROM chat_messages WHERE id = ?", Integer.class,
                deletedId)).isZero();
        assertThat(messagePayload(deletedId)).isEqualTo(deletedPayload);
        assertThat(messagePayload(userMsgId)).isEqualTo(userPayload);
    }

    @Test
    void experienceCountComesFromConfiguration() throws Exception {
        props.getAutoDream().setMaxExperiences(1);
        message("msg-newer", 2, SourceType.USER_INPUT, "后来说的另一件事");
        enqueue();
        worker.runPending(5).block(WAIT);
        assertThat(seen).isNotEmpty();
        String body = seen.getFirst().get(1).content();
        assertThat(body).contains("msg-newer").doesNotContain(userMsgId);
    }

    private String message(String id, int sequence, SourceType type, String text) throws Exception {
        var payload = JSON.writeValueAsString(type == SourceType.USER_INPUT
                ? LlmClient.Message.user(text) : LlmClient.Message.assistantText(text));
        fixture.jdbc().update("INSERT INTO chat_messages (id, tenant_id, subject, conversation_id, turn_id, sequence,"
                + " role, source_type, payload, created_at, updated_at) VALUES (?,?,?,?, 'turn-d', ?, ?, ?, ?,"
                + " CURRENT_TIMESTAMP(6), CURRENT_TIMESTAMP(6))",
                id, ALICE.tenantId(), ALICE.subject(), conversation, sequence,
                type == SourceType.USER_INPUT ? "user" : "assistant", type.name(), payload);
        return id;
    }

    private String writeJson(String overview, String assertion, String content, String sourceId, String note)
            throws Exception {
        var root = JSON.createObjectNode();
        root.put("decision", "WRITE");
        root.put("overview", overview);
        ArrayNode items = root.putArray("items");
        ObjectNode item = items.addObject();
        item.put("itemType", "FACT");
        item.put("content", content);
        item.put("assertion", assertion);
        item.putArray("sourceMessageIds").add(sourceId);
        ArrayNode notes = root.putArray("indexNotes");
        ObjectNode index = notes.addObject();
        index.put("chunkId", "chunk-d");
        index.put("note", note);
        return JSON.writeValueAsString(root);
    }

    private String promotionJson(String toolId, String webId, String summaryId) throws Exception {
        var root = JSON.createObjectNode();
        root.put("decision", "WRITE");
        ArrayNode items = root.putArray("items");
        items.add(stated(toolId, "用户说库存 12 件"));
        items.add(stated(webId, "用户住在上海"));
        items.add(stated(summaryId, "用户喜欢咖啡"));
        ObjectNode inferred = items.addObject();
        inferred.put("itemType", "FACT");
        inferred.put("content", "工具曾返回库存 12 件");
        inferred.put("assertion", "INFERRED");
        inferred.putArray("sourceMessageIds").add(toolId);
        return JSON.writeValueAsString(root);
    }

    private ObjectNode stated(String sourceId, String content) {
        ObjectNode item = JSON.createObjectNode();
        item.put("itemType", "FACT");
        item.put("content", content);
        item.put("assertion", "USER_STATED");
        item.putArray("sourceMessageIds").add(sourceId);
        return item;
    }
}
