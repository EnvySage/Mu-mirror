package org.xianshen.mumirrorb.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.xianshen.mumirrorb.pojo.DO.Chunk;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 每日总结统计 Mapper（设计文档 6.7）
 *
 * <p>昨日记录数 / 类型分布 / 情绪分布 / 活跃时段，供日报 prompt 使用。
 * 全部参数化占位符；口径与画像统计一致（source='user'、未删除、DONE）。</p>
 */
@Mapper
public interface DailySummaryMapper {

    /**
     * 昨日有效记录数
     */
    @Select("""
            SELECT COUNT(*) FROM records r
            WHERE r.user_id = #{userId}::uuid
              AND r.deleted_at IS NULL
              AND r.source = 'user'
              AND r.status = 'done'
              AND EXISTS (SELECT 1 FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id AND c.ai_memory_approved = TRUE AND NULLIF(btrim(c.segment), '') IS NOT NULL
              AND record_ai_is_readable(r.id))
              AND r.created_at >= #{dayStart}
              AND r.created_at < #{dayEnd}
            """)
    long countRecords(@Param("userId") UUID userId,
                      @Param("dayStart") OffsetDateTime dayStart,
                      @Param("dayEnd") OffsetDateTime dayEnd);

    /**
     * 昨日内容类型分布（chunks.metadata.contentType 计数）
     */
    @Select("""
            SELECT c.metadata->>'contentType' AS type,
                   COUNT(*) AS count
            FROM chunks c
            JOIN records r ON r.id = c.record_id AND r.user_id = c.user_id
            WHERE c.user_id = #{userId}::uuid
              AND r.deleted_at IS NULL
              AND r.source = 'user'
              AND r.status = 'done'
              AND c.ai_memory_approved = TRUE AND NULLIF(btrim(c.segment), '') IS NOT NULL
              AND record_ai_is_readable(r.id)
              AND r.created_at >= #{dayStart}
              AND r.created_at < #{dayEnd}
              AND jsonb_exists(c.metadata, 'contentType')
            GROUP BY c.metadata->>'contentType'
            ORDER BY count DESC
            """)
    List<Map<String, Object>> selectTypeStats(@Param("userId") UUID userId,
                                              @Param("dayStart") OffsetDateTime dayStart,
                                              @Param("dayEnd") OffsetDateTime dayEnd);

    /**
     * 昨日情绪分布（metadata.mood 数组展开计数）
     */
    @Select("""
            SELECT m.value AS mood,
                   COUNT(*) AS count
            FROM chunks c
            JOIN records r ON r.id = c.record_id AND r.user_id = c.user_id
            CROSS JOIN LATERAL jsonb_array_elements_text(c.metadata->'mood') AS m(value)
            WHERE c.user_id = #{userId}::uuid
              AND r.deleted_at IS NULL
              AND r.source = 'user'
              AND r.status = 'done'
              AND c.ai_memory_approved = TRUE AND NULLIF(btrim(c.segment), '') IS NOT NULL
              AND record_ai_is_readable(r.id)
              AND r.created_at >= #{dayStart}
              AND r.created_at < #{dayEnd}
              AND jsonb_exists(c.metadata, 'mood')
            GROUP BY m.value
            ORDER BY count DESC
            """)
    List<Map<String, Object>> selectMoodStats(@Param("userId") UUID userId,
                                              @Param("dayStart") OffsetDateTime dayStart,
                                              @Param("dayEnd") OffsetDateTime dayEnd);

