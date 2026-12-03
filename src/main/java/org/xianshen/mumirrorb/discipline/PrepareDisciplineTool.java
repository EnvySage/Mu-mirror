package org.xianshen.mumirrorb.discipline;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.action.DisciplineCompletionHandler;
import org.xianshen.mumirrorb.mapper.ConversationHistoryMapper;
import org.xianshen.mumirrorb.pojo.DTO.ActionPrepareDTO;
import org.xianshen.mumirrorb.service.ActionProposalService;
import org.xianshen.mumirrorb.tools.*;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
public class PrepareDisciplineTool implements ToolExecutor {
    public static final String NAME = "prepare_discipline_completion";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String POLITE = "(?:请|麻烦)?\\s*(?:帮我|给我|替我)?\\s*";
    private static final String LIST = "(?:今天|今日)(?:的)?自律(?:清单|任务)?(?:里的|中的|里|中|的)?";
    private static final String OP = "(取消勾选|撤销勾选|勾选(?:完成)?|标记为(?:已|未)完成)";
    private static final String TARGET = "(?:(每天|仅今天)的)?([^\\r\\n]{1,122}?)";
    private static final Pattern ACTION_FIRST = Pattern.compile("^" + POLITE + OP + "\\s*" + LIST + "\\s*" + TARGET + "[。！!]?$");
    private static final Pattern TARGET_FIRST = Pattern.compile("^" + POLITE + "(?:把|将)?" + LIST + "\\s*" + TARGET
            + "\\s*" + OP + "[。！!]?$");

    private final DisciplineService discipline;
    private final ConversationHistoryMapper messages;
    private final ActionProposalService actions;
    private final ObjectMapper json;

    @Override public String name() { return NAME; }
    @Override public ToolEffect effect() { return ToolEffect.PREPARE_WRITE; }
    @Override public ToolDefinition definition() {
        return new ToolDefinition(NAME, "仅当用户本轮明确要求勾选或取消勾选今天自律的指定任务时准备操作卡。"
                + "例如「帮我勾选今天自律里的『运动一小时』」。查询、讨论、建议或历史日期不使用此工具。"
                + "任务和动作由 Java 从本轮原文匹配；请传空对象。", "{}", effect());
    }

    @Override public ToolExecutionResult execute(UUID user, Map<String, Object> args) {
        throw new IllegalArgumentException("准备自律操作卡需要可信聊天消息");
    }

    @Override public ToolExecutionResult execute(UUID user, Map<String, Object> args, ToolCallContext context) {
        if (context == null || context.sessionId() == null || context.sourceMessageId() == null
                || context.prepareKey() == null || args == null || !args.isEmpty())
            throw new IllegalArgumentException("自律操作卡参数无效");
        var message = messages.selectById(context.sourceMessageId());
        if (message == null || !user.equals(message.getUserId()) || !context.sessionId().equals(message.getSessionId())
                || !"user".equals(message.getRole()) || message.getCreatedAt() == null)
            throw new IllegalArgumentException("缺少当前账号的聊天消息");
        var request = parse(message.getContent());
        if (request == null)
            return clarify("请明确说要勾选或取消勾选今天自律清单中的哪一项。");
        var day = discipline.day(user, "today");
        if (!day.date().equals(message.getCreatedAt().atZoneSameInstant(ZONE).toLocalDate()))
            return clarify("这条请求已经跨过北京时间零点，请针对今天的清单重新发起。");

        List<DisciplineService.Item> matches = day.items().stream()
                .filter(item -> item.title().equals(request.title())
                        && (request.repeat() == null || request.repeat() == item.repeat()))
                .toList();
        if (matches.isEmpty()) return clarify("今天的自律清单里没有找到这个标题，请核对任务名称。");
        if (matches.size() > 1)
            return clarify("今天有多项同名的自律任务。请重发完整请求，例如「帮我"
                    + (request.completed() ? "勾选" : "取消勾选") + "今天自律里的每天的『"
                    + request.title() + "』」。也可以指定「仅今天的」，同类型同名项请在日历中选择。");
        var item = matches.get(0);
        if (item.completed() == request.completed())
            return clarify("「" + item.title() + "」目前" + (item.completed() ? "已勾选完成。" : "未勾选。"));
        var payload = json.createObjectNode().put("date", day.date().toString()).put("itemId", item.id().toString())
                .put("completed", request.completed()).put("expectedVersion", item.version());
        var card = actions.prepare(user, new ActionPrepareDTO(DisciplineCompletionHandler.KIND,
                payload, context.prepareKey(), context.sessionId(), context.sourceMessageId()));
        return ToolExecutionResult.builder().success(true).summary("自律操作卡已准备")
                .payload(Map.of("proposal", card)).build();
    }

    static Request parse(String text) {
        if (text == null) return null;
        var actionFirst = ACTION_FIRST.matcher(text.strip());
        if (actionFirst.matches()) return request(actionFirst.group(1), actionFirst.group(2), actionFirst.group(3));
        var targetFirst = TARGET_FIRST.matcher(text.strip());
        if (targetFirst.matches()) return request(targetFirst.group(3), targetFirst.group(1), targetFirst.group(2));
        return null;
    }

    private static Request request(String op, String repeat, String rawTitle) {
        String title = rawTitle.strip();
        char close = switch (title.isEmpty() ? 0 : title.charAt(0)) {
            case '「' -> '」';
            case '『' -> '』';
            case '“' -> '”';
            case '"' -> '"';
            default -> 0;
        };
        if (title.length() > 1 && close != 0 && title.charAt(title.length() - 1) == close) {
            title = title.substring(1, title.length() - 1);
        } else if (close != 0 || title.endsWith("?") || title.endsWith("？")) {
            return null;
        }
        if (title.isBlank()) return null;
        var type = repeat == null ? null : "每天".equals(repeat) ? DisciplineService.Repeat.DAILY : DisciplineService.Repeat.ONCE;
        return new Request(title, type, !(op.startsWith("取消") || op.startsWith("撤销") || op.contains("未")));
    }

    private static ToolExecutionResult clarify(String text) {
        return ToolExecutionResult.builder().success(true).summary("自律任务需要核对")
                .payload(Map.of("requiresTargetSelection", true, "disciplineClarification", text)).build();
    }

    record Request(String title, DisciplineService.Repeat repeat, boolean completed) {}
}
