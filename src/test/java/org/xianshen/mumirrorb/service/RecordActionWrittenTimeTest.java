package org.xianshen.mumirrorb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.xianshen.mumirrorb.action.ActionExecution;
import org.xianshen.mumirrorb.action.AuthorizedAction;
import org.xianshen.mumirrorb.action.RecordActionHandler;
import org.xianshen.mumirrorb.config.RecordMemoryProperties;
import org.xianshen.mumirrorb.mapper.ChunkMapper;
import org.xianshen.mumirrorb.mapper.RecordMapper;
import org.xianshen.mumirrorb.pojo.DO.ActionProposal;
import org.xianshen.mumirrorb.pojo.DO.Record;
import org.xianshen.mumirrorb.pojo.VO.RecordVO;
import org.xianshen.mumirrorb.service.impl.ActionProposalServiceImpl;

import java.lang.reflect.Constructor;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RecordActionWrittenTimeTest {
    private final UUID userId = UUID.randomUUID();
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void confirmedDraftKeepsTheTimeItWasWrittenNotTheConfirmationTime() throws Exception {
        OffsetDateTime writtenAt = OffsetDateTime.parse("2026-12-05T22:41:43+08:00");
        OffsetDateTime confirmedAt = OffsetDateTime.parse("2026-12-06T12:53:53+08:00");

        RecordService records = mock(RecordService.class);
        RecordMapper mapper = mock(RecordMapper.class);
        var publisher = mock(org.springframework.context.ApplicationEventPublisher.class);
        RecordActionHandler handler = new RecordActionHandler(mock(RecordDraftService.class), records, mapper,
                mock(ChunkMapper.class), json, mock(SettingsService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "events", publisher);

        var createdVO = new RecordVO();
        createdVO.setId(285L);
        when(records.create(any(), any())).thenReturn(createdVO);
        Record stored = Record.builder().id(285L).userId(userId).content("昨晚和炎辉聊天。")
                .source("user").createdAt(confirmedAt).updatedAt(confirmedAt).build();
        when(mapper.selectOne(any())).thenReturn(stored);

        var payload = json.createObjectNode().put("rawContent", "昨晚和炎辉聊天。");
        var draft = payload.putObject("recordDraft");
        draft.put("mode", "ONLY_SAVE").put("preparationStatus", "SAVE_ONLY").put("rawContent", "昨晚和炎辉聊天。")
                .put("finalContent", "昨晚和炎辉聊天。").put("indexPolicyVersion", 0);
        draft.putArray("segments").addObject().put("draftId", UUID.randomUUID().toString())
                .put("text", "昨晚和炎辉聊天。");

        var proposal = new ActionProposal();
        proposal.setId(UUID.randomUUID());
        proposal.setUserId(userId);
        proposal.setKind("record.create");
        proposal.setPayload(payload);
        proposal.setTargetVersions(json.createObjectNode());
        proposal.setExecutionVersion(1);
        proposal.setCreatedAt(writtenAt);

        Constructor<ActionProposalServiceImpl.ConfirmationPermit> ctor =
                ActionProposalServiceImpl.ConfirmationPermit.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        AuthorizedAction action = AuthorizedAction.issue(ctor.newInstance(), proposal);

        ActionExecution result = handler.execute(action);
        assertEquals("APPLIED", result.result().path("outcome").asText());

        ArgumentCaptor<Record> saved = ArgumentCaptor.forClass(Record.class);
        verify(mapper).updateById(saved.capture());
        assertEquals(writtenAt.toInstant(), saved.getValue().getCreatedAt().toInstant());
        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(published.capture());
        var event = published.getValue();
        org.junit.jupiter.api.Assertions.assertTrue(
                event instanceof org.xianshen.mumirrorb.summary.RecordConfirmedEvent);
        var confirmedEvent = (org.xianshen.mumirrorb.summary.RecordConfirmedEvent) event;
        assertEquals(userId, confirmedEvent.userId());
        assertEquals(285L, confirmedEvent.recordId());
    }
}
