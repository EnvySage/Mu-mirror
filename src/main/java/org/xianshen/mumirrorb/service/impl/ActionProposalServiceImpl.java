package org.xianshen.mumirrorb.service.impl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.action.*;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.mapper.ActionProposalMapper;
import org.xianshen.mumirrorb.pojo.DO.ActionProposal;
import org.xianshen.mumirrorb.pojo.DTO.*;
import org.xianshen.mumirrorb.pojo.VO.ActionProposalVO;
import org.xianshen.mumirrorb.service.ActionProposalService;
import org.xianshen.mumirrorb.vault.DiaryImageAssets;
import org.xianshen.mumirrorb.vault.DiaryImageTokens;
import java.time.OffsetDateTime;
import java.util.*;

@Service
public class ActionProposalServiceImpl implements ActionProposalService {
    private final ActionProposalMapper mapper;
    private final Map<String, ActionHandler> handlers;
    private final ApplicationEventPublisher events;
    @Autowired private DiaryImageAssets diaryImages;
    private static final ConfirmationPermit CONFIRMATION_PERMIT = new ConfirmationPermit();

    /** Only this enclosing service can construct a permit. It is never serialized or returned. */
    public static final class ConfirmationPermit { private ConfirmationPermit() {} }

    /** Only the service's pre-execution target check may commit a STALE card on conflict. */
    private static final class StaleProposalException extends ActionConflictException {
        private StaleProposalException(ActionProposal proposal) {
            super("目标已变化，请查看最新信息并重新准备", proposal);
        }
    }

    public ActionProposalServiceImpl(ActionProposalMapper mapper, List<ActionHandler> handlers) {
        this(mapper, handlers, null);
    }

    @Autowired
    public ActionProposalServiceImpl(ActionProposalMapper mapper, List<ActionHandler> handlers, ApplicationEventPublisher events) {
        this.mapper = mapper;
        this.events = events;
        Map<String, ActionHandler> registry = new HashMap<>();
        for (ActionHandler handler : handlers) {
            for (String kind : handler.kinds()) {
                text(kind, "kind", 100);
                if (registry.putIfAbsent(kind, handler) != null)
                    throw new IllegalArgumentException("Duplicate action kind: " + kind);
            }
        }
        this.handlers = Map.copyOf(registry);
    }

