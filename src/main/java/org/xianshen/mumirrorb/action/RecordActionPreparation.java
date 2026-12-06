package org.xianshen.mumirrorb.action;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.enums.RecordStatus;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.pojo.DO.Chunk;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.pojo.DTO.RecordDraftDTO;
import org.xianshen.mumirrorb.pojo.DTO.RecordDTO;
import org.xianshen.mumirrorb.pojo.DTO.TodoResolutionDTO;
import org.xianshen.mumirrorb.service.RecordDraftService;
import org.xianshen.mumirrorb.service.RecordService;
import org.xianshen.mumirrorb.vault.DiaryImageTokens;

import java.time.OffsetDateTime;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

import static org.xianshen.mumirrorb.action.RecordActionHandler.*;

/** RecordActionPreparation keeps the service entry points and transaction boundaries in RecordActionHandler. */
final class RecordActionPreparation {
    private final RecordActionHandler owner;
    RecordActionPreparation(RecordActionHandler owner) { this.owner=owner; }


     public Set<String> kinds() { return owner.KINDS; }




    public boolean asynchronousPreparation(UUID userId, String kind, JsonNode payload) {
        if (!owner.KINDS.contains(kind) || "record.delete".equals(kind)) return false;
        if (payload.path("privateInput").asBoolean(false) || "ONLY_SAVE".equals(payload.path("mode").asText())) return false;
        if ("AI_ASSISTED".equals(payload.path("mode").asText())) return true;
        return "AI_ASSISTED".equals(owner.settingsService.getSettings(userId).getDefaultRecordMode());
    }




    public JsonNode initialPreparationPreview(UUID userId, String kind, JsonNode payload) {
        owner.validatePayload(kind, payload);
        Record source = "record.organize".equals(kind) ? owner.ownedSource(userId, owner.sourceId(payload)) : null;
        owner.validateOrganizeSource(userId, source);
        Record correction = owner.correctionSource(userId, payload);
        RecordDraftDTO draft = owner.draftInput(payload, source);
        draft.setIndexPolicyVersion(owner.recordMemoryProperties.indexPolicyVersion());
        if (draft.getMode() == null || draft.getMode().isBlank())
            draft.setMode(source == null ? owner.defaultMode(userId, payload) : "AI_ASSISTED");
        draft.setFinalContent(draft.getRawContent());
        draft.setPreparationStatus("RUNNING");
        draft.setAxesVersion(0);
        draft.setGrowthSuggestions(List.of());
        var segment = new RecordDraftDTO.Segment();
        segment.setDraftId(UUID.randomUUID());
        segment.setText(draft.getRawContent());
        draft.setSegments(List.of(segment));
        ObjectNode preview = owner.preview(source, draft, "RUNNING");
        owner.addCorrectionTarget(preview, correction);
        return preview;
    }




    public JsonNode beginReanalysis(UUID userId, String kind, ObjectNode payload, JsonNode edits) {
        ensureOriginalPolicy(payload);
        JsonNode previous = payload.path("recordDraft");
        if (!"AI_ASSISTED".equals(previous.path("mode").asText())
                || previous.path("privateInput").asBoolean() || payload.path("privateInput").asBoolean())
            throw owner.invalid("只有 AI 整理候选可重新分析");
        if (!edits.isArray() || edits.isEmpty() || edits.size() > 20)
            throw owner.invalid("候选片段数量须为 1..20");

        var draft = new RecordDraftDTO();
        draft.setRawContent(previous.path("rawContent").asText(null));
        draft.setMode("AI_ASSISTED");
        draft.setIndexPolicyVersion(owner.recordMemoryProperties.indexPolicyVersion());
        draft.setPreparationStatus(REANALYZING);
        for (JsonNode edit : edits) {
            if (!edit.path("text").isTextual() || !edit.path("memoryEnabled").isBoolean()
                    || !edit.path("embeddingEnabled").isBoolean())
                throw owner.invalid("片段正文、记忆授权或索引设置格式无效");
            var segment = new RecordDraftDTO.Segment();
            segment.setDraftId(UUID.randomUUID());
            segment.setText(DiaryImageTokens.withoutImages(edit.get("text").asText()));
            segment.setMemoryEnabled(edit.get("memoryEnabled").asBoolean());
            segment.setEmbeddingEnabled(edit.get("embeddingEnabled").asBoolean());
            draft.getSegments().add(segment);
        }
        draft.setFinalContent(String.join("\n", draft.getSegments().stream().map(RecordDraftDTO.Segment::getText).toList()));
        payload.remove("todoResolutions");
        payload.set("recordDraft", owner.json.valueToTree(draft));
        return validateAndPreview(userId, kind, payload);
    }

