package org.xianshen.mumirrorb.discipline;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.pojo.DO.ConversationHistory;
import org.xianshen.mumirrorb.pojo.DTO.ActionPrepareDTO;
import org.xianshen.mumirrorb.pojo.VO.ActionProposalVO;
import org.xianshen.mumirrorb.service.ActionProposalService;
import org.xianshen.mumirrorb.tools.ToolCallContext;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PrepareDisciplineToolTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final LocalDate date = LocalDate.parse("2026-12-02");
    private final DisciplineService discipline = mock(DisciplineService.class);
    private final ConversationHistoryMapper messages = mock(ConversationHistoryMapper.class);
    private final ActionProposalService actions = mock(ActionProposalService.class);
    private final PrepareDisciplineTool tool = new PrepareDisciplineTool(discipline, messages, actions, new ObjectMapper());
    private final ToolCallContext context = new ToolCallContext(session, 1L, "test");

    @Test void requiresExplicitCurrentRequestAndClarifiesSameTitleItems() {
        var daily = item(DisciplineService.Repeat.DAILY);
        var once = item(DisciplineService.Repeat.ONCE);
        when(discipline.day(owner, "today")).thenReturn(new DisciplineService.Day(date, date, true, 0, 2, List.of(daily, once)));
        setMessage(owner, "今天自律里的练琴勾了吗？");
        assertTrue(((Map<?, ?>) tool.execute(owner, Map.of(), context).getPayload()).containsKey("disciplineClarification"));
        verifyNoInteractions(discipline, actions);
        setMessage(owner, "帮我勾选今天自律里的「练琴」");
        assertTrue(((Map<?, ?>) tool.execute(owner, Map.of(), context).getPayload()).containsKey("disciplineClarification"));
        verifyNoInteractions(actions);

        setMessage(owner, "请把今天自律里的每天的「练琴」勾选完成。");
        when(actions.prepare(eq(owner), any())).thenReturn(mock(ActionProposalVO.class));
        assertTrue(((Map<?, ?>) tool.execute(owner, Map.of(), context).getPayload()).containsKey("proposal"));
        var captor = org.mockito.ArgumentCaptor.forClass(ActionPrepareDTO.class);
        verify(actions).prepare(eq(owner), captor.capture());
        assertEquals(daily.id().toString(), captor.getValue().getPayload().path("itemId").asText());
        assertTrue(captor.getValue().getPayload().path("completed").asBoolean());
        assertEquals("discipline.set_completion", captor.getValue().getKind());
    }

    @Test void rejectsHistoricalAndForeignRequests() {
        assertNull(PrepareDisciplineTool.parse("帮我勾选昨天自律里的练琴"));
        assertFalse(PrepareDisciplineTool.parse("取消勾选今日自律「练琴」").completed());
        assertEquals("今天开心吗？", PrepareDisciplineTool.parse("帮我勾选今天自律里的『今天开心吗？』").title());
        assertNull(PrepareDisciplineTool.parse("勾选今天自律里的练琴吗？"));
        setMessage(UUID.randomUUID(), "勾选今天自律里的练琴");
        assertThrows(IllegalArgumentException.class, () -> tool.execute(owner, Map.of(), context));
        verifyNoInteractions(discipline, actions);
    }

    private void setMessage(UUID user, String text) {
        when(messages.selectById(1L)).thenReturn(ConversationHistory.builder().userId(user).sessionId(session)
                .role("user").content(text).createdAt(OffsetDateTime.parse("2026-12-02T10:00:00+08:00")).build());
    }

    private DisciplineService.Item item(DisciplineService.Repeat repeat) {
        return new DisciplineService.Item(UUID.randomUUID(), "练琴", repeat, false, null, false, 1);
    }
}
