package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;
import org.mybatis.spring.annotation.MapperScan;
import org.xianshen.mumirrorb.action.GlossaryRevisionHandler;
import org.xianshen.mumirrorb.mapper.ActionProposalMapper;
import org.xianshen.mumirrorb.common.enums.RecordStatus;
import org.xianshen.mumirrorb.common.enums.RecordMemoryState;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.grpc.gen.EmbeddingProto;
import org.xianshen.mumirrorb.mapper.ChatSearchMapper;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.ChunkEmbeddingJobMapper;
import org.xianshen.mumirrorb.mapper.DailySummaryMapper;
import org.xianshen.mumirrorb.mapper.ProfileSnapshotMapper;
import org.xianshen.mumirrorb.mapper.ProfileStatsMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.mapper.SnapshotInputMapper;
import org.xianshen.mumirrorb.mapper.SettingsMapper;
import org.xianshen.mumirrorb.pojo.DO.Chunk;
import org.xianshen.mumirrorb.pojo.DO.ProfileSnapshot;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.pojo.DO.SnapshotInput;
import org.xianshen.mumirrorb.pojo.DO.UserSettings;
import org.xianshen.mumirrorb.pojo.DTO.ChunkDTO;
import org.xianshen.mumirrorb.pojo.DTO.ActionConfirmDTO;
import org.xianshen.mumirrorb.pojo.DTO.ActionPrepareDTO;
import org.xianshen.mumirrorb.pojo.DTO.RecordDTO;
import org.xianshen.mumirrorb.pojo.DTO.SnapshotSourceRef;
import org.xianshen.mumirrorb.service.impl.ChunkServiceImpl;
import org.xianshen.mumirrorb.service.impl.ActionProposalServiceImpl;
import org.xianshen.mumirrorb.service.impl.ChunkEmbeddingJobServiceImpl;
import org.xianshen.mumirrorb.service.impl.RecordServiceImpl;
import org.xianshen.mumirrorb.service.impl.RecordMemoryLifecycleServiceImpl;
import org.xianshen.mumirrorb.service.impl.SnapshotLineageService;
import org.xianshen.mumirrorb.service.impl.SummaryServiceImpl;
import org.xianshen.mumirrorb.maintenance.ChunkEmbeddingWorker;

import java.time.OffsetDateTime;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * PostgreSQL/MyBatis integration coverage for record AI authorization.
 *
 * <p>Run with MIRROR_TEST_DB_URL, MIRROR_TEST_DB_USERNAME and MIRROR_TEST_DB_PASSWORD.
 * Each test uses a Spring-managed transaction and rolls its fixture rows back.</p>
 */
@EnabledIfEnvironmentVariable(named = "MIRROR_TEST_DB_URL", matches = "^jdbc:postgresql:.*$")
@SpringBootTest(
        classes = RecordAiAuthorizationDatabaseTest.TestApplication.class,
        properties = {
                "spring.main.web-application-type=none",
                "spring.datasource.type=org.springframework.jdbc.datasource.DriverManagerDataSource"
        }
)
@ActiveProfiles("test")
@Transactional
class RecordAiAuthorizationDatabaseTest {

    @Autowired
    private RecordMapper recordMapper;

    @Autowired
    private ChunkMapper chunkMapper;

    @Autowired
    private ChunkEmbeddingJobMapper chunkEmbeddingJobMapper;

    @Autowired
    private ChatSearchMapper chatSearchMapper;

    @Autowired
    private ProfileSnapshotMapper profileSnapshotMapper;

    @Autowired
    private SnapshotInputMapper snapshotInputMapper;

    @Autowired
    private ProfileStatsMapper profileStatsMapper;

    @Autowired
    private DailySummaryMapper dailySummaryMapper;