    /**
     * 昨日活跃时段（小时分布，Asia/Shanghai）
     */
    @Select("""
            SELECT EXTRACT(HOUR FROM r.created_at AT TIME ZONE 'Asia/Shanghai')::int AS bucket,
                   COUNT(*) AS count
            FROM records r
            WHERE r.user_id = #{userId}::uuid
              AND r.deleted_at IS NULL
              AND r.source = 'user'
              AND r.status = 'done'
              AND EXISTS (SELECT 1 FROM chunks c WHERE c.record_id = r.id AND c.user_id = r.user_id AND c.ai_memory_approved = TRUE AND NULLIF(btrim(c.segment), '') IS NOT NULL
              AND record_ai_is_readable(r.id))
              AND r.created_at >= #{dayStart}
              AND r.created_at < #{dayEnd}
            GROUP BY 1
            ORDER BY 1
            """)
    List<Map<String, Object>> selectHourDistribution(@Param("userId") UUID userId,
                                                     @Param("dayStart") OffsetDateTime dayStart,
                                                     @Param("dayEnd") OffsetDateTime dayEnd);

    /**
     * 昨日登记的未完成待办（<b>registry 口径</b>：todo-status-removal-design.md §11）
     *
     * <p>窗口语义不变（源头记录 {@code r.created_at ∈ [dayStart, dayEnd)}），
     * "未完成"判据由 chunk 快照 {@code taskStatus} 改为 registry 实时 {@code t.current_status}
     * ——日报"待办遗留"要的是"昨天记的、现在还没做完的"，chunk 快照过期即失真。</p>
     *
     * <p>过滤/排序与 {@code ProfileStatsMapper.selectOpenTodos} 同款（registry 主表 +
     * INNER JOIN chunks 排 orphan + records 侧 source='user'/status='done'/未删除）。</p>
     */
    @Select("""
            SELECT t.title AS title,
                   COALESCE(t.notes, c.metadata->>'summary') AS summary
            FROM todo_registry t
            LEFT JOIN chunks c ON c.id = t.source_chunk_id
            LEFT JOIN records r ON r.id = c.record_id AND r.user_id = c.user_id
            WHERE t.user_id = #{userId}::uuid
              AND t.deleted_at IS NULL
              AND t.current_status != 'completed'
              AND (t.origin_kind = 'direct' OR (t.origin_kind = 'record'
                   AND r.deleted_at IS NULL AND r.source = 'user' AND r.status = 'done'
                   AND c.todo_approved = TRUE AND c.user_id = t.user_id AND r.user_id = t.user_id))
              AND COALESCE(r.created_at, t.created_at) >= #{dayStart}
              AND COALESCE(r.created_at, t.created_at) < #{dayEnd}
            ORDER BY COALESCE(r.created_at, t.created_at) DESC
            LIMIT 20
            """)
    List<Map<String, Object>> selectOpenTodos(@Param("userId") UUID userId,
                                              @Param("dayStart") OffsetDateTime dayStart,
                                              @Param("dayEnd") OffsetDateTime dayEnd);

    /**
     * 当日 done 记录原文（供日报引用，最多 30 条，时间升序）
     *
     * <p>日报若只喂统计量（记录数/类型/情绪/时段），LLM 拿不到任何正文，只能产出
     * "没查到具体记录内容"这类空话——必须把原文一起给进去。
     * createdAt 用 TO_CHAR 出字符串，避免 text → OffsetDateTime 的隐式转换坑。</p>
     */
    @Select("""
            SELECT r.id AS "recordId", c.segment AS content,
                   c.id AS "chunkId", c.content_version AS version,
                   TO_CHAR(r.created_at AT TIME ZONE 'Asia/Shanghai', 'HH24:MI') AS "createdAt"
            FROM records r JOIN chunks c ON c.record_id=r.id AND c.user_id=r.user_id
            WHERE r.user_id = #{userId}::uuid
              AND r.created_at >= #{dayStart}
              AND r.created_at < #{dayEnd}
              AND record_ai_is_readable(r.id)
              AND c.ai_memory_approved AND NULLIF(btrim(c.segment), '') IS NOT NULL
            ORDER BY r.created_at ASC, c.id ASC
            LIMIT 30
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    List<Map<String, Object>> selectDayRecords(@Param("userId") UUID userId,
                                               @Param("dayStart") OffsetDateTime dayStart,
                                               @Param("dayEnd") OffsetDateTime dayEnd);
}
