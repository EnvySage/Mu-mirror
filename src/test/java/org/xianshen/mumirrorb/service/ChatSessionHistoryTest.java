package org.xianshen.mumirrorb.service;

import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.mapper.ChatSessionMapper;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.pojo.DO.ChatSession;
import org.xianshen.mumirrorb.pojo.DO.ConversationHistory;
import org.xianshen.mumirrorb.service.impl.ChatServiceImpl;
import org.xianshen.mumirrorb.service.impl.DailyChatSessionResolver;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ChatSessionHistoryTest {
    private final UUID owner = UUID.randomUUID();
    private final UUID sessionId = UUID.randomUUID();
    private final ChatSessionMapper sessions = mock(ChatSessionMapper.class);
    private final ConversationHistoryMapper history = mock(ConversationHistoryMapper.class);
    private final ChatServiceImpl chat = new ChatServiceImpl(sessions, history, mock(ChatMemoryService.class),
            new DailyChatSessionResolver(sessions));

    @Test
    void ownerCanRecoverStoredRunIdsFromAssistantReplies() {
        UUID runId = UUID.randomUUID();
        when(sessions.selectById(sessionId)).thenReturn(ChatSession.builder().id(sessionId).userId(owner).build());
        when(history.selectBySession(sessionId, owner)).thenReturn(List.of(
                ConversationHistory.builder().id(1L).role("user").runId(runId).build(),
                ConversationHistory.builder().id(2L).role("assistant").runId(runId).build(),
                ConversationHistory.builder().id(3L).role("assistant").build()));

        var messages = chat.getSession(sessionId, owner).getMessages();

        assertNull(messages.get(0).getRunId());
        assertEquals(runId, messages.get(1).getRunId());
        assertNull(messages.get(2).getRunId());
    }

    @Test
    void anotherUserCannotReadSessionHistory() {
        when(sessions.selectById(sessionId)).thenReturn(ChatSession.builder().id(sessionId).userId(owner).build());

        assertThrows(BusinessException.class, () -> chat.getSession(sessionId, UUID.randomUUID()));
        verifyNoInteractions(history);
    }
}