    @Override
    @Transactional
    public ActionProposalVO prepare(UUID userId, ActionPrepareDTO body) {
        user(userId);
        if (body == null) throw invalid("缺少候选内容");
        text(body.getPrepareKey(), "prepareKey", 240);
        // Check the durable key before revalidating changed targets: cancellation is permanent.
        ActionProposal existing = mapper.findByPrepareKey(userId, body.getPrepareKey());
        if (existing != null) return ActionProposalVO.from(existing);
        if ("memory.accept".equals(body.getKind())) {
            UUID lockedSession = mapper.lockMemoryCandidateSession(userId, body.getSourceSessionId());
            if (lockedSession == null) throw invalid("记忆候选会话不存在");
            // The session row serializes summary and tool-originated candidates for this day.
            // Recheck after waiting for that lock so duplicate keys remain idempotent at the cap.
            existing = mapper.findByPrepareKey(userId, body.getPrepareKey());
            if (existing != null) return ActionProposalVO.from(existing);
            if (mapper.countMemoryCandidates(userId, body.getSourceSessionId()) >= 3)
                throw invalid("每日最多准备三条记忆候选");
        }
        ActionHandler handler = handler(body.getKind());
        payload(body.getPayload());
        source(userId, body.getSourceSessionId(), body.getSourceMessageId());
        boolean asynchronous = handler.asynchronousPreparation(userId, body.getKind(), body.getPayload());
        JsonNode preview = asynchronous
                ? preparationPreview(handler.initialPreparationPreview(userId, body.getKind(), body.getPayload()))
                : preview(handler, userId, body.getKind(), body.getPayload());
        JsonNode preparedPayload = Objects.requireNonNull(handler.persistedPayload(body.getKind(), body.getPayload(), preview));
        handler.validatePreparation(body.getKind(), preparedPayload, preview);
        ActionProposal proposal = new ActionProposal();
        proposal.setId(UUID.randomUUID());
        proposal.setUserId(userId);
        proposal.setKind(body.getKind());
        proposal.setPrepareKey(body.getPrepareKey());
        proposal.setState("PENDING");
        proposal.setVersion(1);
        proposal.setPreparationStatus(asynchronous ? "RUNNING" : "READY");
        proposal.setPayload(preparedPayload.deepCopy());
        proposal.setPreview(preview);
        proposal.setTargetVersions(preview.get("targetVersions").deepCopy());
        proposal.setSourceSessionId(body.getSourceSessionId());
        proposal.setSourceMessageId(body.getSourceMessageId());
        proposal.setCreatedAt(OffsetDateTime.now());
        proposal.setUpdatedAt(proposal.getCreatedAt());
        if (mapper.insertIfAbsent(proposal) == 0) {
            // PostgreSQL READ COMMITTED sees the concurrent winner after ON CONFLICT waits.
            ActionProposal winner = mapper.findByPrepareKey(userId, body.getPrepareKey());
            if (winner == null) throw new IllegalStateException("Preparation conflict without durable card");
            return ActionProposalVO.from(winner);
        }
        if (isDiaryDraft(proposal)) {
            var ids = DiaryImageTokens.ids(proposal.getPayload().path("recordDraft").path("rawContent").asText(null));
            if (!ids.isEmpty()) diaryImages.reserve(userId, proposal.getId(), diarySource(proposal), ids);
        }
        if (asynchronous && events != null)
            events.publishEvent(new ActionPreparationRequestedEvent(userId, proposal.getId(), proposal.getVersion()));
        return ActionProposalVO.from(proposal);
    }

    @Override
    @Transactional(noRollbackFor = ActionConflictException.class)
    public ActionProposalVO edit(UUID userId, UUID actionId, ActionEditDTO body) {
        ActionProposal proposal = owned(userId, actionId, true);
        if (body == null) throw invalid("缺少修改内容");
        pending(proposal, body.getExpectedVersion());
        payload(body.getPayload());
        ActionHandler handler = handler(proposal.getKind());
        if (isDiaryDraft(proposal) && body.getPayload().has("diaryImageContent"))
            return editDiaryImages(proposal, handler, body.getPayload().get("diaryImageContent"));
        if (handler instanceof RecordActionHandler record && body.getPayload().has("reanalyzeSegments"))
            return restartRecordPreparation(proposal, record, body.getPayload().get("reanalyzeSegments"));
        ready(proposal);
        handler.validateEdit(proposal.getKind(), proposal.getPayload(), body.getPayload());
        JsonNode edited = body.getPayload().deepCopy();
        if (handler(proposal.getKind()) instanceof RecordActionHandler
                && edited.path("recordDraft") instanceof ObjectNode draft) {
            draft.remove(List.of("suggestionStatus", "suggestionError", "suggestedAxesVersion", "suggestedGrowth"));
        }
        JsonNode preview = preview(handler(proposal.getKind()), userId, proposal.getKind(), edited);
        JsonNode preparedPayload = Objects.requireNonNull(handler(proposal.getKind())
                .persistedPayload(proposal.getKind(), edited, preview));
        handler(proposal.getKind()).validatePreparation(proposal.getKind(), preparedPayload, preview);
        int version = proposal.getVersion();
        proposal.setPayload(preparedPayload.deepCopy());
        proposal.setPreview(preview);
        proposal.setTargetVersions(preview.get("targetVersions").deepCopy());
        save(proposal, version);
        return ActionProposalVO.from(proposal);
    }

