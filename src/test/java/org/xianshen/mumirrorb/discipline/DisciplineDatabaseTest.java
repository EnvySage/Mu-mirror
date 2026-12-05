package org.xianshen.mumirrorb.discipline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.xianshen.mumirrorb.action.DisciplineCompletionHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "MIRROR_TEST_DB_URL", matches = "^jdbc:postgresql:.*$")
class DisciplineDatabaseTest {
    private static JdbcTemplate admin;
    private static JdbcTemplate db;
    private static String schema;
    private static TransactionTemplate tx;
    private final AtomicReference<OffsetDateTime> clock = new AtomicReference<>();
    private DisciplineService discipline;
    private UUID user;
    private static final LocalDate FIRST = LocalDate.parse("2026-12-02");

    @BeforeAll static void database() throws Exception {
        var ds = new DriverManagerDataSource(System.getenv("MIRROR_TEST_DB_URL"),
                System.getenv("MIRROR_TEST_DB_USERNAME"), System.getenv("MIRROR_TEST_DB_PASSWORD"));
        admin = new JdbcTemplate(ds);
        String name = admin.queryForObject("SELECT current_database()", String.class);
        assertTrue(name != null && (name.startsWith("codex_assistant_growth_test_")
                || name.startsWith("codex_discipline_test_")), "Disposable database required");
        schema = "discipline_test_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var properties = new Properties();
        properties.setProperty("currentSchema", schema + ",public");
        ds.setConnectionProperties(properties);
        db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE users (id uuid PRIMARY KEY)");
        String migration = new ClassPathResource("db/migration-v25-daily-discipline.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        db.execute(migration);
        db.execute(migration);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
    }

    @AfterAll static void cleanup() {
        if (schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @BeforeEach void setup() {
        clock.set(OffsetDateTime.parse("2026-12-02T23:59:59+08:00"));
        discipline = new DisciplineService(new DisciplineStore(db), clock::get);
        user = UUID.randomUUID();
        db.update("INSERT INTO users(id) VALUES (?)", user);
    }

    @Test void preservesSnapshotsAcrossMidnightAndArchivesMissedDays() {
        var daily = create("运动一小时", DisciplineService.Repeat.DAILY);
        var once = create("整理房间", DisciplineService.Repeat.ONCE);
        assertEquals(2, discipline.day(user, "today").total());
        tx.execute(s -> discipline.complete(user, FIRST, daily.id(), true, daily.version()));
        tx.execute(s -> discipline.change(user, FIRST, once.id(),
                new DisciplineService.Change(DisciplineService.Scope.TODAY, DisciplineService.Operation.REMOVE,
                        null, once.version(), false)));
        var completed = discipline.day(user, "today").items().get(0);
        tx.execute(s -> discipline.change(user, FIRST, daily.id(),
                new DisciplineService.Change(DisciplineService.Scope.FUTURE, DisciplineService.Operation.RENAME,
                        "散步半小时", completed.version(), false)));
        clock.set(OffsetDateTime.parse("2026-12-03T00:00:00+08:00"));
        assertFalse(discipline.day(user, FIRST.toString()).editable());
        assertEquals(1, discipline.day(user, FIRST.toString()).completed());
        assertEquals("运动一小时", discipline.day(user, FIRST.toString()).items().get(0).title());
        assertThrows(BusinessException.class, () -> tx.execute(s ->
                discipline.complete(user, FIRST, daily.id(), false, completed.version())));
        assertEquals("散步半小时", discipline.day(user, "today").items().get(0).title());
        assertEquals(0, discipline.day(user, "today").completed());
        clock.set(OffsetDateTime.parse("2026-12-06T01:00:00+08:00"));
        assertEquals(1, discipline.day(user, "2026-12-04").total());
        assertEquals(0, discipline.day(user, "2026-12-04").completed());
        while (Boolean.TRUE.equals(tx.execute(s -> discipline.archive(user)))) { }
        assertEquals(5, db.queryForObject("SELECT count(*) FROM discipline_day_items WHERE user_id=?",
                Integer.class, user));
        assertEquals(Boolean.FALSE, tx.execute(s -> discipline.archive(user)));
        assertEquals(0, discipline.day(user, "2026-12-01").total());
    }

    @Test void serializesSameDayWritesAndRechecksClockAfterWaitingForLock() throws Exception {
        var item = create("练琴", DisciplineService.Repeat.DAILY);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> tx.execute(s -> discipline.complete(user, FIRST, item.id(), true, 1L)));
            var second = pool.submit(() -> tx.execute(s -> discipline.complete(user, FIRST, item.id(), true, 1L)));
            assertEquals(2, first.get(10, TimeUnit.SECONDS).version());
            assertEquals(2, second.get(10, TimeUnit.SECONDS).version());
            assertThrows(BusinessException.class, () -> tx.execute(s ->
                    discipline.complete(user, FIRST, item.id(), false, 1L)));
            var queued = new CountDownLatch(1);
            var result = tx.execute(s -> {
                db.queryForObject("SELECT id FROM users WHERE id=? FOR NO KEY UPDATE", UUID.class, user);
                var task = pool.submit(() -> tx.execute(other -> {
                    queued.countDown();
                    return discipline.complete(user, FIRST, item.id(), false, 2L);
                }));
                try { assertTrue(queued.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                clock.set(OffsetDateTime.parse("2026-12-03T00:00:00+08:00"));
                return task;
            });
            assertInstanceOf(BusinessException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class,
                            () -> result.get(10, TimeUnit.SECONDS)).getCause());
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, discipline.day(user, FIRST.toString()).completed());
    }

    @Test void scopesReadsAndWritesAndRequiresTitleResetAcknowledgement() {
        var item = create("练琴", DisciplineService.Repeat.ONCE);
        UUID another = UUID.randomUUID();
        db.update("INSERT INTO users(id) VALUES (?)", another);
        assertEquals(0, discipline.day(another, "today").total());
        assertThrows(BusinessException.class, () -> tx.execute(s ->
                discipline.complete(another, FIRST, item.id(), true, 1L)));
        var done = tx.execute(s -> discipline.complete(user, FIRST, item.id(), true, 1L));
        var rename = new DisciplineService.Change(DisciplineService.Scope.TODAY,
                DisciplineService.Operation.RENAME, "练钢琴", done.version(), false);
        assertThrows(BusinessException.class, () -> tx.execute(s -> discipline.change(user, FIRST, item.id(), rename)));
        tx.execute(s -> discipline.change(user, FIRST, item.id(),
                new DisciplineService.Change(rename.scope(), rename.operation(), rename.title(), rename.expectedVersion(), true)));
        assertEquals("练钢琴", discipline.day(user, "today").items().get(0).title());
        assertEquals(0, discipline.day(user, "today").completed());
        assertThrows(BusinessException.class, () -> discipline.day(user, "2026-02-30"));
        assertThrows(BusinessException.class, () -> discipline.day(user, "2026-12-03"));
    }

    @Test void actionSnapshotSurvivesPersistenceAndRejectsOvernightConfirmation() throws Exception {
        var item = create("运动一小时", DisciplineService.Repeat.DAILY);
        var json = new ObjectMapper();
        var handler = new DisciplineCompletionHandler(discipline, json);
        var payload = json.createObjectNode().put("date", FIRST.toString()).put("itemId", item.id().toString())
                .put("completed", true).put("expectedVersion", item.version());
        var preview = handler.validateAndPreview(user, DisciplineCompletionHandler.KIND, payload);
        var storedVersions = json.readTree(preview.path("targetVersions").toString());
        assertEquals(storedVersions, preview.path("targetVersions"));
        handler.validatePreparation(DisciplineCompletionHandler.KIND, payload, preview);
        tx.execute(s -> discipline.complete(user, FIRST, item.id(), true, 1L));
        assertThrows(BusinessException.class, () -> tx.execute(s ->
                discipline.confirmCompletion(user, FIRST, item.id(), true, 1L)));
        clock.set(OffsetDateTime.parse("2026-12-03T00:00:00+08:00"));
        assertThrows(BusinessException.class, () -> handler.validateAndPreview(user, DisciplineCompletionHandler.KIND, payload));
        assertThrows(BusinessException.class, () -> tx.execute(s ->
                discipline.confirmCompletion(user, FIRST, item.id(), false, 2L)));
        assertEquals(1, discipline.day(user, FIRST.toString()).completed());
    }

    @Test void summarizesMonthCompletionAcrossStoredSkippedAndUnarchivedDays() {
        var daily = create("运动一小时", DisciplineService.Repeat.DAILY);
        var once = create("整理桌面", DisciplineService.Repeat.ONCE);
        tx.execute(s -> discipline.complete(user, FIRST, daily.id(), true, daily.version()));
        tx.execute(s -> discipline.change(user, FIRST, once.id(),
                new DisciplineService.Change(DisciplineService.Scope.TODAY, DisciplineService.Operation.REMOVE,
                        null, once.version(), false)));
        clock.set(OffsetDateTime.parse("2026-12-03T10:00:00+08:00"));
        var secondDay = discipline.day(user, "today");
        var extraOnce = tx.execute(s -> discipline.create(user,
                new DisciplineService.Create("阅读", DisciplineService.Repeat.ONCE, LocalDate.parse("2026-12-03"))));
        tx.execute(s -> discipline.complete(user, LocalDate.parse("2026-12-03"),
                secondDay.items().get(0).id(), true, secondDay.items().get(0).version()));
        clock.set(OffsetDateTime.parse("2026-12-04T10:00:00+08:00"));
        var brief = discipline.brief(user, "2026-12-01", "2026-12-31");
        assertEquals(3, brief.days().size());
        assertEquals(new DisciplineService.DaySummary(LocalDate.parse("2026-12-02"), 1, 1), brief.days().get(0));
        assertEquals(new DisciplineService.DaySummary(LocalDate.parse("2026-12-03"), 1, 2), brief.days().get(1));
        assertEquals(new DisciplineService.DaySummary(LocalDate.parse("2026-12-04"), 0, 1), brief.days().get(2));
        assertTrue(discipline.brief(user, "2027-01-01", "2027-01-31").days().isEmpty());
        assertNotNull(extraOnce);
    }

    private DisciplineService.Item create(String title, DisciplineService.Repeat repeat) {
        return tx.execute(s -> discipline.create(user, new DisciplineService.Create(title, repeat, FIRST)));
    }
}
