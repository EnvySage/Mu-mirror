package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.summary.DiarySummaryRefresher;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DiarySummaryRefresherTest {
    private final UUID userId = UUID.randomUUID();
    private final RecordMapper mapper = mock(RecordMapper.class);
    private final SummaryService summaries = mock(SummaryService.class);
    private final DiarySummaryRefresher refresher = new DiarySummaryRefresher(mapper, summaries);

    @Test
    void lateConfirmationRegeneratesTheSummaryOfTheWrittenDay() {
        Record record = Record.builder().id(285L).userId(userId)
                .createdAt(OffsetDateTime.parse("2026-12-05T22:41:43+08:00")).build();
        when(mapper.selectById(285L)).thenReturn(record);

        refresher.refresh(userId, 285L, LocalDate.of(2026, 12, 6));

        verify(summaries).generateForUser(userId, LocalDate.of(2026, 12, 5), true);
    }

    @Test
    void todayAndForeignRecordsDoNotTriggerASummary() {
        Record today = Record.builder().id(300L).userId(userId)
                .createdAt(OffsetDateTime.parse("2026-12-06T09:00:00+08:00")).build();
        when(mapper.selectById(300L)).thenReturn(today);
        refresher.refresh(userId, 300L, LocalDate.of(2026, 12, 6));

        Record foreign = Record.builder().id(301L).userId(UUID.randomUUID())
                .createdAt(OffsetDateTime.parse("2026-12-05T22:41:43+08:00")).build();
        when(mapper.selectById(301L)).thenReturn(foreign);
        refresher.refresh(userId, 301L, LocalDate.of(2026, 12, 6));

        verifyNoInteractions(summaries);
    }
}
