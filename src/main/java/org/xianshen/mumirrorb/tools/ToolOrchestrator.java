package org.xianshen.mumirrorb.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class ToolOrchestrator {
    private final ToolRegistry registry;
    private final ObjectMapper objectMapper;

    /** Validate arguments before invoking a tool with the trusted user turn. */
    private ToolExecutionResult executeAllowed(ToolExecutor executor, UUID userId, UUID sessionId,
                                               Long sourceMessageId, Map<String, Object> args) throws Exception {
        if (args == null || hasAuthorityArgument(args)) throw new IllegalArgumentException("Untrusted authority argument");
        if (executor.effect() != ToolEffect.PREPARE_WRITE) throw new IllegalArgumentException("Tool effect is not allowed");
        if (sessionId == null || sourceMessageId == null) throw new IllegalArgumentException("Preparation requires a persisted user turn");
        String normalized = objectMapper.writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .writeValueAsString(args);
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest((executor.name() + "#" + normalized).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String key = "tool:" + sourceMessageId + ":" + java.util.HexFormat.of().formatHex(digest);
        return executor.execute(userId, args, new ToolCallContext(sessionId, sourceMessageId, key));
    }

    private boolean hasAuthorityArgument(Object value) {
        if (value instanceof Map<?,?> map) {
            for (var entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey()).replace("_", "").toLowerCase(java.util.Locale.ROOT);
                if (java.util.Set.of("userid", "confirmed", "confirmation", "preparekey", "sourcesessionid", "sourcemessageid", "requestid").contains(key)
                        || hasAuthorityArgument(entry.getValue())) return true;
            }
        } else if (value instanceof Iterable<?> list) {
            for (Object child : list) if (hasAuthorityArgument(child)) return true;
        }
        return false;
    }

    /** Executes one graph_v2 request to prepare a user-confirmable card. */
    public ToolExecutionResult prepareAgentAction(UUID userId, UUID sessionId, Long sourceMessageId,
                                                  String toolName, String argsJson) throws Exception {
        if (argsJson == null || argsJson.isBlank() || argsJson.length() > 12_000) {
            throw new IllegalArgumentException("Prepare action arguments are missing or too large");
        }
        ToolExecutor executor = registry.get(toolName)
                .orElseThrow(() -> new IllegalArgumentException("Unknown prepare tool"));
        if (executor.effect() != ToolEffect.PREPARE_WRITE
                || !(toolName.startsWith("prepare_")
                     || org.xianshen.mumirrorb.discipline.ApplyDisciplineCompletionTool.NAME.equals(toolName))) {
            throw new IllegalArgumentException("Only confirmation-card or direct discipline tools are allowed here");
        }
        Map<String, Object> args = parseArgs(argsJson);
        return executeAllowed(executor, userId, sessionId, sourceMessageId, args);
    }

    private Map<String, Object> parseArgs(String argsJson) throws Exception {
        if (argsJson == null || argsJson.isBlank()) {
            return new java.util.LinkedHashMap<>();
        }
        Map<String, Object> args = objectMapper.readValue(argsJson,
                new TypeReference<Map<String, Object>>() {
                });
        return args == null ? new java.util.LinkedHashMap<>() : args;
    }
}
