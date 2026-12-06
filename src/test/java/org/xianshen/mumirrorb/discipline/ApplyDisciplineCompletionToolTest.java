package org.xianshen.mumirrorb.discipline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.pojo.DO.ConversationHistory;
import org.xianshen.mumirrorb.tools.ToolCallContext;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApplyDisciplineCompletionToolTest {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final UUID user = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final DisciplineService discipline = mock(DisciplineService.class);
    private final ConversationHistoryMapper messages = mock(ConversationHistoryMapper.class);
    private final ApplyDisciplineCompletionTool tool = new ApplyDisciplineCompletionTool(
            discipline, messages, new ObjectMapper());

    private ConversationHistory todayMessage() {
        var message = new ConversationHistory();
        message.setUserId(user);
        message.setSessionId(session);
        message.setRole("user");
        message.setCreatedAt(OffsetDateTime.now(ZONE));
        return message;
    }

    @Test
    void writesTheSelectedTitlesInOneBatchAndReturnsTheDayCard() {
        when(messages.selectById(7L)).thenReturn(todayMessage());
        List<DisciplineService.Item> items = List.of(
                new DisciplineService.Item(UUID.randomUUID(), "跑步", DisciplineService.Repeat.DAILY, false, null, false, 3),
                new DisciplineService.Item(UUID.randomUUID(), "早睡", DisciplineService.Repeat.ONCE, false, null, false, 1));
        var day = new DisciplineService.Day(LocalDate.now(ZONE), LocalDate.now(ZONE), true, 1, 2, items);
        when(discipline.day(user, "today")).thenReturn(day);
        when(discipline.applyCompletions(eq(user), eq(day.date()), any())).thenReturn(day);

        var result = tool.execute(user, Map.of("items", List.of(
                Map.of("title", "跑步", "completed", true),
                Map.of("title", "早睡", "repeat", "ONCE", "completed", true))),
                new ToolCallContext(session, 7L, "key"));

        assertTrue(result.isSuccess());
        var captured = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(discipline).applyCompletions(eq(user), eq(day.date()), captured.capture());
        assertEquals(2, captured.getValue().size());
        assertTrue(result.getPayload().toString().contains("disciplineCard"));
    }

    @Test
    void rejectsATitleThatIsNotInTodaysList() {
        when(messages.selectById(7L)).thenReturn(todayMessage());
        var item = new DisciplineService.Item(UUID.randomUUID(), "跑步", DisciplineService.Repeat.DAILY, false, null, false, 1);
        when(discipline.day(user, "today")).thenReturn(new DisciplineService.Day(
                LocalDate.now(ZONE), LocalDate.now(ZONE), true, 0, 1, List.of(item)));

        var result = tool.execute(user, Map.of("items", List.of(
                Map.of("title", "游泳", "completed", true))), new ToolCallContext(session, 7L, "key"));

        assertFalse(result.isSuccess());
        assertTrue(result.getSummary().contains("游泳"));
    }
}