    private boolean isDiaryDraft(ActionProposal proposal) {
        return Set.of("record.create", "record.organize").contains(proposal.getKind())
                && proposal.getPayload().path("recordDraft").isObject();
    }

    private Long diarySource(ActionProposal proposal) {
        JsonNode node = proposal.getPayload().path("recordDraft").path("sourceRecordId");
        return node.isIntegralNumber() ? node.asLong() : null;
    }

    private ActionProposalVO editDiaryImages(ActionProposal proposal, ActionHandler handler, JsonNode editedContent) {
        ready(proposal);
        if (!editedContent.isTextual()) throw invalid("日记原始输入必须为文本");
        String raw = editedContent.asText();
        ObjectNode payload = proposal.getPayload().deepCopy();
        ObjectNode draft = (ObjectNode) payload.get("recordDraft");
        String previous = draft.path("rawContent").asText();
        if (!DiaryImageTokens.sameText(previous, raw) || raw.isBlank() || raw.length() > 2000)
            throw invalid("请在原始输入中只增删图片，正文请在分段区编辑");
        if (previous.equals(raw)) return ActionProposalVO.from(proposal);

        draft.put("rawContent", raw);
        if (payload.has("rawContent")) payload.put("rawContent", raw);
        if ("ONLY_SAVE".equals(draft.path("mode").asText())) draft.put("finalContent", raw);
        JsonNode preview = preview(handler, proposal.getUserId(), proposal.getKind(), payload);
        if (!proposal.getTargetVersions().equals(preview.path("targetVersions")))
            throw new ActionConflictException("来源记录已变化，请查看最新记录", proposal);
        JsonNode prepared = handler.persistedPayload(proposal.getKind(), payload, preview);
        handler.validatePreparation(proposal.getKind(), prepared, preview);

        proposal.setPayload(prepared);
        proposal.setPreview(preview);
        save(proposal, proposal.getVersion());
        diaryImages.reserve(proposal.getUserId(), proposal.getId(), diarySource(proposal), DiaryImageTokens.ids(raw));
        // A previous suggestion job cannot finish against the new proposal version.
        if (events != null && isSuggestionPending(proposal))
            events.publishEvent(new RecordSuggestionsRequestedEvent(proposal.getUserId(), proposal.getId(), proposal.getVersion()));
        return ActionProposalVO.from(proposal);
    }

    private ActionProposalVO restartRecordPreparation(ActionProposal proposal, RecordActionHandler handler, JsonNode segments) {
        if (!Set.of("READY", "FAILED").contains(proposal.getPreparationStatus())) ready(proposal);
        String kind = proposal.getKind();
        UUID userId = proposal.getUserId();
        ObjectNode payload = proposal.getPayload().deepCopy();
        JsonNode preview = preparationPreview(handler.beginReanalysis(userId, kind, payload, segments));
        if (!proposal.getTargetVersions().equals(preview.path("targetVersions")))
            throw new ActionConflictException("来源记录已变化，请查看最新记录", proposal);
        JsonNode prepared = handler.persistedPayload(kind, payload, preview);
        handler.validatePreparation(kind, prepared, preview);
        proposal.setPayload(prepared);
        proposal.setPreview(preview);
        proposal.setPreparationStatus("RUNNING");
        proposal.setErrorCode(null);
        save(proposal, proposal.getVersion());
        if (events != null)
            events.publishEvent(new ActionPreparationRequestedEvent(userId, proposal.getId(), proposal.getVersion()));
        return ActionProposalVO.from(proposal);
    }

