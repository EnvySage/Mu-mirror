package org.xianshen.mumirrorb.tools.impl;

import org.xianshen.mumirrorb.vault.DiaryImageTokens;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.config.MirrorProperties;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.grpc.gen.EmbeddingProto;
import org.xianshen.mumirrorb.mapper.ChatSearchMapper;
import org.xianshen.mumirrorb.mapper.SettingsMapper;
import org.xianshen.mumirrorb.pojo.DO.UserSettings;
import org.xianshen.mumirrorb.pojo.DTO.RetrievedChunkDTO;
import org.xianshen.mumirrorb.tools.ToolDefinition;
import org.xianshen.mumirrorb.tools.ToolExecutionResult;
import org.xianshen.mumirrorb.tools.ToolExecutor;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 日记记录检索：由 Agent 根据问题选择结构化过滤、语义检索或组合检索。
 */
@Component
@RequiredArgsConstructor
public class SearchRecordsTool implements ToolExecutor {

    @Override
    public org.xianshen.mumirrorb.tools.ToolEffect effect() { return org.xianshen.mumirrorb.tools.ToolEffect.READ; }

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_LIMIT = 20;
    private static final double DEFAULT_HALF_LIFE = 30.0;

    private final ChatSearchMapper searchMapper;
    private final AiGrpcClient aiGrpcClient;
    private final SettingsMapper settingsMapper;
    private final MirrorProperties mirrorProperties;

