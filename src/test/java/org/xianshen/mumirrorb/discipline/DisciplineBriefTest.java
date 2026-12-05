package org.xianshen.mumirrorb.discipline;

import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.common.exception.BusinessException;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DisciplineBriefTest {
    private static final UUID OWNER = UUID.randomUUID();

    @Test
    void capsBriefRangeAtShanghaiTodayAndSkipsFutureMonths() {
        DisciplineStore store = mock(DisciplineStore.class);
        OffsetDateTime now = OffsetDateTime.parse("2026-12-05T18:00:00+08:00");
        LocalDate today = LocalDate.of(2026, 12, 5);
        DisciplineService service = new DisciplineService(store, () -> now);

        var expected = List.of(new DisciplineService.DaySummary(LocalDate.of(2026, 12, 3), 2, 2));
        when(store.summaries(OWNER, LocalDate.of(2026, 12, 1), today)).thenReturn(expected);

        var brief = service.brief(OWNER, "2026-12-01", "2026-12-31");
        assertEquals(LocalDate.of(2026, 12, 1), brief.start());
        assertEquals(LocalDate.of(2026, 12, 31), brief.end());
        assertEquals(today, brief.today());
        assertEquals(expected, brief.days());

        var future = service.brief(OWNER, "2027-01-01", "2027-01-31");
        assertTrue(future.days().isEmpty());
        verify(store, never()).summaries(OWNER, LocalDate.of(2027, 1, 1), today);
    }

    @Test
    void defaultsToThirtyDayWindowAndRejectsInvalidRanges() {
        DisciplineStore store = mock(DisciplineStore.class);
        OffsetDateTime now = OffsetDateTime.parse("2026-12-05T00:10:00+08:00");
        LocalDate today = LocalDate.of(2026, 12, 5);
        DisciplineService service = new DisciplineService(store, () -> now);
        when(store.summaries(OWNER, today.minusDays(29), today)).thenReturn(List.of());

        var defaulted = service.brief(OWNER, null, null);
        assertEquals(today.minusDays(29), defaulted.start());
        assertEquals(today, defaulted.end());

        assertThrows(BusinessException.class, () -> service.brief(OWNER, "2026-12-10", "2026-12-01"));
        assertThrows(BusinessException.class, () -> service.brief(OWNER, "2025-01-01", "2026-01-02"));
        assertThrows(BusinessException.class, () -> service.brief(OWNER, "2026-02-30", "2026-02-31"));
    }
}
