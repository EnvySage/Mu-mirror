package org.xianshen.mumirrorb.discipline;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Slf4j
@Component
@RequiredArgsConstructor
public class DisciplineArchive {
    private final DisciplineService discipline;

    @Async("disciplineArchiveExecutor")
    @EventListener(ApplicationReadyEvent.class)
    public void backfill() {
        try {
            UUID cursor = null;
            while (true) {
                var owners = discipline.pendingOwners(cursor);
                if (owners.isEmpty()) return;
                for (UUID owner : owners) {
                    try {
                        while (discipline.archive(owner)) { /* Each batch commits independently. */ }
                    } catch (RuntimeException error) {
                        log.warn("Could not archive daily discipline for {}", owner, error);
                    }
                }
                cursor = owners.get(owners.size() - 1);
            }
        } catch (RuntimeException error) {
            log.warn("Could not scan pending daily discipline archive; the next run will retry", error);
        }
    }
}