    @Override
    public String name() {
        return "search_records";
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(),
                "检索用户已授权的日记片段。宽泛回顾（最近做了什么、这一个月发生了什么、有哪些没完成的计划）用 mode=structured 加 days/日期范围，按时间拿全部记录；"
                        + "structured 也用于明确日期/情绪/类型等条件，可用 offset 翻页。"
                        + "只有问题点名具体主题、事件、关键词时才用 semantic；需要字面关键词/全文匹配时用 keyword + keyword 参数；"
                        + "hybrid 在语义检索上叠加明确过滤条件。"
                        + "结果为120字摘录；已知 record_id 要读完整已授权正文时调用 read_record。"
                        + "semantic/hybrid 的 query 写用户问题的核心意思，不要求复用原文词语。"
                        + "问某一天或明确日期范围时填写 date/date_from/date_to；问画像快照使用 get_profile。",
                "{\"mode\": \"structured|semantic|hybrid|keyword（必填）\", \"query\": \"自然语言检索意图（语义/组合检索必填）\", "
                        + "\"keyword\": \"字面关键词（keyword 模式必填）\", \"record_id\": 123, "
                        + "\"date\": \"2026-09-12（可选）\", \"date_from\": \"2026-09-01（可选）\", "
                        + "\"date_to\": \"2026-09-07（可选，含当天）\", \"days\": 7, "
                        + "\"moods\": [\"happy\"], \"content_type\": \"learning|todo|...\", \"limit\": 10, \"offset\": 0}");
    }

    @Override
    public ToolExecutionResult execute(UUID userId, Map<String, Object> args) {
        args = args == null ? Map.of() : args;
        int days = intOf(args.get("days"), 0);
        String contentType = strOf(args.get("content_type"));
        String query = strOf(args.get("query"));
        String keyword = strOf(args.get("keyword"));
        long recordId = longOf(args.get("record_id"), -1);
        int offset = Math.max(0, intOf(args.get("offset"), 0));
        String requestedMode = strOf(args.get("mode"));
        boolean explicitMode = requestedMode != null && !requestedMode.isBlank();

        // 按日期精确过滤（2026-09-21 联调：问"十二号弹了什么曲子"，规划器想把那天的记录全拉出来看，
        // 但工具只有 days=最近N天，表达不了"某一天"，只好拿 query 逐字匹配碰运气，0 条）。
        // date 优先于 date_from/date_to；有日期时 days 不再生效。区间含首尾两天（SQL 左闭右开，故 to+1 天）
        LocalDate from = dateOf(args.get("date_from"));
        LocalDate to = dateOf(args.get("date_to"));
        LocalDate day = dateOf(args.get("date"));
        if (day != null) {
            from = day;
            to = day;
        }
        if (from != null && to != null && from.isAfter(to)) {
            LocalDate t = from;
            from = to;
            to = t;
        }
        boolean byDate = from != null || to != null;
        OffsetDateTime since;
        OffsetDateTime until = null;
        if (byDate) {
            since = from == null ? null : from.atStartOfDay(ZONE).toOffsetDateTime();
            until = to == null ? null : to.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
        } else {
            since = days > 0
                    ? LocalDate.now(ZONE).minusDays(days).atStartOfDay(ZONE).toOffsetDateTime() : null;
        }
        // 按日期查的意图是"那天的都要"，默认给到上限，不按最近 10 条截
        int limit = Math.max(1, Math.min(intOf(args.get("limit"), byDate ? MAX_LIMIT : 10), MAX_LIMIT));
        int fetchLimit = limit + 1;

        // moods 过滤：definition() 的 args_schema 一直对规划器宣称支持 moods，但此前执行时
        // 写死传 null——2026-09-21 联调实测 moods=["anxious"] 返回了 30 天全部 12 条（其中只有 1 条标了焦虑）
        List<String> moods = listOf(args.get("moods"));
        String normalizedType = emptyToNull(contentType);
        boolean hasFilters = normalizedType != null || !moods.isEmpty() || byDate || days > 0;
        String mode = normalizeMode(requestedMode, query, keyword, hasFilters);
        List<String> normalizedMoods = moods.isEmpty() ? null : moods;
        String structuredQuery = "structured".equals(mode) && query != null && !query.isBlank()
                ? query.trim() : null;
        List<RetrievedChunkDTO> rows;
        if (recordId > 0) {
            rows = searchMapper.searchRecordsByRecordId(userId, recordId, structuredQuery, fetchLimit, offset);
        } else if ("keyword".equals(mode)) {
            rows = searchMapper.searchRecordsKeyword(userId, keyword, since, until, fetchLimit, offset);
        } else if ("structured".equals(mode)) {
            rows = searchMapper.searchRecordsStructured(userId, normalizedType, normalizedMoods,
                    toPgTextArray(moods), since, until, structuredQuery, fetchLimit, offset);
        } else {
            String vector = embedQueryVector(userId, query);
            Double maxDistance = mirrorProperties.getRagMaxCosineDistance() <= 0
                    ? null : mirrorProperties.getRagMaxCosineDistance();
            boolean decay = !byDate;
            double halfLife = halfLife(userId);
            if ("semantic".equals(mode)) {
                rows = searchMapper.searchRecordsSemanticPage(userId, vector, decay, halfLife, maxDistance, fetchLimit, offset);
            } else {
                rows = searchMapper.searchRecordsHybridPage(userId, vector, normalizedType, normalizedMoods,
                        toPgTextArray(moods), since, until, decay, halfLife, maxDistance, fetchLimit, offset);
            }
        }

        // 文件正文与元信息由 find_item/recall_item 提供 [F] 来源卡；search_records 只回日记记录，
        // 避免把 vault 资产伪装成可点击的日记来源。
        // 宽泛问题（"最近做了什么"）的语义距离经常高于相关性阈值，但用户要的是近期记录本身。
        // 语义/混合检索 0 条且带时间范围时，回退为按时间倒序取最近记录，避免只拿到统计没有内容。
        boolean fallbackRecent = false;
        if (rows.isEmpty() && recordId <= 0 && offset == 0 && !"structured".equals(mode) && !"keyword".equals(mode) && since != null) {
            rows = searchMapper.searchRecordsStructured(userId, normalizedType, normalizedMoods,
                    toPgTextArray(moods), since, until, null, fetchLimit, 0);
            fallbackRecent = !rows.isEmpty();
        }

        boolean truncated = rows.size() > limit;
        rows = truncated ? rows.subList(0, limit) : rows;

        List<Map<String, Object>> items = new ArrayList<>();
        for (RetrievedChunkDTO r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("chunk_id", r.getChunkId());
            m.put("record_id", r.getRecordId());
            m.put("title", r.getTitle());
            m.put("quote", preview(DiaryImageTokens.withoutImages(r.getContent()), 120));
            m.put("date", r.getCreatedAt());
            m.put("content_type", r.getContentType());
            m.put("moods", moodsJson(r.getMoodsJson()));
            if (r.getScore() != null) {
                m.put("score", r.getScore());
            }
            items.add(m);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("count", items.size());
        payload.put("records", items);
        payload.put("offset", offset);
        payload.put("next_offset", truncated ? (long) offset + limit : null);
        payload.put("truncated", truncated);
        payload.put("content_scope", "excerpt");
        payload.put("requested_args", args);
        if (fallbackRecent) payload.put("fallback", "semantic_empty_recent_records");
        // 日期区间仅描述查询范围；正文为摘录，分页可能仍有后续结果。
        String range = !byDate ? "" : (from != null && from.equals(to)) ? "（" + from + "）"
                : "（" + (from == null ? "…" : from) + "~" + (to == null ? "…" : to) + "）";
        return ToolExecutionResult.builder()
                .success(true)
                .summary(name() + ":" + items.size() + "条"
                        + (explicitMode ? "（" + mode + "）" : "") + range
                        + (fallbackRecent ? "（语义未命中，已回退最近记录）" : ""))
                .payload(payload)
                .build();
    }

    private static List<String> moodsJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            if (!node.isArray()) return List.of();
            List<String> result = new ArrayList<>();
            node.forEach(item -> { if (item.isTextual()) result.add(item.asText()); });
            return result;
        } catch (java.io.IOException ignored) { return List.of(); }
    }

    private String normalizeMode(String requested, String query, String keyword, boolean hasFilters) {
        String mode = requested == null ? "structured" : requested.trim().toLowerCase();
        if (!List.of("structured", "semantic", "hybrid", "keyword").contains(mode)) {
            mode = "structured";
        }
        if ("keyword".equals(mode) && (keyword == null || keyword.isBlank())) {
            return "structured";
        }
        if (!"structured".equals(mode) && !"keyword".equals(mode) && (query == null || query.isBlank())) {
            return "structured";
        }
        // 语义查询与明确过滤条件同时出现时，切到可叠加过滤条件的 SQL + 向量路径。
        return "semantic".equals(mode) && hasFilters ? "hybrid" : mode;
    }

    private String embedQueryVector(UUID userId, String query) {
        EmbeddingProto.EmbedResponse response = aiGrpcClient.embed(userId, query.trim());
        if (response.getVectorCount() == 0) {
            throw new IllegalStateException("Embedding 服务未返回检索向量");
        }
        StringBuilder vector = new StringBuilder("[");
        for (int i = 0; i < response.getVectorCount(); i++) {
            if (i > 0) vector.append(',');
            vector.append(response.getVector(i));
        }
        return vector.append(']').toString();
    }

    private double halfLife(UUID userId) {
        UserSettings settings = settingsMapper.selectOne(
                new LambdaQueryWrapper<UserSettings>().eq(UserSettings::getUserId, userId));
        Integer days = settings == null ? null : settings.getRagHalfLife();
        return days == null || days <= 0 ? DEFAULT_HALF_LIFE : days;
    }

    /** date/date_from/date_to：只认 yyyy-MM-dd（取前 10 位，容忍带时间的写法）；解析失败视为未传 */
    static LocalDate dateOf(Object o) {
        String s = strOf(o);
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        try {
            return LocalDate.parse(t.length() > 10 ? t.substring(0, 10) : t);
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** moods 参数：接受 JSON 数组或逗号分隔字符串；统一小写去空（13 情绪英文小写，同 common.proto） */
    static List<String> listOf(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> list) {
            for (Object v : list) {
                String s = strOf(v);
                if (s != null && !s.isBlank()) {
                    out.add(s.trim().toLowerCase());
                }
            }
        } else if (o != null) {
            for (String s : String.valueOf(o).split(",")) {
                if (!s.isBlank()) {
                    out.add(s.trim().toLowerCase());
                }
            }
        }
        return out;
    }

    /** 同 ChatServiceImpl#toPgTextArray（searchStructured 的 moodArray 参数口径） */
    static String toPgTextArray(List<String> moods) {
        if (moods == null || moods.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < moods.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(moods.get(i).replace("\"", "")).append('"');
        }
        return sb.append('}').toString();
    }

    static String preview(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }

    static int intOf(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return o == null ? def : Integer.parseInt(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static long longOf(Object o, long def) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return o == null ? def : Long.parseLong(String.valueOf(o));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    static String strOf(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    static String emptyToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim().toLowerCase();
    }
}