    @Override
    @Transactional(noRollbackFor = StaleProposalException.class)
    public ActionProposalVO confirm(UUID userId, UUID actionId, ActionConfirmDTO body) {
        ActionProposal proposal = owned(userId, actionId, true);
        if (body == null) throw invalid("缺少确认内容");
        text(body.getRequestId(), "requestId", 240);
        version(body.getExpectedVersion());
        // The action row, not requestId, is the execution gate for every retry/device.
        if (Set.of("EXECUTING", "SUCCEEDED", "FAILED").contains(proposal.getState()))
            return ActionProposalVO.from(proposal);
        pending(proposal, body.getExpectedVersion());
        ready(proposal);
        ActionHandler handler = handler(proposal.getKind());
        JsonNode current = preview(handler, userId, proposal.getKind(), proposal.getPayload());
        if (!proposal.getTargetVersions().equals(current.get("targetVersions"))) {
            int version = proposal.getVersion();
            proposal.setState("STALE");
            proposal.setErrorCode("TARGET_VERSION_CHANGED");
            proposal.setPreview(current);
            save(proposal, version);
            throw new StaleProposalException(proposal);
        }
        int version = proposal.getVersion();
        proposal.setState("EXECUTING");
        proposal.setRequestId(body.getRequestId());
        proposal.setExecutionVersion(version + 1);
        save(proposal, version);
        // Exceptions roll back BOTH domain SQL and proposal; no success is fabricated.
        ActionExecution execution = Objects.requireNonNull(handler.execute(
                AuthorizedAction.issue(CONFIRMATION_PERMIT, proposal)), "handler execution");
        version = proposal.getVersion();
        proposal.setState(execution.state());
        proposal.setResult(execution.result().deepCopy());
        proposal.setErrorCode(execution.errorCode());
        save(proposal, version);
        return ActionProposalVO.from(proposal);
    }

    @Override
    @Transactional(noRollbackFor = ActionConflictException.class)
    public ActionProposalVO cancel(UUID userId, UUID actionId, int expectedVersion) {
        ActionProposal proposal = owned(userId, actionId, true);
        if ("CANCELLED".equals(proposal.getState())) return ActionProposalVO.from(proposal);
        pending(proposal, expectedVersion);
        int version = proposal.getVersion();
        proposal.setState("CANCELLED");
        save(proposal, version);
        if (isDiaryDraft(proposal) && diaryImages != null) diaryImages.discard(userId, actionId);
        return ActionProposalVO.from(proposal);
    }

    @Override
    public ActionProposalVO get(UUID userId, UUID actionId) { return ActionProposalVO.from(owned(userId, actionId, false)); }

    @Override
    public List<ActionProposalVO> listRecordWorkflows(UUID userId) {
        user(userId);
        return mapper.listRecordWorkflows(userId).stream().map(ActionProposalVO::from).toList();
    }

    @Override
    public List<ActionProposalVO> listForSession(UUID userId, UUID sessionId) {
        user(userId);
        if (sessionId == null) throw invalid("缺少 sessionId");
        source(userId, sessionId, null);
        return mapper.listForSession(userId, sessionId).stream().map(ActionProposalVO::from).toList();
    }

    @Override
    @Transactional
    public void completeAsync(UUID actionId, int executionVersion, JsonNode result) {
        if (actionId == null || executionVersion < 1) throw invalid("无效的执行标识");
        ActionProposal proposal = mapper.lockForCompletion(actionId);
        // Old/later duplicate worker callbacks cannot overwrite cancellation or a terminal result.
        if (proposal == null || !"EXECUTING".equals(proposal.getState())
                || !Objects.equals(proposal.getExecutionVersion(), executionVersion)) return;
        payload(result);
        String state = result.path("state").asText("SUCCEEDED");
        ActionExecution execution = new ActionExecution(state, result, result.path("errorCode").asText(null));
        if ("EXECUTING".equals(state)) throw invalid("后台完成结果必须为终态");
        int version = proposal.getVersion();
        proposal.setState(state);
        ObjectNode actual = (ObjectNode) execution.result().deepCopy();
        if (proposal.getResult() != null && proposal.getResult().isObject()) {
            proposal.getResult().fields().forEachRemaining(entry -> {
                if (!actual.has(entry.getKey())) actual.set(entry.getKey(), entry.getValue().deepCopy());
            });
        }
        if ("SAVED_ONLY_FALLBACK".equals(actual.path("outcome").asText()))
            actual.put("message", "已仅保存，未加入记忆");
        proposal.setResult(actual);
        proposal.setErrorCode(execution.errorCode());
        save(proposal, version);
    }

