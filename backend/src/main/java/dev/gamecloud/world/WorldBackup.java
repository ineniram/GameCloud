package dev.gamecloud.world;

import dev.gamecloud.domain.Server.Hosting;
import java.time.Instant;
import java.util.UUID;

public record WorldBackup(UUID id, UUID ownerId, UUID serverId, String minecraftVersion, Hosting hosting,
                         String objectKey, Kind kind, State state, Long triggerRevision, Instant createdAt,
                         Instant updatedAt, long sizeBytes, long rawBytes, String checksum, String failure) {
    public enum Kind { MANUAL, SCHEDULED, SHUTDOWN }
    public enum State { QUEUED, CREATING, READY, FAILED, DELETING, DELETED }
}
