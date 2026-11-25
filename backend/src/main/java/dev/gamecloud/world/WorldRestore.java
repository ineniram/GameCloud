package dev.gamecloud.world;

import java.time.Instant;
import java.util.UUID;

public record WorldRestore(UUID id, UUID serverId, UUID backupId, boolean replaceWorld, State state,
                           String failure, Instant updatedAt) {
    public enum State { QUEUED, APPLYING, READY, FAILED }

    public boolean pending() {
        return state == State.QUEUED || state == State.APPLYING;
    }
}