    @Override
    public void completePreparation(UUID userId, UUID actionId, int preparationVersion) {
        if (userId == null || actionId == null || preparationVersion < 1) return;
        ActionProposal proposal = mapper.findOwned(userId, actionId);
        if (proposal == null || !"PENDING".equals(proposal.getState())
                || !"RUNNING".equals(proposal.getPreparationStatus())
                || proposal.getVersion() != preparationVersion) return;

        ActionHandler handler = handler(proposal.getKind());
        int oldVersion = proposal.getVersion();
        try {
            JsonNode completed = preparationPreview(handler.completePreparationPreview(userId,
                    proposal.getKind(), proposal.getPayload()));
            if (!proposal.getTargetVersions().equals(completed.path("targetVersions"))) {
                proposal.setState("STALE");
                proposal.setPreparationStatus("FAILED");
                proposal.setErrorCode("TARGET_VERSION_CHANGED");
                ((ObjectNode) proposal.getPreview()).put("preparationError", "来源记录已变化，请重新准备候选");
            } else {
                JsonNode preparedPayload = Objects.requireNonNull(handler.persistedPayload(
                        proposal.getKind(), proposal.getPayload(), completed));
                handler.validatePreparation(proposal.getKind(), preparedPayload, completed);
                proposal.setPayload(preparedPayload.deepCopy());
                proposal.setPreview(completed);
                proposal.setTargetVersions(completed.path("targetVersions").deepCopy());
                proposal.setPreparationStatus("READY");
            }
        } catch (Exception failure) {
            try {
                JsonNode fallback = preparationPreview(handler.failedPreparationPreview(userId,
                        proposal.getKind(), proposal.getPayload(), failure));
                JsonNode fallbackPayload = Objects.requireNonNull(handler.persistedPayload(
                        proposal.getKind(), proposal.getPayload(), fallback));
                handler.validatePreparation(proposal.getKind(), fallbackPayload, fallback);
                if (!proposal.getTargetVersions().equals(fallback.path("targetVersions")))
                    throw new IllegalStateException("来源记录在准备期间已变化");
                proposal.setPayload(fallbackPayload.deepCopy());
                proposal.setPreview(fallback);
                proposal.setTargetVersions(fallback.path("targetVersions").deepCopy());
                proposal.setPreparationStatus("READY");
                proposal.setErrorCode("CLASSIFICATION_FAILED_SAVED_ONLY");
            } catch (Exception fallbackFailure) {
                proposal.setPreparationStatus("FAILED");
                proposal.setErrorCode("PREPARATION_FAILED");
                ((ObjectNode) proposal.getPreview()).put("preparationError", "候选准备失败，请稍后重新准备");
            }
        }
        proposal.setVersion(oldVersion + 1);
        proposal.setUpdatedAt(OffsetDateTime.now());
        if (mapper.save(proposal, oldVersion) != 1) return;
        if (events != null && isSuggestionPending(proposal)) {
            try {
                events.publishEvent(new RecordSuggestionsRequestedEvent(userId, actionId, proposal.getVersion()));
            } catch (org.springframework.core.task.TaskRejectedException rejected) {
                mapper.failSuggestions(userId, actionId, proposal.getVersion());
            }
        }
    }

