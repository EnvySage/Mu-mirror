package org.xianshen.mumirrorb.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.xianshen.mumirrorb.mapper.AgentRunMapper;
import org.xianshen.mumirrorb.mapper.ChatSessionMapper;
import org.xianshen.mumirrorb.mapper.DiaryRecallAccessMapper;
import org.xianshen.mumirrorb.pojo.DO.AgentRun;
import org.xianshen.mumirrorb.pojo.DO.ChatSession;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DiaryRecallDiagnosticsServiceTest {
    @Test
    void filtersRevokedCandidatesAndReadsBeforeReturningDiagnostics() {
        var owner = UUID.randomUUID();
        var runId = UUID.randomUUID();
        var sessionId = UUID.randomUUID();
        var runs = mock(AgentRunMapper.class);
        var sessions = mock(ChatSessionMapper.class);
        var access = mock(DiaryRecallAccessMapper.class);
        var service = new DiaryRecallDiagnosticsService(runs, sessions, access, new ObjectMapper());
        var run = AgentRun.builder().runId(runId).userId(owner).sessionId(sessionId)
                .userMessageId(20L).status("completed").build();
        when(runs.findByRunId(runId)).thenReturn(run);
        when(sessions.selectById(sessionId)).thenReturn(ChatSession.builder().id(sessionId).userId(owner).build());
        assertNull(service.get(runId, owner).diaryRecall());
        assertThrows(RunNotFoundException.class, () -> service.get(runId, UUID.randomUUID()));
        verifyNoInteractions(access);

        run.setMetricsJson("""
                {"diary_recall":{"problem_type":"detail","candidate_record_ids":[11,12],
                "reads":[{"record_id":11,"chunk_ids":[21,22],"offset":0,"status":"full"}],
                "coverage":"full","cited_record_ids":[11,12]}}
                """);
        when(access.selectReadableRefs(owner, Set.of(11L, 12L), Set.of(21L, 22L)))
                .thenReturn(List.of(new DiaryRecallAccessMapper.ReadableRef(11L, 21L)));
        var filtered = service.get(runId, owner).diaryRecall();
        assertEquals(List.of(11L), filtered.candidateRecordIds());
        assertEquals(List.of(), filtered.reads());
        assertEquals("unknown", filtered.coverage());
        assertEquals(List.of(11L), filtered.citedRecordIds());
    }
}
