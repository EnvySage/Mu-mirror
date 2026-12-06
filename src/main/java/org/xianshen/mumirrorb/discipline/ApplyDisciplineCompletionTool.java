package org.xianshen.mumirrorb.discipline;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.tools.ToolCallContext;
import org.xianshen.mumirrorb.tools.ToolDefinition;
import org.xianshen.mumirrorb.tools.ToolEffect;
import org.xianshen.mumirrorb.tools.ToolExecutionResult;
import org.xianshen.mumirrorb.tools.ToolExecutor;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Applies an AI-selected batch of discipline completions directly, without a
 * confirmation card. Title selection is the model's job; Java only verifies the
 * titles against today's real list and writes the batch atomically.
 */
@Component
@RequiredArgsConstructor
public class ApplyDisciplineCompletionTool implements ToolExecutor {
    public static final String NAME = "apply_discipline_completion";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final DisciplineService discipline;
    private final ConversationHistoryMapper messages;
    private final ObjectMapper json;

    @Override public String name() { return NAME; }
    @Override public ToolEffect effect() { return ToolEffect.PREPARE_WRITE; }

    @Override public ToolDefinition definition() {
        return new ToolDefinition(NAME,
                "按用户意图直接勾选或取消勾选今天自律清单中的一项或多项，并返回当天清单。"
                        + "标题必须逐字来自今天的清单；repeat 可选 DAILY 或 ONCE，用于同名任务。"
                        + "本工具会立即写库，不需要用户确认；全部已完成时不要调用。",
                "{items:[{title:string(1..120),completed:boolean,repeat?:DAILY|ONCE}]}",
                effect());
    }

    @Override public ToolExecutionResult execute(UUID user, Map<String, Object> args) {
        throw new IllegalArgumentException("自律勾选需要可信聊天消息");
    }

    @Override public ToolExecutionResult execute(UUID user, Map<String, Object> args, ToolCallContext context) {
        if (context == null || context.sessionId() == null || context.sourceMessageId() == null)
            throw new IllegalArgumentException("缺少当前聊天消息");
        var message = messages.selectById(context.sourceMessageId());
        if (message == null || !user.equals(message.getUserId()) || !context.sessionId().equals(message.getSessionId())
                || !"user".equals(message.getRole()) || message.getCreatedAt() == null)
            throw new IllegalArgumentException("缺少当前账号的聊天消息");
        var today = LocalDate.now(ZONE);
        if (!message.getCreatedAt().atZoneSameInstant(ZONE).toLocalDate().equals(today))
            return ToolExecutionResult.builder().success(false).summary("这条请求已经跨过北京时间零点，请针对今天的清单重新发起。")
                    .payload(Map.of("requiresTargetSelection", false)).build();

        List<Map<String, Object>> requested = parseItems(args);
        var day = discipline.day(user, "today");
        if (!day.date().equals(today))
            return failure("今天的自律清单还没准备好，请稍后重试");

        Map<String, List<DisciplineService.Item>> byTitle = new LinkedHashMap<>();
        for (var item : day.items()) byTitle.computeIfAbsent(item.title(), key -> new ArrayList<>()).add(item);

        List<DisciplineService.BatchTarget> targets = new ArrayList<>();
        LinkedHashSet<String> changed = new LinkedHashSet<>();
        LinkedHashSet<UUID> seen = new LinkedHashSet<>();
        for (var entry : requested) {
            String title = String.valueOf(entry.get("title")).trim();
            boolean completed = Boolean.TRUE.equals(entry.get("completed"));
            String repeat = entry.get("repeat") == null ? "" : String.valueOf(entry.get("repeat")).toUpperCase();
            List<DisciplineService.Item> candidates = byTitle.getOrDefault(title, List.of()).stream()
                    .filter(item -> repeat.isBlank() || repeat.equals(item.repeat().name()))
                    .toList();
            if (candidates.isEmpty()) return failure("今天的自律清单里没有「" + title + "」，请核对任务名称");
            if (candidates.size() > 1) return failure("今天有多个同名的「" + title + "」，请在卡片里手动选择");
            var item = candidates.get(0);
            if (!seen.add(item.id())) continue;
            if (item.completed() != completed) changed.add((completed ? "勾选：" : "取消：") + item.title());
            targets.add(new DisciplineService.BatchTarget(item.id(), completed, item.version()));
        }
        if (targets.isEmpty()) return failure("没有可执行的自律变更");

        DisciplineService.Day updated;
        try {
            updated = discipline.applyCompletions(user, day.date(), targets);
        } catch (BusinessException error) {
            return ToolExecutionResult.builder().success(false).summary(error.getMessage())
                    .payload(Map.of("requiresTargetSelection", false)).build();
        }

        List<Map<String, Object>> items = updated.items().stream().map(item -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", item.id().toString());
            row.put("title", item.title());
            row.put("repeat", item.repeat().name());
            row.put("completed", item.completed());
            row.put("version", item.version());
            return row;
        }).toList();
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("date", updated.date().toString());
        card.put("changed", List.copyOf(changed));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("disciplineCard", card);
        payload.put("day", Map.of("date", updated.date().toString(), "completed", updated.completed(),
                "total", updated.total(), "items", items));
        String summary = changed.isEmpty() ? "清单状态没有变化"
                : (changed.size() == 1 ? changed.iterator().next() : "已更新 " + changed.size() + " 项自律任务");
        return ToolExecutionResult.builder().success(true).summary(summary).payload(payload).build();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseItems(Map<String, Object> args) {
        Object raw = args == null ? null : args.get("items");
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size() > 50)
            throw new IllegalArgumentException("items 必须为 1..50 项的数组");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Object value : list) {
            if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException("items 元素必须为对象");
            Object title = map.get("title");
            Object completed = map.get("completed");
            if (!(title instanceof String text) || text.isBlank() || text.length() > 120 || !(completed instanceof Boolean))
                throw new IllegalArgumentException("items 元素必须包含 title 和 completed");
            items.add((Map<String, Object>) map);
        }
        return items;
    }

    private ToolExecutionResult failure(String summary) {
        return ToolExecutionResult.builder().success(false).summary(summary)
                .payload(Map.of("requiresTargetSelection", false)).build();
    }
}
