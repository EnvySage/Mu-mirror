package org.xianshen.mumirrorb.summary;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.service.SummaryService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/**
 * Regenerates the daily summary of the day a late record was written on.
 *
 * <p>A draft written yesterday and confirmed today keeps yesterday's date, but the 01:00
 * summary job already ran. Rewriting that day's summary keeps it in line with the records.
 * Only past days are touched: today's summary is still growing, and an early one would
 * block the scheduled job.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DiarySummaryRefresher {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final RecordMapper recordMapper;
    private final SummaryService summaryService;

    public void refresh(UUID userId, Long recordId, LocalDate today) {
        Record record = recordMapper.selectById(recordId);
        if (record == null || record.getDeletedAt() != null || !userId.equals(record.getUserId())) return;
        if (record.getCreatedAt() == null) return;
        LocalDate writtenDay = record.getCreatedAt().atZoneSameInstant(ZONE).toLocalDate();
        if (!writtenDay.isBefore(today)) return;
        try {
            summaryService.generateForUser(userId, writtenDay, true);
        } catch (Exception e) {
            log.warn("重新生成每日总结失败，用户: {}, 日期: {}, 原因: {}", userId, writtenDay, e.getMessage());
        }
    }
}
