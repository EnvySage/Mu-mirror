
package org.xianshen.mumirrorb.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.xianshen.mumirrorb.mapper.AgentRunMapper;
import org.xianshen.mumirrorb.mapper.ChatSessionMapper;
import org.xianshen.mumirrorb.mapper.DiaryRecallAccessMapper;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "agent", name = "diary-recall-diagnostics-enabled", havingValue = "true")
public class DiaryRecallDiagnosticsService {
    private final AgentRunMapper runs;
    private final ChatSessionMapper sessions;
    private final DiaryRecallAccessMapper access;
    private final ObjectMapper objectMapper;

    public Diagnostics get(UUID runId, UUID userId) {
        var run = AgentRunControl.requireOwnedRun(runs, sessions, runId, userId);
        DiaryRecallTrace trace = parseTrace(run.getMetricsJson());
        if (trace != null && !trace.recordIds().isEmpty()) {
            trace = trace.authorized(access.selectReadableRefs(userId, trace.recordIds(), trace.chunkIds()));
        }
        return new Diagnostics(runId, run.getStatus(), trace);
    }

    private DiaryRecallTrace parseTrace(String metrics) {
        if (metrics == null || metrics.isBlank()) return null;
        try {
            JsonNode trace = objectMapper.readTree(metrics).path("diary_recall");
            return trace.isObject() ? objectMapper.treeToValue(trace, DiaryRecallTrace.class) : null;
        } catch (com.fasterxml.jackson.core.JsonProcessingException badMetrics) {
            // Old runs or damaged diagnostic data remain readable through the normal run endpoint.
            return null;
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Diagnostics(UUID runId, String status, DiaryRecallTrace diaryRecall) { }
}
