package org.xianshen.mumirrorb.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.common.enums.ResultCode;
import org.xianshen.mumirrorb.mapper.ChatSessionMapper;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.pojo.DO.ChatSession;
import org.xianshen.mumirrorb.pojo.VO.ChatSessionVO;
import org.xianshen.mumirrorb.service.ActionProposalService;
import org.xianshen.mumirrorb.service.ChatMemoryService;
import org.xianshen.mumirrorb.service.ChatService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ChatSessionMapper sessionMapper;
    private final ConversationHistoryMapper historyMapper;
    private final ChatMemoryService chatMemoryService;
    private final DailyChatSessionResolver dailySessionResolver;

    @Autowired(required = false)
    private ActionProposalService actionProposalService;

    @Autowired
    private org.xianshen.mumirrorb.agent.DiarySourceVisibility diarySourceVisibility;

    @Override
    public List<ChatSessionVO> listSessions(UUID userId) {
        List<ChatSession> sessions = sessionMapper.selectList(
                new LambdaQueryWrapper<ChatSession>()
                        .eq(ChatSession::getUserId, userId)
                        .orderByDesc(ChatSession::getUpdatedAt));
        return sessions.stream().map(s -> ChatSessionVO.builder()
                .id(s.getId())
                .title(s.getTitle())
                .dayKey(s.getDayKey())
                .timezone(s.getTimezone())
                .createdAt(s.getCreatedAt())
                .updatedAt(s.getUpdatedAt())
                .build()).toList();
    }

    @Override
    public ChatSessionVO getSession(UUID sessionId, UUID userId) {
        ChatSession session = requireOwnedSession(sessionId, userId);
        List<ChatSessionVO.MessageVO> messages = historyMapper.selectBySession(sessionId, userId)
                .stream().map(h -> {
                    boolean readable = diarySourceVisibility == null || diarySourceVisibility.canReplay(userId, h.getSources());
                    return ChatSessionVO.MessageVO.builder()
                        .id(h.getId())
                        .runId("assistant".equals(h.getRole()) ? h.getRunId() : null)
                        .role(h.getRole())
                        .content(readable ? h.getContent() : org.xianshen.mumirrorb.agent.DiarySourceVisibility.UNAVAILABLE)
                        .sources(readable ? h.getSources() : List.of())
                        .toolsUsed(h.getToolsUsed())
                        .vaultRefs(readable ? h.getVaultRefs() : List.of())
                        .createdRecords(h.getCreatedRecords())
                        .createdAt(h.getCreatedAt())
                        .build();
                }).toList();
        return ChatSessionVO.builder()
                .id(session.getId())
                .title(session.getTitle())
                .messages(messages)
                .actions(actionProposalService == null ? List.of() : actionProposalService.listForSession(userId, sessionId))
                .dayKey(session.getDayKey())
                .timezone(session.getTimezone())
                .daySummary(daySummary(chatMemoryService.summaryForSession(userId, sessionId)))
                .createdAt(session.getCreatedAt())
                .updatedAt(session.getUpdatedAt())
                .build();
    }

    @Override
    public org.xianshen.mumirrorb.pojo.VO.TodayChatVO today(UUID userId, boolean create) {
        LocalDate today = LocalDate.now(ZONE);
        ChatSession session = create ? dailySessionResolver.getOrCreate(userId, today, "今日对话") : sessionMapper.findDaily(userId, today);
        // Register PROCESSING rows synchronously; only model work runs in the background.
        chatMemoryService.prepareEndedDays(userId, today);
        ChatSessionVO sessionVo = session == null ? null : getSession(session.getId(), userId);
        return org.xianshen.mumirrorb.pojo.VO.TodayChatVO.builder()
                .session(sessionVo).endedDaySummaries(chatMemoryService.endedSummaries(userId, today)).build();
    }

    @Override
    public void retryDaySummary(UUID userId, UUID sessionId, LocalDate today) {
        chatMemoryService.retry(userId, sessionId, today);
    }

    private ChatSessionVO.ChatDaySummaryVO daySummary(org.xianshen.mumirrorb.pojo.DO.ChatDaySummary summary) {
        if (summary == null) return null;
        return ChatSessionVO.ChatDaySummaryVO.builder().sourceDate(summary.getSourceDate())
                .summary(summary.getSummary()).sourceHash(summary.getSourceHash()).state(summary.getState()).build();
    }

    @Override
    public void deleteSession(UUID sessionId, UUID userId) {
        requireOwnedSession(sessionId, userId);
        // Cancel durable pending cards before FK SET NULL; confirmed independent business objects remain intact.
        if (actionProposalService != null) {
            for (var action : actionProposalService.listForSession(userId, sessionId)) {
                if ("PENDING".equals(action.getState())) {
                    var cancelled = actionProposalService.cancel(userId, action.getId(), action.getVersion());
                    if (cancelled == null || !"CANCELLED".equals(cancelled.getState()))
                        throw new BusinessException(409, "待确认操作尚未取消，无法删除聊天");
                }
            }
        }
        sessionMapper.deleteById(sessionId); // conversation_history 级联删除（FK ON DELETE CASCADE）
        log.info("会话已删除，ID: {}, 用户: {}", sessionId, userId);
    }

    private ChatSession requireOwnedSession(UUID sessionId, UUID userId) {
        ChatSession session = sessionMapper.selectById(sessionId);
        if (session == null || !session.getUserId().equals(userId)) {
            throw new BusinessException(ResultCode.RECORD_NOT_FOUND, "会话不存在");
        }
        return session;
    }
}
