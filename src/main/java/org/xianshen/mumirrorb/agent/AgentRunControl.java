package org.xianshen.mumirrorb.agent;

import org.xianshen.mumirrorb.agent.AgentRunService.ActiveExecution;
import org.xianshen.mumirrorb.pojo.DO.AgentRun;
import org.xianshen.mumirrorb.pojo.DO.ConversationHistory;
import org.xianshen.mumirrorb.pojo.VO.ChatSessionVO;
import org.xianshen.mumirrorb.pojo.VO.RunStatusVO;

import java.util.List;
import java.util.UUID;

final class AgentRunControl {
    private final AgentRunService owner;

    AgentRunControl(AgentRunService owner) {
        this.owner = owner;
    }

    public void cancelRun(UUID runId, UUID userId, String reason) {
        if (owner.runMapper.requestCancel(runId, userId) != 1) return;
        owner.lifecycle.stopLease(runId);
        ActiveExecution execution = owner.activeExecutions.get(runId);
        if (execution != null) execution.cancel();
        owner.log.info("Agent run cancellation requested: runId={}, reason={}", runId, reason);
    }

    public void cancelActiveForSession(UUID sessionId, UUID userId) {
        AgentRun active = owner.runMapper.findActiveBySession(sessionId);
        if (active == null || !userId.equals(active.getUserId())) return;
        if (owner.runMapper.requestCancelForSession(sessionId, userId) == 1) {
            owner.lifecycle.stopLease(active.getRunId());
            ActiveExecution execution = owner.activeExecutions.get(active.getRunId());
            if (execution != null) execution.cancel();
            owner.runMapper.markCancelled(active.getRunId(), "session_deleted");
        }
    }

    public RunStatusVO getRun(UUID runId, UUID userId) {
        AgentRun run = requireOwnedRun(owner.runMapper, owner.sessionMapper, runId, userId);
        ConversationHistory assistant = run.getAssistantMessageId() == null
                ? null : owner.historyMapper.selectById(run.getAssistantMessageId());
        java.util.Optional<AgentCommandResponse> receipt = owner.commandService.findReceiptForRun(userId, runId);
        if (receipt != null && receipt.isPresent()) {
            AgentCommandResponse value = receipt.get();
            ChatSessionVO.MessageVO receiptMessage = ChatSessionVO.MessageVO.builder()
                    .id(assistant == null ? null : assistant.getId()).role("assistant")
                    .content("已保存这条日记；目前是仅记录状态")
                    .createdRecords(List.of(owner.createdRecordMap(value)))
                    .createdAt(assistant == null ? value.record().createdAt() : assistant.getCreatedAt())
                    .build();
            return RunStatusVO.builder().runId(run.getRunId()).sessionId(run.getSessionId())
                    .status("completed").outcome("action_success").stopReason("write_completed")
                    .assistant(receiptMessage).build();
        }
        owner.applyDiaryVisibility(userId, assistant);
        ChatSessionVO.MessageVO message = assistant == null ? null : ChatSessionVO.MessageVO.builder()
                .id(assistant.getId()).role(assistant.getRole()).content(assistant.getContent())
                .sources(assistant.getSources()).toolsUsed(assistant.getToolsUsed())
                .vaultRefs(assistant.getVaultRefs()).createdRecords(assistant.getCreatedRecords())
                .createdAt(assistant.getCreatedAt()).build();
        return RunStatusVO.builder().runId(run.getRunId()).sessionId(run.getSessionId())
                .status(run.getStatus()).outcome(run.getOutcome()).stopReason(run.getStopReason())
                .errorCode(run.getErrorCode()).assistant(message).build();
    }

    static AgentRun requireOwnedRun(org.xianshen.mumirrorb.mapper.AgentRunMapper runs,
                                   org.xianshen.mumirrorb.mapper.ChatSessionMapper sessions,
                                   UUID runId, UUID userId) {
        AgentRun run = runs.findByRunId(runId);
        if (run == null || !userId.equals(run.getUserId())) throw new RunNotFoundException();
        if (run.getUserMessageId() == null || sessions.selectById(run.getSessionId()) == null) {
            throw new RunGoneException("该请求对应的会话已删除");
        }
        return run;
    }

    protected void onLeaseLost(UUID runId) {
        owner.runMapper.markAbandoned(runId);
        ActiveExecution execution = owner.activeExecutions.get(runId);
        if (execution != null) execution.cancel();
        owner.log.warn("Agent run lease lost and execution cancelled: runId={}", runId);
    }
}
