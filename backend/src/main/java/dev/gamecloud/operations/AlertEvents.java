package dev.gamecloud.operations;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
public class AlertEvents {
    private final OperationStore store;
    private final Clock clock;

    public AlertEvents(OperationStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void quota(UUID owner, String kind, String description) {
        if (owner != null && !dev.gamecloud.reliability.WorkerCoordinator.current()) store.alert(owner, null, kind, "WARNING", description, clock.instant());
    }

    public void resolution(UUID scope, String kind) {
        store.resolve(scope, kind, clock.instant());
    }

    public void backupFailed(UUID owner, UUID server, String description) {
        store.alert(owner, server, "BACKUP_FAILED", "ERROR", description, clock.instant());
    }
}