    @Override
    public void completeRecordSuggestions(UUID userId, UUID actionId, int version) {
        var proposal = mapper.findOwned(userId, actionId);
        if (!isSuggestionPending(proposal) || proposal.getVersion() != version
                || !(handler(proposal.getKind()) instanceof RecordActionHandler record)) return;
        try {
            JsonNode updated = preparationPreview(record.suggestionsPreview(userId, proposal.getKind(), proposal.getPayload()));
            if (!proposal.getTargetVersions().equals(updated.path("targetVersions"))) {
                mapper.failSuggestions(userId, actionId, version);
                return;
            }
            proposal.setPayload(record.persistedPayload(proposal.getKind(), proposal.getPayload(), updated));
            proposal.setPreview(updated);
            mapper.saveSuggestions(proposal, version);
        } catch (RuntimeException failure) {
            mapper.failSuggestions(userId, actionId, version);
        }
    }

    private boolean isSuggestionPending(ActionProposal proposal) {
        return proposal != null && "PENDING".equals(proposal.getState())
                && "READY".equals(proposal.getPreparationStatus())
                && "PENDING".equals(proposal.getPayload().path("recordDraft").path("suggestionStatus").asText());
    }

    private ActionProposal owned(UUID userId, UUID actionId, boolean lock) {
        user(userId);
        if (actionId == null) throw invalid("缺少操作卡 ID");
        ActionProposal proposal = lock ? mapper.lockOwned(userId, actionId) : mapper.findOwned(userId, actionId);
        if (proposal == null || !userId.equals(proposal.getUserId())) throw new BusinessException(4041, "操作卡不存在");
        return proposal;
    }

    private void source(UUID userId, UUID sessionId, Long messageId) {
        if (messageId != null && sessionId == null) throw invalid("消息来源必须包含会话");
        if (sessionId != null && !mapper.sessionOwned(userId, sessionId)) throw new BusinessException(4041, "会话不存在");
        if (messageId != null && !mapper.sourceMessageOwned(userId, sessionId, messageId))
            throw new BusinessException(4041, "用户消息不存在");
    }

    private ActionHandler handler(String kind) {
        if (kind == null || !handlers.containsKey(kind)) throw invalid("不支持的操作类型");
        return handlers.get(kind);
    }

    private JsonNode preview(ActionHandler handler, UUID userId, String kind, JsonNode payload) {
        JsonNode preview = handler.validateAndPreview(userId, kind, payload.deepCopy());
        if (preview == null || !preview.isObject() || !preview.path("targetVersions").isObject())
            throw new IllegalStateException("Action preview requires server-derived targetVersions");
        return preview.deepCopy();
    }

    private JsonNode preparationPreview(JsonNode preview) {
        if (preview == null || !preview.isObject() || !preview.path("targetVersions").isObject())
            throw new IllegalStateException("Action preview requires server-derived targetVersions");
        return preview.deepCopy();
    }

    private void pending(ActionProposal proposal, Integer expectedVersion) {
        version(expectedVersion);
        if (expectedVersion != proposal.getVersion()) throw new ActionConflictException("操作卡已更新，请重新查看后确认", proposal);
        if (!"PENDING".equals(proposal.getState())) throw new ActionConflictException("操作卡已不可修改或确认", proposal);
    }

    private void ready(ActionProposal proposal) {
        if (!"READY".equals(proposal.getPreparationStatus())) throw new ActionConflictException("候选尚未准备完成", proposal);
    }

    private void save(ActionProposal proposal, int expectedVersion) {
        proposal.setVersion(expectedVersion + 1);
        proposal.setUpdatedAt(OffsetDateTime.now());
        if (mapper.save(proposal, expectedVersion) != 1) throw new IllegalStateException("Action version update lost its lock");
    }

    private static void user(UUID id) { if (id == null) throw new BusinessException(401, "请先登录"); }
    private static void version(Integer value) { if (value == null || value < 1) throw invalid("expectedVersion 必须为正整数"); }
    private static void payload(JsonNode node) { if (node == null || !node.isObject()) throw invalid("内容必须为 JSON 对象"); }
    private static void text(String value, String field, int max) {
        if (value == null || value.isBlank() || value.length() > max) throw invalid(field + " 不合法");
    }
    private static BusinessException invalid(String message) { return new BusinessException(400, message); }
}