    public JsonNode completePreparationPreview(UUID userId, String kind, JsonNode payload) {
        ensureOriginalPolicy(payload);
        ObjectNode sourcePayload = (ObjectNode) payload.deepCopy();
        JsonNode pending = sourcePayload.remove("recordDraft");
        if (pending != null && REANALYZING.equals(pending.path("preparationStatus").asText())) {
            var draft = owner.json.convertValue(pending, RecordDraftDTO.class);
            owner.drafts.reanalyzeCore(userId, draft);
            sourcePayload.set("recordDraft", owner.json.valueToTree(draft));
        }
        JsonNode completed = validateAndPreview(userId, kind, sourcePayload, true);
        ensureOriginalPolicy(payload);
        return completed;
    }




    public JsonNode suggestionsPreview(UUID userId, String kind, JsonNode payload) {
        var updated = (ObjectNode) payload.deepCopy();
        var draft = owner.json.convertValue(updated.path("recordDraft"), RecordDraftDTO.class);
        try {
            owner.drafts.addSuggestions(userId, draft);
        } catch (RuntimeException error) {
            draft.setSuggestionStatus("FAILED");
            draft.setSuggestionError("成长和待办建议暂未生成，仍可保存正文。");
            draft.setSuggestedGrowth(List.of());
            draft.setSuggestedAxesVersion(null);
            draft.setTodoSuggestions(List.of());
        }
        updated.set("recordDraft", owner.json.valueToTree(draft));
        return validateAndPreview(userId, kind, updated);
    }

    public JsonNode failedPreparationPreview(UUID userId, String kind, JsonNode payload, Exception error) {
        ensureOriginalPolicy(payload);
        if (REANALYZING.equals(payload.path("recordDraft").path("preparationStatus").asText()))
            throw new IllegalStateException("重新分析失败，保留用户编辑后的片段以便重试", error);
        ObjectNode sourcePayload = (ObjectNode) payload.deepCopy();
        sourcePayload.remove("recordDraft");
        sourcePayload.put("mode", "ONLY_SAVE");
        Record source = "record.organize".equals(kind) ? owner.ownedSource(userId, owner.sourceId(sourcePayload)) : null;
        owner.validateOrganizeSource(userId, source);
        Record correction = owner.correctionSource(userId, sourcePayload);
        RecordDraftDTO fallback = owner.draftInput(sourcePayload, source);
        fallback.setIndexPolicyVersion(owner.recordMemoryProperties.indexPolicyVersion());
        fallback.setMode("ONLY_SAVE");
        fallback.setFinalContent(fallback.getRawContent());
        fallback.setPreparationStatus("SAVE_ONLY");
        fallback.setPreparationError("AI 分类失败，已降级为仅保存候选");
        fallback.setAxesVersion(0);
        fallback.setGrowthSuggestions(List.of());
        var segment = new RecordDraftDTO.Segment();
        segment.setDraftId(UUID.randomUUID());
        segment.setText(fallback.getRawContent());
        fallback.setSegments(List.of(segment));
        ObjectNode preview = owner.preview(source, fallback, "READY");
        owner.addCorrectionTarget(preview, correction);
        return preview;
    }

    private void ensureOriginalPolicy(JsonNode payload) {
        if (payload.has("recordDraft") && payload.path("recordDraft").path("indexPolicyVersion").asInt(0)
                != owner.recordMemoryProperties.indexPolicyVersion())
            throw new BusinessException(409, "索引策略已变化，请保留原稿并重新准备候选");
    }




    public JsonNode validateAndPreview(UUID userId, String kind, JsonNode payload) {
        return validateAndPreview(userId, kind, payload, false);
    }

