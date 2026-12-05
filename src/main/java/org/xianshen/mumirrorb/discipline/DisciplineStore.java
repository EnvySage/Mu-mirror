package org.xianshen.mumirrorb.discipline;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.xianshen.mumirrorb.discipline.DisciplineService.DaySummary;
import static org.xianshen.mumirrorb.discipline.DisciplineService.Item;
import static org.xianshen.mumirrorb.discipline.DisciplineService.Repeat;

@Repository
@RequiredArgsConstructor
public class DisciplineStore {
    private final JdbcTemplate db;
    private static final int ARCHIVE_VERSIONS = 100;
    private static final int ARCHIVE_DAYS = 31;
    private static final String PENDING = """
            coalesce(archived_through + 1, valid_from) < ?
            AND (valid_until IS NULL OR coalesce(archived_through + 1, valid_from) < valid_until)
            """;
    private static final RowMapper<Item> ITEM = (rs, n) -> new Item(
            rs.getObject("task_id", UUID.class), rs.getString("title"), Repeat.valueOf(rs.getString("source")),
            rs.getBoolean("completed"), rs.getObject("completed_at", OffsetDateTime.class),
            rs.getBoolean("skipped"), rs.getLong("version"));

    boolean lockOwner(UUID user) {
        return !db.queryForList("SELECT id FROM users WHERE id=? FOR NO KEY UPDATE", UUID.class, user).isEmpty();
    }

    OffsetDateTime actualTime() {
        return db.queryForObject("SELECT clock_timestamp()", (rs, n) -> rs.getObject(1, OffsetDateTime.class));
    }

    List<Item> items(UUID user, LocalDate date, UUID task) {
        return db.query("""
                WITH args AS (SELECT ?::uuid AS owner, ?::date AS day, ?::uuid AS task),
                stored AS (
                    SELECT d.task_id,d.title,d.source,d.completed,d.completed_at,d.skipped,d.version
                    FROM discipline_day_items d,args
                    WHERE d.user_id=args.owner AND d.business_date=args.day
                      AND (args.task IS NULL OR d.task_id=args.task)
                )
                SELECT * FROM stored
                UNION ALL
                SELECT p.task_id,p.title,'DAILY',false,NULL,false,1
                FROM discipline_daily_versions p,args
                WHERE p.user_id=args.owner AND daterange(p.valid_from,p.valid_until) @> args.day
                  AND (args.task IS NULL OR p.task_id=args.task)
                  AND NOT EXISTS (SELECT 1 FROM stored d WHERE d.task_id=p.task_id)
                ORDER BY title,task_id
                """, ITEM, user, date, task);
    }

    void save(UUID user, LocalDate date, Item item) {
        db.update("""
                INSERT INTO discipline_day_items
                    (user_id,business_date,task_id,title,source,completed,completed_at,skipped,version)
                VALUES (?,?,?,?,?,?,?,?,?)
                ON CONFLICT (user_id,business_date,task_id) DO UPDATE SET
                    title=excluded.title,completed=excluded.completed,completed_at=excluded.completed_at,
                    skipped=excluded.skipped,version=excluded.version
                """, user, date, item.id(), item.title(), item.repeat().name(), item.completed(),
                item.completedAt(), item.skipped(), item.version());
    }

    void startPlan(UUID user, UUID task, LocalDate from, String title) {
        db.update("INSERT INTO discipline_daily_versions(user_id,task_id,title,valid_from) VALUES (?,?,?,?)",
                user, task, title, from);
    }

    void stopPlan(UUID user, UUID task, LocalDate from) {
        db.update("DELETE FROM discipline_daily_versions WHERE user_id=? AND task_id=? AND valid_from=?", user, task, from);
        db.update("""
                UPDATE discipline_daily_versions SET valid_until=?
                WHERE user_id=? AND task_id=? AND valid_from<? AND (valid_until IS NULL OR valid_until>?)
                """, from, user, task, from, from);
    }

    List<UUID> pendingOwners(LocalDate today, UUID after) {
        return db.queryForList("""
                SELECT DISTINCT user_id FROM discipline_daily_versions
                WHERE
                """ + PENDING + """
                  AND (?::uuid IS NULL OR user_id > ?::uuid)
                ORDER BY user_id LIMIT 100
                """, UUID.class, today, after, after);
    }

    boolean archive(UUID user, LocalDate today) {
        var versions = db.query("""
                SELECT task_id,valid_from,title,coalesce(archived_through + 1,valid_from) AS first_day,
                       least(valid_until,?::date) AS end_day
                FROM discipline_daily_versions WHERE user_id=? AND
                """ + PENDING + """
                ORDER BY coalesce(archived_through + 1,valid_from),task_id LIMIT ?
                """, (rs, n) -> new ArchiveVersion(rs.getObject("task_id", UUID.class),
                rs.getObject("valid_from", LocalDate.class), rs.getString("title"),
                rs.getObject("first_day", LocalDate.class), rs.getObject("end_day", LocalDate.class)),
                today, user, today, ARCHIVE_VERSIONS);
        boolean more = versions.size() == ARCHIVE_VERSIONS;
        for (var version : versions) {
            LocalDate lastDay = version.firstDay().plusDays(ARCHIVE_DAYS - 1);
            if (lastDay.isBefore(version.endDay().minusDays(1))) {
                more = true;
            } else {
                lastDay = version.endDay().minusDays(1);
            }
            db.update("""
                    INSERT INTO discipline_day_items(user_id,business_date,task_id,title,source)
                    SELECT ?,d::date,?,?,'DAILY'
                    FROM generate_series(?::date::timestamp,?::date::timestamp,interval '1 day') d
                    ON CONFLICT (user_id,business_date,task_id) DO NOTHING
                    """, user, version.task(), version.title(), version.firstDay(), lastDay);
            db.update("""
                    UPDATE discipline_daily_versions SET archived_through=?
                    WHERE user_id=? AND task_id=? AND valid_from=?
                    """, lastDay, user, version.task(), version.validFrom());
        }
        return more;
    }

    List<DaySummary> summaries(UUID user, LocalDate first, LocalDate last) {
        return db.query("""
                WITH dates AS (
                    SELECT d::date AS day
                    FROM generate_series(?::date::timestamp, ?::date::timestamp, interval '1 day') d
                ),
                stored AS (
                    SELECT d.business_date AS day, d.task_id, d.completed, d.skipped
                    FROM discipline_day_items d
                    WHERE d.user_id = ? AND d.business_date BETWEEN ? AND ?
                ),
                effective AS (
                    SELECT s.day, s.completed
                    FROM stored s
                    WHERE NOT s.skipped
                    UNION ALL
                    SELECT dt.day, FALSE AS completed
                    FROM dates dt
                    JOIN discipline_daily_versions p
                      ON p.user_id = ? AND daterange(p.valid_from, p.valid_until) @> dt.day
                    WHERE NOT EXISTS (
                        SELECT 1 FROM stored s
                        WHERE s.day = dt.day AND s.task_id = p.task_id
                    )
                )
                SELECT day,
                       count(*) FILTER (WHERE completed) AS completed,
                       count(*) AS total
                FROM effective
                GROUP BY day
                HAVING count(*) > 0
                ORDER BY day
                """, (rs, n) -> new DaySummary(rs.getObject("day", LocalDate.class),
                rs.getLong("completed"), rs.getInt("total")),
                first, last, user, first, last, user);
    }

    private record ArchiveVersion(UUID task, LocalDate validFrom, String title, LocalDate firstDay, LocalDate endDay) {}
}
