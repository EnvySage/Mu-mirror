package org.xianshen.mumirrorb.agent;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.xianshen.mumirrorb.common.exception.BusinessException;
import org.xianshen.mumirrorb.discipline.DisciplineService;
import org.xianshen.mumirrorb.mapper.AgentRunMapper;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AgentDisciplineCommand {
    static final String COMMAND = "get_discipline_day";
    static final String SLOT = "get_discipline_day:0";

    private final AgentRunMapper runs;
    private final DisciplineService discipline;

    @Transactional
    public Day read(VerifiedGrant grant, UUID requestRun, String date) {
        if (grant == null || !COMMAND.equals(grant.command()) || !SLOT.equals(grant.slot())
                || !grant.runId().equals(requestRun)) throw AgentCommandException.forbidden();
        var run = runs.lockByRunId(requestRun);
        if (run == null || !grant.userId().equals(run.getUserId()) || !grant.sessionId().equals(run.getSessionId()))
            throw AgentCommandException.forbidden();
        OffsetDateTime now = OffsetDateTime.now();
        if (!"graph_v2".equals(run.getEngine()) || !"live".equals(run.getMode()) || !"running".equals(run.getStatus())
                || run.getLeaseExpiresAt() == null || !run.getLeaseExpiresAt().isAfter(now) || !grant.expiresAt().isAfter(now))
            throw AgentCommandException.conflict("RUN_NOT_EXECUTABLE");

        try {
            var day = discipline.day(run.getUserId(), date);
            return new Day(day.date(), day.today(), day.editable(), day.completed(), day.total(), day.items().stream()
                    .map(item -> new Item(item.title(), item.repeat(), item.completed())).toList());
        } catch (BusinessException error) {
            throw AgentCommandException.invalid("INVALID_DISCIPLINE_DATE");
        }
    }

    public record Day(LocalDate date, LocalDate today, boolean editable, long completed, int total, List<Item> items) {}
    public record Item(String title, DisciplineService.Repeat repeat, boolean completed) {}
}
