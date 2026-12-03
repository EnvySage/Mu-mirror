
package org.xianshen.mumirrorb.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.xianshen.mumirrorb.agent.DiaryRecallDiagnosticsService;
import org.xianshen.mumirrorb.pojo.R;

import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/mirror/runs")
@ConditionalOnProperty(prefix = "agent", name = "diary-recall-diagnostics-enabled", havingValue = "true")
public class DiaryRecallDiagnosticsController {
    private final DiaryRecallDiagnosticsService diagnostics;

    @GetMapping("/{runId}/diary-recall-diagnostics")
    public R<DiaryRecallDiagnosticsService.Diagnostics> get(@PathVariable UUID runId) {
        UUID userId = UUID.fromString((String) SecurityContextHolder.getContext().getAuthentication().getPrincipal());
        return R.ok("查询成功", diagnostics.get(runId, userId));
    }
}
