package org.xianshen.mumirrorb.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.config.AgentProperties;
import org.xianshen.mumirrorb.config.ChatEngineProperties;
import org.xianshen.mumirrorb.discipline.DisciplineService;
import org.xianshen.mumirrorb.mapper.AgentRunMapper;
import org.xianshen.mumirrorb.pojo.DO.AgentRun;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentDisciplineCommandTest {
    @Test void restrictsTheSignedCommandToItsActiveRunAndOwner() {
        UUID user = UUID.randomUUID(), session = UUID.randomUUID(), runId = UUID.randomUUID();
        var properties = new AgentProperties();
        properties.setCommandHmacKey("test-only-command-signature-secret-00001");
        var grants = new AgentWriteGrantService(properties, new ChatEngineProperties(), new ObjectMapper());
        var invocation = new ChatInvocation(user, session, runId, UUID.randomUUID(), 1, "今天自律", "graph_v2");
        var grant = grants.verify(grants.authorizeDisciplineRead(invocation).orElseThrow());
        var mapper = mock(AgentRunMapper.class);
        var discipline = mock(DisciplineService.class);
        var command = new AgentDisciplineCommand(mapper, discipline);
        var run = AgentRun.builder().runId(runId).userId(user).sessionId(session).engine("graph_v2").mode("live")
                .status("running").leaseExpiresAt(OffsetDateTime.now().plusMinutes(1)).build();
        when(mapper.lockByRunId(runId)).thenReturn(run);
        LocalDate date = LocalDate.of(2026, 12, 2);
        when(discipline.day(user, "today")).thenReturn(new DisciplineService.Day(date, date, true, 0, 0, List.of()));
        assertEquals(date, command.read(grant, runId, "today").date());
        assertThrows(AgentCommandException.class, () -> command.read(grant, UUID.randomUUID(), "today"));
        run.setStatus("completed");
        assertThrows(AgentCommandException.class, () -> command.read(grant, runId, "today"));
        run.setStatus("running");
        run.setUserId(UUID.randomUUID());
        assertThrows(AgentCommandException.class, () -> command.read(grant, runId, "today"));
        verify(discipline, times(1)).day(user, "today");
    }
}
