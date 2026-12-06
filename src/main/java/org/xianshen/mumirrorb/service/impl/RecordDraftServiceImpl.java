package org.xianshen.mumirrorb.service.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.xianshen.mumirrorb.grpc.AiGrpcClient;
import org.xianshen.mumirrorb.grpc.gen.RecordProcessorProto;
import org.xianshen.mumirrorb.pipeline.ClassifyItemConverter;
import org.xianshen.mumirrorb.pipeline.TimeSubstitutionApplier;
import org.xianshen.mumirrorb.pojo.DTO.RecordDraftDTO;
import org.xianshen.mumirrorb.pojo.VO.SettingsVO;
import org.xianshen.mumirrorb.service.RecordDraftService;
import org.xianshen.mumirrorb.service.SettingsService;

import org.xianshen.mumirrorb.vault.DiaryImageTokens;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class RecordDraftServiceImpl implements RecordDraftService {
    private static final ZoneId RECORD_ZONE = ZoneId.of("Asia/Shanghai");
    private final AiGrpcClient aiGrpcClient;
    private final SettingsService settingsService;
    @org.springframework.beans.factory.annotation.Autowired
    private org.xianshen.mumirrorb.config.RecordMemoryProperties recordMemoryProperties =
            new org.xianshen.mumirrorb.config.RecordMemoryProperties();
    @org.springframework.beans.factory.annotation.Autowired
    private org.xianshen.mumirrorb.service.TodoRegistryService todoRegistryService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.xianshen.mumirrorb.ledger.LedgerDiaryContext ledgerDiaryContext;

    @Override
    public RecordDraftDTO prepare(UUID userId, RecordDraftDTO input) {
        return prepare(userId, input, false);
    }

    @Override
    public RecordDraftDTO prepareCore(UUID userId, RecordDraftDTO input) {
        return prepare(userId, input, true);
    }

    @Override
    public void reanalyzeCore(UUID userId, RecordDraftDTO draft) {
        var requested = draft.getSegments();
        var texts = requested.stream().map(segment -> DiaryImageTokens.withoutImages(segment.getText())).toList();
        if (texts.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("片段需包含可分析的文字");
        var response = aiGrpcClient.diaryLockedCore(userId, texts);
        if (response.getSkip() || !texts.equals(response.getItemsList().stream()
                .map(RecordProcessorProto.ClassifyItem::getContent).toList()))
            throw new IllegalStateException("分析结果与已确认的片段不一致");
        var analyzed = new ArrayList<RecordDraftDTO.Segment>();
        for (int i = 0; i < requested.size(); i++) {
            var source = requested.get(i);
            var segment = segment(response.getItems(i), texts.get(i));
            segment.setDraftId(source.getDraftId());
            segment.setMemoryEnabled(source.isMemoryEnabled());
            segment.setEmbeddingEnabled(source.getEmbeddingEnabled());
            segment.setTodoEnabled(false);
            analyzed.add(segment);
        }
        draft.setSegments(analyzed);
        draft.setPreparationStatus("READY");
        draft.setSuggestionStatus("PENDING");
    }

    private RecordDraftDTO prepare(UUID userId, RecordDraftDTO input, boolean core) {
        if (userId == null || input == null) throw new IllegalArgumentException("缺少用户或记录候选");
        String raw = input.getRawContent();
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("记录内容不能为空");
        if (raw.length() > 2000) throw new IllegalArgumentException("记录内容不能超过 2000 字");

        RecordDraftDTO draft = new RecordDraftDTO();
        draft.setSourceRecordId(input.getSourceRecordId());
        draft.setSourceRecordVersion(input.getSourceRecordVersion());
        draft.setRawContent(raw);
        draft.setIndexPolicyVersion(recordMemoryProperties.indexPolicyVersion());
        draft.setFinalContent(input.getFinalContent() == null ? raw : input.getFinalContent());
        draft.setPrivateInput(input.isPrivateInput());
        draft.setAxesVersion(0);

        SettingsVO settings = settingsService.getSettings(userId);
        String requestedMode = input.getMode() == null || input.getMode().isBlank()
                ? settings.getDefaultRecordMode() : input.getMode();
        if (requestedMode == null || requestedMode.isBlank()) requestedMode = "ONLY_SAVE";
        if (!List.of("ONLY_SAVE", "AI_ASSISTED").contains(requestedMode))
            throw new IllegalArgumentException("记录模式只允许 ONLY_SAVE 或 AI_ASSISTED");

        // A genuinely private entry cannot enter any model path, even if an old UI sends AI_ASSISTED.
        String analysisText = DiaryImageTokens.withoutImages(raw);
        if (input.isPrivateInput() || "ONLY_SAVE".equals(requestedMode) || analysisText.isBlank()) {
            saveOnly(draft, input.isPrivateInput() ? "private input" : null);
            return draft;
        }

        draft.setMode("AI_ASSISTED");
        try {
            String referenceDate = LocalDate.now(RECORD_ZONE).toString();
            String context = core || ledgerDiaryContext == null ? analysisText
                    : ledgerDiaryContext.withLinkedFacts(userId, input.getSourceRecordId(), analysisText);
            boolean selective = draft.getIndexPolicyVersion() == 1;
            RecordProcessorProto.ClassifyResponse response = core
                    ? aiGrpcClient.diaryCore(userId, analysisText, !selective, referenceDate)
                    : selective ? aiGrpcClient.classify(userId, context, true, referenceDate)
                    : aiGrpcClient.classifySingle(userId, context, null, referenceDate);
            if (response.getSkip() || response.getItemsCount() == 0)
                throw new IllegalStateException(response.getSkipReason().isBlank() ? "分类未返回候选" : response.getSkipReason());
            if (core && !withoutWhitespace(analysisText).equals(withoutWhitespace(response.getItemsList().stream()
                    .map(RecordProcessorProto.ClassifyItem::getContent).collect(java.util.stream.Collectors.joining()))))
                throw new IllegalStateException("整理正文与原文不一致");
            List<RecordDraftDTO.Segment> segments = new ArrayList<>();
            List<java.util.Map<String,Object>> todos = new ArrayList<>();
            for (RecordProcessorProto.ClassifyItem item : response.getItemsList()) {
                String body = selective && !item.getContent().isBlank() ? DiaryImageTokens.withoutImages(item.getContent()) : analysisText;
                if (selective && response.getItemsCount() > 1 && item.getContent().isBlank())
                    throw new IllegalStateException("拆分片段缺少正文");
                String resolved = TimeSubstitutionApplier.apply(body, item.getTimeSubstitutionsList());
                RecordDraftDTO.Segment segment = segment(item, resolved);
                if (core) segment.setTodoEnabled(false);
                if (selective && body.equals(resolved) && item.hasPolishedText()
                        && !item.getPolishedText().isBlank() && item.getPolishedText().length() <= 2000
                        && body.replaceAll("(?U)\\s+", " ").strip().equals(
                            item.getPolishedText().replaceAll("(?U)\\s+", " ").strip())) {
                    segment.setPolishedText(item.getPolishedText());
                }
                segment.setEmbeddingEnabled(!selective || !item.hasEmbeddingEnabled() || item.getEmbeddingEnabled());
                if (selective && !item.getEmbeddingReason().isBlank())
                    segment.setEmbeddingReason(item.getEmbeddingReason().substring(0, Math.min(200,item.getEmbeddingReason().length())));
                segments.add(segment);
                if (item.hasRefersToTodo() && todoRegistryService != null) {
                    try {
                        var reference = item.getRefersToTodo();
                        var todo = todoRegistryService.ownedActive(userId, reference.getTodoId());
                        String status = reference.getSuggestedStatus().toLowerCase(java.util.Locale.ROOT);
                        if (List.of("not_started", "in_progress", "completed").contains(status)) {
                            todos.add(java.util.Map.of("todoId",todo.getId(),"title",todo.getTitle(),
                                    "currentStatus",todo.getCurrentStatus(),"suggestedStatus",status));
                            segment.setTodoEnabled(false);
                        }
                    } catch (org.xianshen.mumirrorb.common.exception.BusinessException ignored) {
                        // Unowned/deleted references never become proposed links.
                    }
                }
                if (!selective) break;
            }
            draft.setSegments(segments);
            draft.setFinalContent(String.join("\n",segments.stream().map(RecordDraftDTO.Segment::getText).toList()));
            draft.setTodoSuggestions(todos);
            draft.setPreparationStatus("READY");
            if (core) {
                draft.setSuggestionStatus("PENDING");
                return draft;
            }
            draft.setAxesVersion(Math.toIntExact(aiGrpcClient.growthAxesVersion(userId)));
            var allowedAxes = aiGrpcClient.growthAxisIds(userId);
            draft.setGrowthSuggestions(response.getGrowthSuggestionsList().stream().filter(s -> allowedAxes.contains(s.getDimensionId())).map(s -> {
                var suggestion = new java.util.LinkedHashMap<String,Object>();
                suggestion.put("dimensionId", s.getDimensionId()); suggestion.put("points", s.getPoints() < 0 || s.getPoints() > 5 ? 0 : s.getPoints()); suggestion.put("reason", s.getReason()); return (Object)suggestion;
            }).toList());
            draft.setPreparationStatus("READY");
            draft.setPreparationError(null);
        } catch (Exception e) {
            log.warn("记录候选分类失败，降级为待确认的仅保存候选: {}", e.getMessage());
            saveOnly(draft, core ? "未生成可审核的正文。可以重试，或仅保存原文。" : e.getMessage());
        }
        return draft;
    }

    private static String withoutWhitespace(String value) {
        return value.replaceAll("(?U)\\s+", "");
    }

    @Override
    public void addSuggestions(UUID userId, RecordDraftDTO draft) {
        long axesVersion = aiGrpcClient.growthAxesVersion(userId);
        var response = aiGrpcClient.diarySuggestions(userId,
                draft.getSegments().stream().map(segment -> DiaryImageTokens.withoutImages(segment.getText())).toList());
        if (response == null) {
            draft.setSuggestionStatus("NONE");
            return;
        }
        if (response.getSkip() || response.getItemsCount() != draft.getSegments().size()
                || axesVersion != aiGrpcClient.growthAxesVersion(userId))
            throw new IllegalStateException("建议与当前日记或成长维度不一致");
        var axes = aiGrpcClient.growthAxisIds(userId);
        draft.setSuggestedGrowth(response.getGrowthSuggestionsList().stream()
                .filter(s -> axes.contains(s.getDimensionId()) && s.getPoints() >= 0 && s.getPoints() <= 5)
                .<Object>map(s -> java.util.Map.of("dimensionId", s.getDimensionId(),
                        "points", s.getPoints(), "reason", s.getReason())).toList());
        draft.setSuggestedAxesVersion(axesVersion);
        var todos = new java.util.LinkedHashMap<Long, java.util.Map<String,Object>>();
        if (todoRegistryService != null) for (var item : response.getItemsList()) {
            if (!item.hasRefersToTodo()) continue;
            var ref = item.getRefersToTodo();
            try {
                var todo = todoRegistryService.ownedActive(userId, ref.getTodoId());
                String status = ref.getSuggestedStatus().toLowerCase(java.util.Locale.ROOT);
                if (List.of("not_started", "in_progress", "completed").contains(status)
                        && !"completed".equals(todo.getCurrentStatus()) && !status.equals(todo.getCurrentStatus()))
                    todos.putIfAbsent(todo.getId(), java.util.Map.of("todoId", todo.getId(), "title",
                            todo.getTitle(), "currentStatus", todo.getCurrentStatus(), "suggestedStatus", status));
            } catch (org.xianshen.mumirrorb.common.exception.BusinessException ignored) {
                // A hint whose target disappeared while the model ran is no longer relevant.
            }
        }
        draft.setTodoSuggestions(new ArrayList<>(todos.values()));
        draft.setSuggestionStatus("READY");
    }

    private void saveOnly(RecordDraftDTO draft, String reason) {
        draft.setMode("ONLY_SAVE");
        draft.setFinalContent(draft.getRawContent());
        RecordDraftDTO.Segment segment = new RecordDraftDTO.Segment();
        segment.setDraftId(UUID.randomUUID());
        segment.setText(draft.getRawContent());
        segment.setMemoryEnabled(false);
        draft.setSegments(List.of(segment));
        draft.setPreparationStatus(reason == null ? "READY" : "SAVE_ONLY");
        draft.setPreparationError(reason);
    }

    private RecordDraftDTO.Segment segment(RecordProcessorProto.ClassifyItem item, String text) {
        RecordDraftDTO.Segment segment = new RecordDraftDTO.Segment();
        segment.setDraftId(UUID.randomUUID());
        segment.setText(text);
        segment.setTitle(item.getTitle());
        segment.setSummary(item.getSummary());
        segment.setContentType(ClassifyItemConverter.convertContentType(item.getContentType()));
        segment.setMoods(ClassifyItemConverter.convertMoods(item.getMoodsList()));
        segment.setKeywords(item.getKeywordsList());
        segment.setTags(new ArrayList<>(item.getUserTagsList()));
        segment.setTaskStatus(ClassifyItemConverter.convertTaskStatus(item.getStatus()));
        // 用户选择 AI 整理即视为同意这段内容进入 Mirror 记忆；后续可在记忆管理中停止。
        segment.setMemoryEnabled(true);
        segment.setTodoEnabled("todo".equals(segment.getContentType()));
        return segment;
    }
}
