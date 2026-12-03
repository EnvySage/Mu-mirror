package org.xianshen.mumirrorb.action;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.discipline.DisciplineService;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class DisciplineCompletionHandler implements ActionHandler {
    public static final String KIND = "discipline.set_completion";
    private final DisciplineService discipline;
    private final ObjectMapper json;

    @Override public Set<String> kinds() {
        return Set.of(KIND);
    }

    @Override public JsonNode validateAndPreview(UUID owner, String kind, JsonNode payload) {
        var target = target(payload);
        var item = discipline.completionTarget(owner, target.date(), target.id());
        var preview = json.createObjectNode()
                .put("title", item.title())
                .put("description", target.date() + " · " + (target.completed() ? "勾选完成" : "取消勾选"))
                .put("requiresConfirmation", true);
        preview.putObject("targetVersions").put("disciplineItem", Long.toString(item.version()));
        return preview;
    }

    @Override public void validatePreparation(String kind, JsonNode payload, JsonNode preview) {
        if (target(payload).version() != preview.path("targetVersions").path("disciplineItem").asLong())
            throw new BusinessException(409, "任务已更新，请刷新后重试");
    }

    @Override public void validateEdit(String kind, JsonNode original, JsonNode edited) {
        if (!original.equals(edited)) throw new BusinessException(400, "请重新准备自律操作卡");
    }

    @Override public ActionExecution execute(AuthorizedAction action) {
        var target = target(action.getPayload());
        var result = discipline.confirmCompletion(action.getUserId(), target.date(), target.id(),
                target.completed(), target.version());
        return ActionExecution.applied(json.createObjectNode().put("date", target.date().toString())
                .put("itemId", result.id().toString()).put("completed", result.completed()).put("version", result.version()));
    }

    private static Target target(JsonNode payload) {
        if (payload == null || !payload.isObject() || payload.size() != 4 || !payload.path("completed").isBoolean()
                || !payload.path("expectedVersion").isIntegralNumber()
                || !payload.path("expectedVersion").canConvertToLong() || payload.path("expectedVersion").asLong() < 1)
            throw new BusinessException(400, "自律确认参数无效");
        try {
            return new Target(DisciplineService.parseDate(payload.path("date").asText()),
                    UUID.fromString(payload.path("itemId").asText()), payload.path("completed").asBoolean(),
                    payload.path("expectedVersion").asLong());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "自律任务标识无效");
        }
    }

    private record Target(LocalDate date, UUID id, boolean completed, long version) {}
}
