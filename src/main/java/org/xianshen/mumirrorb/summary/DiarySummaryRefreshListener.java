package org.xianshen.mumirrorb.summary;

import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDate;
import java.time.ZoneId;

/** Runs after the confirmation transaction commits, on the summary executor. */
@Component
@RequiredArgsConstructor
public class DiarySummaryRefreshListener {
    private final DiarySummaryRefresher refresher;

    @Async("diarySummaryExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRecordConfirmed(RecordConfirmedEvent event) {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        refresher.refresh(event.userId(), event.recordId(), today);
    }
}