    @Autowired
    private ActionProposalMapper actionProposalMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("MIRROR_TEST_DB_URL"));
        registry.add("spring.datasource.username", () -> System.getenv("MIRROR_TEST_DB_USERNAME"));
        registry.add("spring.datasource.password", () -> System.getenv("MIRROR_TEST_DB_PASSWORD"));
    }

    @Test
    void createWithoutAiRequestPersistsRecordOnlyAuthorization() {
        UUID userId = createUser();
        RecordDTO dto = new RecordDTO();
        dto.setContent("database authorization fixture");

        RecordServiceImpl service = service(mock(AiGrpcClient.class));
        var created = service.create(dto, userId);
        Record persisted = recordMapper.selectById(created.getId());

        assertNotNull(persisted);
        assertEquals(RecordStatus.RECORD_ONLY, persisted.getStatus());
        assertFalse(persisted.getAiProcessingAuthorized());
        assertEquals(0, persisted.getProcessingVersion());
    }

    @Test
    void confirmDisablePersistSeparateApprovalsAndRemoveDisabledMemoryFromSearch() {
        UUID userId = createUser();
        Record record = createReviewingRecord(userId);
        Chunk memoryChunk = createChunk(userId, record.getId(), "approved memory",
                Map.of("contentType", "learning"));
        Chunk todoChunk = createChunk(userId, record.getId(), "separately approved todo",
                Map.of("contentType", "todo"));
        ProfileSnapshot snapshot = ProfileSnapshot.builder()
                .userId(userId)
                .snapshotType("manual")
                .invalidated(false)
                .createdAt(OffsetDateTime.now())
                .build();
        profileSnapshotMapper.insert(snapshot);

        AiGrpcClient aiGrpcClient = mock(AiGrpcClient.class);
        EmbeddingProto.EmbedResponse.Builder embedding = EmbeddingProto.EmbedResponse.newBuilder()
                .setDimension(1024)
                .setModelName("integration-test");
        for (int i = 0; i < 1024; i++) embedding.addVector(i == 0 ? 1.0f : 0.0f);
        when(aiGrpcClient.embed(eq(userId), anyString())).thenReturn(embedding.build());
        SnapshotLineageService lineage = new SnapshotLineageService(profileSnapshotMapper);
        RecordMemoryLifecycleServiceImpl lifecycle = new RecordMemoryLifecycleServiceImpl(recordMapper, chunkMapper,
                chunkEmbeddingJobMapper, lineage, mock(ApplicationEventPublisher.class));
        ChunkEmbeddingJobServiceImpl embeddingJobs = new ChunkEmbeddingJobServiceImpl(chunkEmbeddingJobMapper,
                chunkMapper, recordMapper, lifecycle);
        RecordServiceImpl service = service(aiGrpcClient, embeddingJobs);

        service.confirmReview(record.getId(), userId,
                List.of(memoryChunk.getId()), List.of(todoChunk.getId()), List.of());

        Chunk pendingMemory = chunkMapper.selectById(memoryChunk.getId());
        assertTrue(pendingMemory.getAiMemoryApproved());
        assertNull(pendingMemory.getEmbedding());
        assertEquals("pending", pendingMemory.getEmbeddingStatus());
        assertEquals(RecordMemoryState.PENDING, recordMapper.selectById(record.getId()).getMemoryState());
        assertTrue(chunkMapper.searchBySimilarity(userId, vectorLiteral(), 10).isEmpty());
        assertTrue(chatSearchMapper.searchStructured(userId, null, null, null, null, null, 10).isEmpty());
        assertTrue(chatSearchMapper.searchSemantic(userId, vectorLiteral(), false, 30.0, null, 10).isEmpty());
        assertTrue(chunkMapper.selectLookbackChunks(userId, null, null, 0).isEmpty());
        verify(aiGrpcClient, never()).embed(any(), any());
        new ChunkEmbeddingWorker(embeddingJobs, aiGrpcClient).processDueJobs();
        // This test is wrapped in an outer rollback transaction, so its AFTER_COMMIT listener is deferred.
        lifecycle.onInitialIndexComplete(userId, record.getId(), recordMapper.selectById(record.getId()).getProcessingVersion());

        Chunk approvedMemory = chunkMapper.selectById(memoryChunk.getId());
        Chunk approvedTodo = chunkMapper.selectById(todoChunk.getId());
        assertEquals(RecordMemoryState.READY, recordMapper.selectById(record.getId()).getMemoryState());
        assertTrue(approvedMemory.getAiMemoryApproved());
        assertNotNull(approvedMemory.getEmbedding());
        assertEquals(1024, approvedMemory.getEmbedding().size());
        assertFalse(approvedTodo.getAiMemoryApproved());
        assertTrue(approvedTodo.getTodoApproved());
        assertNull(approvedTodo.getEmbedding());
        assertEquals(List.of(memoryChunk.getId()), chunkMapper.searchBySimilarity(
                        userId, vectorLiteral(), 10).stream().map(Chunk::getId).toList());
        assertEquals(List.of(record.getId()), chatSearchMapper.searchStructured(
                        userId, null, null, null, null, null, 10).stream()
                .map(result -> result.getRecordId()).toList());
        assertEquals(List.of(record.getId()), chatSearchMapper.searchSemantic(
                        userId, vectorLiteral(), false, 30.0, null, 10).stream()
                .map(result -> result.getRecordId()).toList());
        assertEquals(List.of(memoryChunk.getId()), chunkMapper.selectLookbackChunks(
                        userId, null, null, 0).stream().map(Chunk::getId).toList());

        assertThrows(org.xianshen.mumirrorb.common.exception.BusinessException.class,
                () -> service.confirmReview(record.getId(), userId, List.of(), List.of(), List.of()));
        Record stillReadonly = recordMapper.selectById(record.getId());
        Chunk stillApproved = chunkMapper.selectById(memoryChunk.getId());
        assertEquals(RecordMemoryState.READY, stillReadonly.getMemoryState());
        assertEquals("authorization review fixture", stillReadonly.getContent());
        assertTrue(stillApproved.getAiMemoryApproved());
        assertEquals("approved memory", stillApproved.getSegment());

        lifecycle.disable(userId, record.getId(), stillReadonly.getProcessingVersion());

        Chunk revokedMemory = chunkMapper.selectById(memoryChunk.getId());
        assertEquals(RecordMemoryState.DISABLED, recordMapper.selectById(record.getId()).getMemoryState());
        assertEquals("authorization review fixture", recordMapper.selectById(record.getId()).getContent());
        assertEquals("approved memory", revokedMemory.getSegment());
        assertFalse(revokedMemory.getAiMemoryApproved());
        assertNull(revokedMemory.getEmbedding());
        assertTrue(chunkMapper.searchBySimilarity(userId, vectorLiteral(), 10).isEmpty());
        assertTrue(chatSearchMapper.searchStructured(userId, null, null, null, null, null, 10).isEmpty());
        assertTrue(chatSearchMapper.searchSemantic(userId, vectorLiteral(), false, 30.0, null, 10).isEmpty());
        assertTrue(chunkMapper.selectLookbackChunks(userId, null, null, 0).isEmpty());
        assertTrue(profileSnapshotMapper.selectById(snapshot.getId()).getInvalidated());
    }

    @Test
    void editingApprovedChunkPersistsRevocationAndClearsStaleDerivedFields() {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        Chunk chunk = Chunk.builder()
                .userId(userId)
                .recordId(record.getId())
                .content("immutable original content")
                .segment("previous approved segment")
                .classifiedSegment("previous approved segment")
                .metadata(Map.of("contentType", "learning"))
                .aiMemoryApproved(true)
                .todoApproved(false)
                .embedding(embeddingValues())
                .createdAt(OffsetDateTime.now())
                .build();
        chunkMapper.insert(chunk);
        ProfileSnapshot snapshot = trackedSnapshot(userId, "uses approved chunk");
        profileSnapshotMapper.insert(snapshot);
        snapshotInputMapper.insertAll(snapshot.getId(), List.of(SnapshotInput.builder()
                .inputKind("chunk").inputId(chunk.getId()).inputRole("stats").build()));
        Chunk beforeEdit = chunkMapper.selectById(chunk.getId());
        chunkEmbeddingJobMapper.insertIfNoActiveVersion(chunk.getId(), userId,
                beforeEdit.getContentVersion(), "pending-fixture-hash");

        ChunkDTO edit = new ChunkDTO();
        edit.setSegment("edited segment");
        new ChunkServiceImpl(chunkMapper, recordMapper, new SnapshotLineageService(profileSnapshotMapper),
                mock(AiGrpcClient.class), new ChunkEmbeddingJobServiceImpl(chunkEmbeddingJobMapper, chunkMapper))
                .update(chunk.getId(), edit, userId);

        Chunk persisted = chunkMapper.selectById(chunk.getId());
        assertEquals("edited segment", persisted.getSegment());
        assertNull(persisted.getClassifiedSegment());
        assertFalse(persisted.getAiMemoryApproved());
        assertNull(persisted.getEmbedding());
        assertEquals("cancelled", chunkEmbeddingJobMapper.findLatest(chunk.getId(), userId).getStatus());
        assertTrue(chunkMapper.searchBySimilarity(userId, vectorLiteral(), 10).isEmpty());
        ProfileSnapshot invalidated = profileSnapshotMapper.selectById(snapshot.getId());
        assertTrue(invalidated.getInvalidated());
        assertEquals("approved_chunk_edited", invalidated.getInvalidatedReason());
    }

    @Test
    void deletingApprovedChunkInvalidatesItsDependentArchiveBeforeRemovingSource() {
        UUID userId = createUser();
        Record record = createReviewingRecord(userId);
        Chunk chunk = Chunk.builder()
                .userId(userId)
                .recordId(record.getId())
                .content("approved source")
                .segment("approved source")
                .aiMemoryApproved(true)
                .createdAt(OffsetDateTime.now())
                .build();
        chunkMapper.insert(chunk);
        ProfileSnapshot snapshot = trackedSnapshot(userId, "uses removed chunk");
        profileSnapshotMapper.insert(snapshot);
        snapshotInputMapper.insertAll(snapshot.getId(), List.of(SnapshotInput.builder()
                .inputKind("chunk").inputId(chunk.getId()).inputRole("stats").build()));

        new ChunkServiceImpl(chunkMapper, recordMapper, new SnapshotLineageService(profileSnapshotMapper),
                mock(AiGrpcClient.class), new ChunkEmbeddingJobServiceImpl(chunkEmbeddingJobMapper, chunkMapper))
                .delete(chunk.getId(), userId);

        assertNull(chunkMapper.selectById(chunk.getId()));
        ProfileSnapshot invalidated = profileSnapshotMapper.selectById(snapshot.getId());
        assertTrue(invalidated.getInvalidated());
        assertEquals("chunk_removed", invalidated.getInvalidatedReason());
    }

    @Test
    void archivedSnapshotKeepsBodyAndDependencyTombstoneWithoutSourceForeignKey() {
        UUID userId = createUser();
        ProfileSnapshot snapshot = ProfileSnapshot.builder()
                .userId(userId)
                .snapshotType("monthly")
                .periodMonth("2026-09")
                .overallSummary("archive body")
                .embedding(embeddingValues())
                .invalidated(true)
                .createdAt(OffsetDateTime.now())
                .build();
        profileSnapshotMapper.insert(snapshot);

        long physicallyRemovedRecordId = Long.MAX_VALUE;
        snapshotInputMapper.insertAll(snapshot.getId(), List.of(SnapshotInput.builder()
                .inputKind("record")
                .inputId(physicallyRemovedRecordId)
                .inputRole("stats")
                .build()));

        ProfileSnapshot persisted = profileSnapshotMapper.selectById(snapshot.getId());
        assertEquals("archive body", persisted.getOverallSummary());
        assertTrue(persisted.getInvalidated());
        assertEquals(1024, persisted.getEmbedding().size());
        List<SnapshotInput> inputs = snapshotInputMapper.selectBySnapshotId(snapshot.getId());
        assertEquals(1, inputs.size());
        assertEquals(physicallyRemovedRecordId, inputs.get(0).getInputId());
    }

    @Test
    void sourceQueriesReturnIdsForTheExactAuthorizedInputs() {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        Chunk chunk = Chunk.builder()
                .userId(userId)
                .recordId(record.getId())
                .content("approved learning source")
                .segment("approved learning source")
                .metadata(Map.of("contentType", "learning", "title", "学习来源"))
                .aiMemoryApproved(true)
                .todoApproved(true)
                .createdAt(record.getCreatedAt())
                .build();
        chunkMapper.insert(chunk);
        jdbcTemplate.update("UPDATE records SET memory_state = 'READY' WHERE id = ? AND user_id = ?", record.getId(), userId);
        jdbcTemplate.update("UPDATE chunks SET embedding = ?::vector, embedding_status = 'ready' WHERE id = ? AND user_id = ?",
                vectorLiteral(), chunk.getId(), userId);
        jdbcTemplate.update("""
                INSERT INTO todo_registry (user_id, title, current_status, source_chunk_id)
                VALUES (?, ?, 'not_started', ?)
                """, userId, "待办来源", chunk.getId());

        OffsetDateTime since = record.getCreatedAt().minusDays(1);
        OffsetDateTime until = record.getCreatedAt().plusDays(1);
        SnapshotSourceRef statsRecord = SnapshotSourceRef.builder()
                .inputKind("record").inputId(record.getId()).inputRole("stats").build();
        SnapshotSourceRef statsChunk = SnapshotSourceRef.builder()
                .inputKind("chunk").inputId(chunk.getId()).inputRole("stats").build();
        assertTrue(profileStatsMapper.selectStatsSourceRefs(userId, since, until).containsAll(
                List.of(statsRecord, statsChunk)));
        assertTrue(profileStatsMapper.selectRecentLearningSourceRefs(userId).containsAll(List.of(
                SnapshotSourceRef.builder().inputKind("record").inputId(record.getId())
                        .inputRole("learning").build(),
                SnapshotSourceRef.builder().inputKind("chunk").inputId(chunk.getId())
                        .inputRole("learning").build())));
        assertTrue(profileStatsMapper.selectTodoSourceRefs(userId).containsAll(List.of(
                SnapshotSourceRef.builder().inputKind("record").inputId(record.getId())
                        .inputRole("todo").build(),
                SnapshotSourceRef.builder().inputKind("chunk").inputId(chunk.getId())
                        .inputRole("todo").build())));

        Map<String, Object> correction = chunkMapper.selectCorrectionIndex(userId, since, until).get(0);
        assertEquals(record.getId(), ((Number) correction.get("recordId")).longValue());
        assertEquals(chunk.getId(), ((Number) correction.get("chunkId")).longValue());
    }

    @Test
    void dailySummaryRevalidatesSourcesAfterModelAndBeforeReadingHistory() {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        Chunk chunk = createChunk(userId, record.getId(), "已确认的日记原句。".repeat(20), Map.of());
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        LocalDate yesterday = LocalDate.now(shanghai).minusDays(1);
        jdbcTemplate.update("""
                UPDATE records SET memory_state = 'READY', index_policy_version = 1, created_at = ?
                WHERE id = ?
                """, yesterday.atTime(12, 0).atZone(shanghai).toOffsetDateTime(), record.getId());
        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = true WHERE id = ?", chunk.getId());

        SettingsMapper settings = mock(SettingsMapper.class);
        var configured = new UserSettings();
        configured.setAiApiKey("fixture-only");
        when(settings.selectOne(any())).thenReturn(configured);
        AiGrpcClient ai = mock(AiGrpcClient.class);
        when(ai.chatBlocking(eq(userId), any())).thenAnswer(call -> {
            assertTrue(call.<org.xianshen.mumirrorb.grpc.gen.MirrorChatProto.ChatRequest>getArgument(1).getDailyDiaryRecap());
            jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = false WHERE id = ?", chunk.getId());
            return "本次生成时来源已撤权";
        }).thenReturn("新的日报");
        var summary = new SummaryServiceImpl(dailySummaryMapper, recordMapper, chunkMapper, settings, ai,
                new com.fasterxml.jackson.databind.ObjectMapper(), new SnapshotLineageService(profileSnapshotMapper));

        assertNull(summary.generateForUser(userId, yesterday, false));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM records WHERE user_id=? AND source='system'", Integer.class, userId));

        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = true WHERE id = ?", chunk.getId());
        var report = summary.generateForUser(userId, yesterday, false);
        assertNotNull(report);
        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = false WHERE id = ?", chunk.getId());
        assertTrue(summary.list(userId, yesterday.toString()).isEmpty());

        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = true, segment = ?, content_version = 2 WHERE id = ?",
                "妈妈没说她不回来吃饭。", chunk.getId());
        assertEquals("妈妈没说她不回来吃饭。", summary.generateForUser(userId, yesterday, true).getContent());
        verify(ai, times(2)).chatBlocking(eq(userId), any());
    }

    @Test
    void glossaryRevisionConfirmsThroughStoredCardOnceAndKeepsThePriorMeaning() {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        Chunk chunk = createChunk(userId, record.getId(), "小蓝现在指通勤自行车", Map.of());
        jdbcTemplate.update("UPDATE records SET memory_state='READY', index_policy_version=1 WHERE id=?", record.getId());
        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved=true WHERE id=?", chunk.getId());
        long termId = jdbcTemplate.queryForObject("""
                INSERT INTO user_terms(user_id, term, description, status, origin)
                VALUES (?, '小蓝', '旧雨伞', 'confirmed', 'manual') RETURNING id
                """, Long.class, userId);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var actions = new ActionProposalServiceImpl(actionProposalMapper,
                List.of(new GlossaryRevisionHandler(jdbcTemplate, json)));
        var draft = json.createObjectNode().put("termId", termId).put("baseVersion", 1)
                .put("description", "通勤自行车").put("sourceRecordId", record.getId()).put("sourceChunkId", chunk.getId())
                .put("sourceContentVersion", 1).put("expiresAt", OffsetDateTime.now().plusDays(1).toString());
        draft.putArray("aliases");
        var card = actions.prepare(userId, new ActionPrepareDTO("glossary.revise", draft, "first", null, null));
        var competing = actions.prepare(userId, new ActionPrepareDTO("glossary.revise", draft, "competing", null, null));
        assertEquals("旧雨伞", jdbcTemplate.queryForObject("SELECT description FROM user_terms WHERE id=?", String.class, termId));
        assertEquals("SUCCEEDED", actions.confirm(userId, card.getId(), new ActionConfirmDTO(1, "confirm")).getState());
        assertEquals("SUCCEEDED", actions.confirm(userId, card.getId(), new ActionConfirmDTO(1, "retry")).getState());
        assertThrows(org.xianshen.mumirrorb.common.exception.BusinessException.class,
                () -> actions.confirm(userId, competing.getId(), new ActionConfirmDTO(1, "too-late")));
        assertEquals(List.of("旧雨伞", "通勤自行车"), jdbcTemplate.queryForList(
                "SELECT description FROM user_term_versions WHERE term_id=? ORDER BY version", String.class, termId));
    }

    @Test
    void softDeleteInvalidatesOnlyDependentSnapshotsAndTheirDescendants() {
        UUID userA = createUser();
        UUID userB = createUser();
        Record deletedSource = createDoneRecord(userA);
        ProfileSnapshot direct = trackedSnapshot(userA, "direct dependent");
        ProfileSnapshot descendant = trackedSnapshot(userA, "descendant");
        ProfileSnapshot unrelated = trackedSnapshot(userA, "unrelated");
        ProfileSnapshot legacy = trackedSnapshot(userA, "legacy without lineage");
        legacy.setLineageTracked(false);
        ProfileSnapshot otherUser = trackedSnapshot(userB, "other user");
        profileSnapshotMapper.insert(direct);
        profileSnapshotMapper.insert(descendant);
        profileSnapshotMapper.insert(unrelated);
        profileSnapshotMapper.insert(legacy);
        profileSnapshotMapper.insert(otherUser);
        snapshotInputMapper.insertAll(direct.getId(), List.of(SnapshotInput.builder()
                .inputKind("record").inputId(deletedSource.getId()).inputRole("stats").build()));
        snapshotInputMapper.insertAll(descendant.getId(), List.of(SnapshotInput.builder()
                .inputKind("snapshot").inputId(direct.getId()).inputRole("parent").build()));

        service(mock(AiGrpcClient.class)).softDelete(deletedSource.getId(), userA);

        assertTrue(profileSnapshotMapper.selectById(direct.getId()).getInvalidated());
        assertTrue(profileSnapshotMapper.selectById(descendant.getId()).getInvalidated());
        assertEquals("record_deleted", profileSnapshotMapper.selectById(direct.getId()).getInvalidatedReason());
        assertEquals("legacy_untracked_source_change",
                profileSnapshotMapper.selectById(legacy.getId()).getInvalidatedReason());
        assertFalse(profileSnapshotMapper.selectById(unrelated.getId()).getInvalidated());
        assertFalse(profileSnapshotMapper.selectById(otherUser.getId()).getInvalidated());
    }

    private ProfileSnapshot trackedSnapshot(UUID userId, String summary) {
        return ProfileSnapshot.builder()
                .userId(userId)
                .snapshotType("manual")
                .overallSummary(summary)
                .invalidated(false)
                .lineageTracked(true)
                .versionNo(1)
                .isCurrent(true)
                .createdAt(OffsetDateTime.now())
                .build();
    }

    private UUID createUser() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, username, password_hash) VALUES (?, ?, ?)",
                userId, "db-it-" + userId, "integration-only");
        return userId;
    }

    @Test
    void todoAndLegacyPlanFiltersFindBothCategoriesBeforeAndAfterMigration() throws Exception {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        createChunk(userId, record.getId(), "old plan", Map.of("contentType", "plan"));
        createChunk(userId, record.getId(), "new todo", Map.of("contentType", "todo"));
        jdbcTemplate.update("UPDATE records SET memory_state = 'READY' WHERE id = ?", record.getId());
        jdbcTemplate.update("UPDATE chunks SET ai_memory_approved = TRUE, embedding_status = 'ready', embedding = ?::vector WHERE record_id = ?",
                vectorLiteral(), record.getId());
        for (boolean migrated : List.of(false, true)) {
            if (migrated) jdbcTemplate.execute(new org.springframework.core.io.ClassPathResource("db/migration-v13-plan-to-todo.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
            for (String type : List.of("todo", "plan")) {
                assertEquals(2, chatSearchMapper.searchStructured(userId, type, null, null, null, null, 10).size());
                assertEquals(2, chunkMapper.searchBySimilarityWithFilter(userId, vectorLiteral(), type, 10).size());
                assertEquals(2, chatSearchMapper.searchHybrid(userId, vectorLiteral(), type, null, null,
                        null, null, false, 30.0, null, 10).size());
            }
        }
    }

    @Test
    void planMigrationPreservesRecordContentsMetadataAndTodoRelationshipsAndCanRepeat() throws Exception {
        UUID userId = createUser();
        Record record = createDoneRecord(userId);
        Map<String, Object> metadata = Map.of("contentType", "plan", "title", "旧计划标题",
                "taskStatus", "in_progress", "userTags", List.of("开发"));
        Chunk oldPlan = createChunk(userId, record.getId(), "旧计划正文", metadata);
        Chunk other = createChunk(userId, record.getId(), "学习正文", Map.of("contentType", "learning"));
        Record vaultRecord = createDoneRecord(userId);
        jdbcTemplate.update("UPDATE records SET source = 'vault' WHERE id = ?", vaultRecord.getId());
        Chunk vault = createChunk(userId, vaultRecord.getId(), "文件计划正文", Map.of("contentType", "plan"));
        jdbcTemplate.update("INSERT INTO todo_registry(user_id, title, current_status, source_chunk_id) VALUES (?, ?, 'in_progress', ?)",
                userId, "已登记的旧计划", oldPlan.getId());
        String beforeChunk = jdbcTemplate.queryForObject("SELECT (to_jsonb(c) - 'metadata')::text FROM chunks c WHERE id = ?", String.class, oldPlan.getId());
        String beforeTodo = jdbcTemplate.queryForObject("SELECT to_jsonb(t)::text FROM todo_registry t WHERE source_chunk_id = ?", String.class, oldPlan.getId());
        var resource = new org.springframework.core.io.ClassPathResource("db/migration-v13-plan-to-todo.sql");
        assertTrue(resource.exists(), "A deployable migration must accompany the category change");
        String migration = resource.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        jdbcTemplate.execute(migration);
        jdbcTemplate.execute(migration);
        Map<String, Object> expectedMetadata = new java.util.HashMap<>(metadata);
        expectedMetadata.put("contentType", "todo");
        assertEquals(expectedMetadata, chunkMapper.selectById(oldPlan.getId()).getMetadata());
        assertEquals(beforeChunk, jdbcTemplate.queryForObject("SELECT (to_jsonb(c) - 'metadata')::text FROM chunks c WHERE id = ?", String.class, oldPlan.getId()));
        assertEquals(beforeTodo, jdbcTemplate.queryForObject("SELECT to_jsonb(t)::text FROM todo_registry t WHERE source_chunk_id = ?", String.class, oldPlan.getId()));
        assertEquals("learning", chunkMapper.selectById(other.getId()).getMetadata().get("contentType"));
        assertEquals("plan", chunkMapper.selectById(vault.getId()).getMetadata().get("contentType"));
        assertEquals(record.getContent(), recordMapper.selectById(record.getId()).getContent());
    }

    private Record createReviewingRecord(UUID userId) {
        Record record = Record.builder()
                .userId(userId)
                .content("authorization review fixture")
                .source("user")
                .status(RecordStatus.REVIEWING)
                .aiProcessingAuthorized(true)
                .processingVersion(1)
                .userReviewed(false)
                .createdAt(OffsetDateTime.now())
                .updatedAt(OffsetDateTime.now())
                .build();
        recordMapper.insert(record);
        return record;
    }

    private Record createDoneRecord(UUID userId) {
        Record record = Record.builder()
                .userId(userId)
                .content("approved memory edit fixture")
                .source("user")
                .status(RecordStatus.DONE)
                .aiProcessingAuthorized(true)
                .processingVersion(1)
                .userReviewed(true)
                .createdAt(OffsetDateTime.now())
                .updatedAt(OffsetDateTime.now())
                .build();
        recordMapper.insert(record);
        return record;
    }

    private Chunk createChunk(UUID userId, Long recordId, String segment, Map<String, Object> metadata) {
        Chunk chunk = Chunk.builder()
                .userId(userId)
                .recordId(recordId)
                .content(segment)
                .segment(segment)
                .classifiedSegment(segment)
                .metadata(metadata)
                .aiMemoryApproved(false)
                .todoApproved(false)
                .createdAt(OffsetDateTime.now())
                .build();
        chunkMapper.insert(chunk);
        return chunk;
    }

    private RecordServiceImpl service(AiGrpcClient aiGrpcClient) {
        return service(aiGrpcClient, new ChunkEmbeddingJobServiceImpl(chunkEmbeddingJobMapper, chunkMapper));
    }

    private RecordServiceImpl service(AiGrpcClient aiGrpcClient, ChunkEmbeddingJobServiceImpl embeddingJobs) {
        ApplicationContext applicationContext = mock(ApplicationContext.class);
        TodoRegistryService todoRegistryService = mock(TodoRegistryService.class);
        when(applicationContext.getBean(TodoRegistryService.class)).thenReturn(todoRegistryService);
        return new RecordServiceImpl(recordMapper, chunkMapper, new SnapshotLineageService(profileSnapshotMapper),
                mock(ApplicationEventPublisher.class), aiGrpcClient, applicationContext,
                embeddingJobs);
    }

    private String vectorLiteral() {
        return "[1" + ",0".repeat(1023) + "]";
    }

    private List<Float> embeddingValues() {
        return java.util.stream.IntStream.range(0, 1024)
                .mapToObj(i -> i == 0 ? 1.0f : 0.0f)
                .toList();
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @MapperScan("org.xianshen.mumirrorb.mapper")
    static class TestApplication {
    }
}
