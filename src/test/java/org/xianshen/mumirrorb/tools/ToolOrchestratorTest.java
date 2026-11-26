package org.xianshen.mumirrorb.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.grpc.gen.CommonProto;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ToolOrchestratorTest {
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID SESSION_ID = UUID.randomUUID();

    static final class PreparationProbe implements ToolExecutor {
        int calls;
        ToolCallContext context;
        @Override public String name() { return "prepare_probe"; }
        @Override public ToolEffect effect() { return ToolEffect.PREPARE_WRITE; }
        @Override public ToolDefinition definition() { return new ToolDefinition(name(), "prepare", "{}", effect()); }
        @Override public ToolExecutionResult execute(UUID user, Map<String,Object> args) { throw new AssertionError("context required"); }
        @Override public ToolExecutionResult execute(UUID user, Map<String,Object> args, ToolCallContext context) {
            this.context=context; calls++;
            return ToolExecutionResult.builder().success(true).summary("待确认").payload(Map.of()).build();
        }
    }

    @Test
    void preparationRequiresTrustedTurnAndUsesStableNormalizedCallKey() throws Exception {
        var preparation = new PreparationProbe();
        var runner = new ToolOrchestrator(new ToolRegistry(List.of(preparation)), new ObjectMapper());
        assertThrows(IllegalArgumentException.class, () -> runner.prepareAgentAction(
                USER_ID, SESSION_ID, null, "prepare_probe", "{}"));
        assertEquals(0, preparation.calls);
        runner.prepareAgentAction(USER_ID, SESSION_ID, 71L, "prepare_probe",
                "{\"title\":\"material\",\"notes\":\"tomorrow\"}");
        String key = preparation.context.prepareKey();
        runner.prepareAgentAction(USER_ID, SESSION_ID, 71L, "prepare_probe",
                "{\"notes\":\"tomorrow\",\"title\":\"material\"}");
        assertEquals(key, preparation.context.prepareKey());
        runner.prepareAgentAction(USER_ID, SESSION_ID, 72L, "prepare_probe",
                "{\"title\":\"material\",\"notes\":\"tomorrow\"}");
        assertNotEquals(key, preparation.context.prepareKey());
    }

    @Test
    void graphPrepareDispatchAllowsOnlyRegisteredPrepareWriteToolsAndTrustedContext() throws Exception {
        var preparation = new PreparationProbe();
        var read = new EchoTool();
        var orchestrator = new ToolOrchestrator(new ToolRegistry(List.of(preparation, read)), new ObjectMapper());

        ToolExecutionResult result = orchestrator.prepareAgentAction(USER_ID, SESSION_ID, 71L,
                "prepare_probe", "{\"title\":\"材料\"}");

        assertTrue(result.isSuccess());
        assertEquals(1, preparation.calls);
        assertEquals(71L, preparation.context.sourceMessageId());
        assertEquals(SESSION_ID, preparation.context.sessionId());
        assertThrows(IllegalArgumentException.class, () -> orchestrator.prepareAgentAction(
                USER_ID, SESSION_ID, 71L, "echo_tool", "{}"));
        assertThrows(IllegalArgumentException.class, () -> orchestrator.prepareAgentAction(
                USER_ID, SESSION_ID, 71L, "prepare_probe", "{\"userId\":\"forged\"}"));
        assertEquals(1, preparation.calls);
    }

    @Test
    void prepareWriteProtoSpecsExcludeReadToolsAndRetainEffect() {
        var registryWithBoth = new ToolRegistry(List.of(new PreparationProbe(), new EchoTool()));

        assertEquals(List.of("prepare_probe"), registryWithBoth.prepareWriteProtoSpecs().stream()
                .map(CommonProto.ToolSpec::getName).toList());
        assertEquals("PREPARE_WRITE", registryWithBoth.prepareWriteProtoSpecs().get(0).getEffect());
    }

    @Test
    void registryRejectsMissingOrMismatchedEffectAndHasNoSubmissionEffect() {
        ToolExecutor undeclared=org.mockito.Mockito.mock(ToolExecutor.class);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,()->new ToolRegistry(List.of(undeclared)));
        assertEquals(List.of(ToolEffect.READ,ToolEffect.PREPARE_WRITE),List.of(ToolEffect.values()));
        assertEquals("READ", new ToolRegistry(List.of(new EchoTool())).toProtoSpecs().get(0).getEffect());
    }

    static final class EchoTool implements ToolExecutor {

    @Override
    public org.xianshen.mumirrorb.tools.ToolEffect effect() { return org.xianshen.mumirrorb.tools.ToolEffect.READ; }
        int calls = 0;

        @Override
        public String name() {
            return "echo_tool";
        }

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition(name(), "echo", "{}");
        }

        @Override
        public ToolExecutionResult execute(UUID userId, Map<String, Object> args) {
            calls++;
            return ToolExecutionResult.builder()
                    .success(true)
                    .summary("echo_tool:1次")
                    .payload(Map.of("echo", args))
                    .build();
        }
    }

}