    private JsonNode validateAndPreview(UUID userId, String kind, JsonNode payload, boolean core) {
        if ("record.delete".equals(kind)) return owner.deletePreview(userId, payload);
        owner.validatePayload(kind, payload);
        Record source = "record.organize".equals(kind) ? owner.ownedSource(userId, owner.sourceId(payload)) : null;
        owner.validateOrganizeSource(userId, source);
        Record correction = owner.correctionSource(userId, payload);
        if (payload.has("recordDraft")) owner.validateDraftShape(payload.get("recordDraft"));
        RecordDraftDTO draft = payload.has("recordDraft")
                ? owner.json.convertValue(payload.get("recordDraft"), RecordDraftDTO.class)
                : core ? owner.drafts.prepareCore(userId, owner.draftInput(payload, source))
                       : owner.drafts.prepare(userId, owner.draftInput(payload, source));
        if (!Objects.equals(draft.getIndexPolicyVersion(), owner.recordMemoryProperties.indexPolicyVersion()))
            throw new BusinessException(409, "索引策略已变化，请保留原稿并重新准备候选");
        if (payload.has("recordDraft") && "AI_ASSISTED".equals(draft.getMode())) {
            JsonNode segments = payload.path("recordDraft").path("segments");
            for (int i = 0; i < draft.getSegments().size(); i++)
                if (!segments.path(i).has("memoryEnabled")) draft.getSegments().get(i).setMemoryEnabled(true);
        }
        if (source != null && !DiaryImageTokens.sameText(source.getContent(), draft.getRawContent()))
            throw owner.invalid("整理候选原文与来源记录不一致");
        draft.setSourceRecordId(source == null ? null : source.getId());
        draft.setSourceRecordVersion(source == null ? null : owner.version(source));
        owner.normalizeSingleFinalContent(draft);
        ObjectNode preview = owner.preview(source, draft, draft.getPreparationStatus());
        owner.addCorrectionTarget(preview, correction);
        return preview;
    }




    public JsonNode persistedPayload(String kind, JsonNode payload, JsonNode preview) {
        if ("record.delete".equals(kind)) return payload.deepCopy();
        ObjectNode saved = payload.deepCopy();
        saved.set("recordDraft", preview.path("recordDraft").deepCopy());
        return saved;
    }




    public void validateEdit(String kind, JsonNode originalPayload, JsonNode editedPayload) {
        JsonNode originalDraft = originalPayload.path("recordDraft");
        boolean wasPrivate = originalPayload.path("privateInput").asBoolean(false)
                || originalDraft.path("privateInput").asBoolean(false);
        JsonNode editedDraft = editedPayload.path("recordDraft");
        if (!DiaryImageTokens.ids(originalDraft.path("rawContent").asText(null))
                .equals(DiaryImageTokens.ids(editedDraft.path("rawContent").asText(null))))
            throw owner.invalid("请通过原始输入修改日记图片");
        if (REANALYZING.equals(editedDraft.path("preparationStatus").asText()))
            throw owner.invalid("请通过重新分析提交当前片段");
        if (originalDraft.path("indexPolicyVersion").asInt(0) != editedDraft.path("indexPolicyVersion").asInt(0))
            throw new BusinessException(409, "候选索引策略由服务器生成，请重新准备候选");
        boolean remainsPrivate = editedPayload.path("privateInput").asBoolean(false) || editedDraft.path("privateInput").asBoolean(false);
        if (wasPrivate && (!remainsPrivate || !"ONLY_SAVE".equals(editedDraft.path("mode").asText())))
            throw owner.invalid("私有输入不能改为 AI 整理或记忆授权");
    }




    public void validatePreparation(String kind, JsonNode payload, JsonNode preview) {
        if ("record.delete".equals(kind)) return;
        RecordDraftDTO draft = owner.json.convertValue(payload.path("recordDraft"), RecordDraftDTO.class);
        owner.validateDraft(draft);
        for (RecordDraftDTO.Segment segment : draft.getSegments()) {
            if (segment.getText() == null || segment.getText().isBlank() || segment.getText().length() > 2000)
                throw owner.invalid("片段内容不能为空且不能超过 2000 字");
        }
    }
}
