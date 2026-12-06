package org.xianshen.mumirrorb.service.impl;

import org.xianshen.mumirrorb.vault.DiaryImageTokens;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.enums.RecordStatus;
import org.xianshen.mumirrorb.common.enums.ResultCode;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.grpc.gen.MirrorChatProto;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.DailySummaryMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.mapper.SettingsMapper;
import org.xianshen.mumirrorb.pojo.DO.Chunk;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.pojo.DO.UserSettings;
import org.xianshen.mumirrorb.pojo.VO.DailySummaryVO;
import org.xianshen.mumirrorb.service.SummaryService;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 每日总结服务实现（设计文档 6.7）
 *
 * <p>每天 01:00 Asia/Shanghai 定时（DailySummaryScheduler），逐用户：</p>
 * <ol>
 *   <li>SQL 统计昨日数据（记录数、类型分布、情绪分布、活跃时段、未完成待办）</li>
 *   <li>gRPC 复用 MirrorChat.Chat（chatBlocking）生成日报文本（不新增 Proto/RPC）</li>
 *   <li>创建系统 Record（source='system'、status='done'、user_reviewed=true）——跳管道跳审核</li>
 *   <li>创建 Chunk（segment=日报文本，metadata={contentType:'daily_summary', summaryDate, ...}）</li>
 * </ol>
 *
 * <p>查询：GET /api/summaries?date=YYYY-MM-DD，按 source='system' + metadata.summaryDate。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SummaryServiceImpl implements SummaryService {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** 日报列表分页：不传 limit 时的安全上限（日报按天累积，禁止全量返回） */
    private static final int DEFAULT_LIST_LIMIT = 20;
    /** 单页上限，防止前端传超大值 */
    private static final int MAX_LIST_LIMIT = 50;
    private static final int SHORT_RECAP_MAX_CHARS = 160;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final String METADATA_CONTENT_TYPE = "daily_summary";

    private final DailySummaryMapper statsMapper;
    private final RecordMapper recordMapper;
    private final ChunkMapper chunkMapper;
    private final SettingsMapper settingsMapper;
    private final AiGrpcClient aiGrpcClient;
    private final ObjectMapper objectMapper;
    private final SnapshotLineageService lineage;

    @Override
    @Transactional
    public DailySummaryVO generateForUser(UUID userId) {
        return generateForUser(userId, LocalDate.now(ZONE).minusDays(1), false);
    }

    @Override
    @Transactional
    public DailySummaryVO generateForUser(UUID userId, LocalDate date, boolean force) {
        if (date == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "日报日期不能为空");
        }
        // 只总结已经过完的一天：今天还没过完，未来日期无意义
        if (!date.isBefore(LocalDate.now(ZONE))) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "只能生成已经过去的日期的日报");
        }
        String summaryDate = date.format(DAY);

        if (!force && findBySummaryDate(userId, summaryDate, true) != null) return null;

        // 0.1 未配置 LLM 跳过
        UserSettings settings = settingsMapper.selectOne(
                new LambdaQueryWrapper<UserSettings>().eq(UserSettings::getUserId, userId));
        if (settings == null || settings.getAiApiKey() == null || settings.getAiApiKey().isBlank()) {
            log.info("用户 {} 未配置 LLM，跳过每日总结", userId);
            return null;
        }

        OffsetDateTime dayStart = date.atStartOfDay(ZONE).toOffsetDateTime();
        OffsetDateTime dayEnd = date.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();

        List<Map<String, Object>> sourceRows = statsMapper.selectDayRecords(userId, dayStart, dayEnd);
        List<Map<String, Object>> dayRecords = sourceRows.stream().filter(row -> !modelText(row).isBlank()).toList();
        if (dayRecords.isEmpty()) return null;
        String onlySegment = dayRecords.size() == 1 ? modelText(dayRecords.get(0)) : "";
        boolean shortRecap = !onlySegment.isBlank()
                && onlySegment.codePointCount(0, onlySegment.length()) <= SHORT_RECAP_MAX_CHARS;
        String summaryText = shortRecap ? onlySegment
                : aiGrpcClient.chatBlocking(userId, buildDailyPrompt(summaryDate, dayRecords));
        if (summaryText == null || summaryText.isBlank() || (!shortRecap
                && (summaryText.indexOf('？') >= 0 || summaryText.indexOf('?') >= 0))) {
            log.warn("用户 {} 的生成日报为空或含追问，保留现有日报", userId);
            return null;
        }

        lineage.lockUserLineage(userId);
        if (!sourceRows.equals(statsMapper.selectDayRecords(userId, dayStart, dayEnd))) return null;
        if (!force && findBySummaryDate(userId, summaryDate, true) != null) return null;
        deleteDailySummary(userId, summaryDate);

        // 3. 系统 Record（6.7：跳管道跳审核，source='system' / status='done' / user_reviewed=true）
        Record record = Record.builder()
                .userId(userId)
                .content(summaryText)
                .source("system")
                .status(RecordStatus.DONE)
                .userReviewed(true)
                .createdAt(OffsetDateTime.now(ZONE))
                .updatedAt(OffsetDateTime.now(ZONE))
                .build();
        recordMapper.insert(record);

        // 4. Chunk（metadata 用 contentType='daily_summary' + summaryDate；segment=日报全文）
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("title", summaryDate + " 每日总结");
        metadata.put("summary", summaryText.length() > 30 ? summaryText.substring(0, 30) : summaryText);
        metadata.put("contentType", METADATA_CONTENT_TYPE);
        metadata.put("summaryDate", summaryDate);
        metadata.put("recordCount", dayRecords.stream().map(row -> row.get("recordId")).distinct().count());
        metadata.put("sourceChunkVersions", dayRecords.stream().map(row ->
                Map.of("chunkId", row.get("chunkId"), "version", row.get("version"))).toList());
        metadata.put("sourceRecordIds", dayRecords.stream()
                .filter(row -> row.get("content") != null && !row.get("content").toString().isBlank())
                .map(row -> row.get("recordId")).filter(java.util.Objects::nonNull).distinct().toList());

        Chunk chunk = Chunk.builder()
                .userId(userId)
                .recordId(record.getId())
                .content(summaryText)
                .segment(summaryText)
                .metadata(metadata)
                .classifiedSegment(summaryText) // 系统内容不走审核，视为已分类
                .userEdited(false)
                .createdAt(OffsetDateTime.now(ZONE))
                .build();
        chunkMapper.insert(chunk);

        log.info("每日总结已生成，用户: {}, 日期: {}, 记录ID: {}", userId, summaryDate, record.getId());
        return toVO(record, chunk, true);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DailySummaryVO> list(UUID userId, String date) {
        return list(userId, date, null, null);
    }

    @Override
    @Transactional(readOnly = true)
    public List<DailySummaryVO> list(UUID userId, String date, Integer limit, String before) {
        if (date != null && !date.isBlank()) {
            // 单篇查询（含全文）：忽略分页参数
            Chunk chunk = findBySummaryDate(userId, date.trim(), true);
            if (chunk == null) {
                return List.of();
            }
            Record record = recordMapper.selectById(chunk.getRecordId());
            if (record == null || record.getDeletedAt() != null) {
                return List.of();
            }
            return List.of(toVO(record, chunk, true));
        }

        // 日报列表（新→旧，不含全文，只给摘要行）：游标分页，禁止全量返回
        int size = limit == null || limit <= 0 ? DEFAULT_LIST_LIMIT : Math.min(limit, MAX_LIST_LIMIT);
        LambdaQueryWrapper<Chunk> wrapper = new LambdaQueryWrapper<Chunk>()
                .eq(Chunk::getUserId, userId)
                .apply("metadata->>'contentType' = {0}", METADATA_CONTENT_TYPE)
                .apply("daily_recap_is_current(metadata, user_id)");
        if (before != null && !before.isBlank()) {
            // 游标：summaryDate 为 'yyyy-MM-dd'，字符串比较即日期比较（严格早于 before）
            wrapper.apply("metadata->>'summaryDate' < {0}", before.trim());
        }
        wrapper.last("ORDER BY metadata->>'summaryDate' DESC, id DESC LIMIT " + size);

        List<Chunk> chunks = chunkMapper.selectList(wrapper);
        List<DailySummaryVO> result = new ArrayList<>();
        for (Chunk chunk : chunks) {
            Record record = recordMapper.selectById(chunk.getRecordId());
            if (record == null || record.getDeletedAt() != null) {
                continue;
            }
            result.add(toVO(record, chunk, false));
        }
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public List<String> listMissingDates(UUID userId, int days) {
        int n = Math.max(1, Math.min(days, 30));
        LocalDate today = LocalDate.now(ZONE);
        List<String> missing = new ArrayList<>();
        for (int d = 1; d <= n; d++) {
            LocalDate date = today.minusDays(d);
            OffsetDateTime dayStart = date.atStartOfDay(ZONE).toOffsetDateTime();
            OffsetDateTime dayEnd = date.plusDays(1).atStartOfDay(ZONE).toOffsetDateTime();
            // 有记录可总结 + 这天还没有日报 = 需要补生成
            if (statsMapper.countRecords(userId, dayStart, dayEnd) > 0
                    && findBySummaryDate(userId, date.format(DAY), true) == null) {
                missing.add(date.format(DAY));
            }
        }
        return missing;
    }

    // ==================== 内部方法 ====================

    /**
     * 删除指定日期的日报（force 重生成用）
     *
     * <p>Chunk 无 deleted_at，直接物理删除；系统 Record 走软删（与记录流一致，
     * 保留审计痕迹）。返回是否删到东西。</p>
     */
    private boolean deleteDailySummary(UUID userId, String summaryDate) {
        Chunk old = findBySummaryDate(userId, summaryDate, false);
        if (old == null) {
            return false;
        }
        chunkMapper.deleteById(old.getId());
        if (old.getRecordId() != null) {
            Record record = recordMapper.selectById(old.getRecordId());
            if (record != null) {
                record.setDeletedAt(OffsetDateTime.now(ZONE));
                recordMapper.updateById(record);
            }
        }
        log.info("已删除用户 {} 的 {} 旧日报（重生成）", userId, summaryDate);
        return true;
    }

    /**
     * 按summaryDate查日报 Chunk（metadata.contentType='daily_summary' AND metadata.summaryDate=?）
     */
    private Chunk findBySummaryDate(UUID userId, String summaryDate, boolean readableOnly) {
        var query = new LambdaQueryWrapper<Chunk>()
                .eq(Chunk::getUserId, userId)
                .apply("metadata->>'contentType' = {0}", METADATA_CONTENT_TYPE)
                .apply("metadata->>'summaryDate' = {0}", summaryDate)
                .orderByDesc(Chunk::getId)
                .last("LIMIT 1");
        query.apply(readableOnly, "daily_recap_is_current(metadata, user_id)");
        List<Chunk> chunks = chunkMapper.selectList(query);
        return chunks.isEmpty() ? null : chunks.get(0);
    }


    /** 单条记录进 prompt 的字符上限（防长文把 prompt 撑爆） */
    private static final int DAY_RECORD_MAX_CHARS = 600;

    private static String modelText(Map<String, Object> row) {
        return DiaryImageTokens.withoutImages(java.util.Objects.toString(row.get("content"), "")).strip();
    }

    private MirrorChatProto.ChatRequest buildDailyPrompt(String summaryDate, List<Map<String, Object>> dayRecords) {
        StringBuilder prompt = new StringBuilder("根据以下已授权片段回看 ").append(summaryDate)
                .append("，只讲一两个具体场景。材料很少时可以只保留一句原话。片段可能不覆盖全天。\n");
        for (Map<String, Object> row : dayRecords) {
            String text = modelText(row);
            if (text.length() > DAY_RECORD_MAX_CHARS)
                text = text.substring(0, text.offsetByCodePoints(0,
                        Math.min(text.codePointCount(0, text.length()), DAY_RECORD_MAX_CHARS))) + "…";
            prompt.append("- [").append(row.get("createdAt")).append("] ").append(text).append('\n');
        }
        return MirrorChatProto.ChatRequest.newBuilder().setQuestion(prompt.toString()).setDailyDiaryRecap(true).build();
    }

    private DailySummaryVO toVO(Record record, Chunk chunk, boolean withContent) {
        Map<String, Object> metadata = chunk.getMetadata() == null
                ? Map.of()
                : chunk.getMetadata();
        String content = record.getContent();
        List<String> highlights = null;
        if (!withContent) {
            highlights = new ArrayList<>();
            for (String line : content.split("\n")) {
                if (!line.isBlank()) {
                    highlights.add(line.trim());
                }
                if (highlights.size() >= 3) {
                    break;
                }
            }
        }
        return DailySummaryVO.builder()
                .recordId(record.getId())
                .summaryDate((String) metadata.get("summaryDate"))
                .content(withContent ? content : null)
                .highlights(highlights)
                .stats(new LinkedHashMap<>(metadata))
                .createdAt(record.getCreatedAt())
                .build();
    }
}
