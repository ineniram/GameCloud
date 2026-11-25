package dev.gamecloud.domain;

import java.time.Instant;
import java.util.UUID;

public record Server(
        UUID id, String name, String game, String version, int memoryMib, int maxPlayers,
        boolean eulaAccepted, State state, Operation pendingOperation, String infrastructureId,
        Integer port, String failure, Instant createdAt, Instant updatedAt, long revision, UUID ownerId, Hosting hosting, String region,
        String instanceType, String players, Instant expiresAt, int hostingGeneration
) {
    public Server(UUID id, String name, String game, String version, int memoryMib, int maxPlayers,
                  boolean eulaAccepted, State state, Operation pendingOperation, String infrastructureId,
                  Integer port, String failure, Instant createdAt, Instant updatedAt, long revision) {
        this(id, name, game, version, memoryMib, maxPlayers, eulaAccepted, state, pendingOperation,
                infrastructureId, port, failure, createdAt, updatedAt, revision, null, Hosting.LOCAL,
                null, null, "", null);
    }

    public Server(UUID id, String name, String game, String version, int memoryMib, int maxPlayers,
                  boolean eulaAccepted, State state, Operation pendingOperation, String infrastructureId,
                  Integer port, String failure, Instant createdAt, Instant updatedAt, long revision,
                  UUID ownerId, Hosting hosting, String region, String instanceType, String players, Instant expiresAt) {
        this(id, name, game, version, memoryMib, maxPlayers, eulaAccepted, state, pendingOperation,
                infrastructureId, port, failure, createdAt, updatedAt, revision, ownerId, hosting, region,
                instanceType, players, expiresAt, 0);
    }

    public enum Hosting { LOCAL, AWS }

    public enum Operation {
        START, STOP, RESTART, DELETE, HIBERNATE, RECOVER
    }

    public enum State {
        CREATED, PROVISIONING, STARTING, RUNNING, STOPPING, STOPPED, FAILED, DELETING, DELETED;

        public State begin(Operation operation) {
            return switch (operation) {
                case START, RECOVER -> switch (this) {
                    case CREATED, STOPPED, FAILED -> PROVISIONING;
                    default -> null;
                };
                case STOP, RESTART, HIBERNATE -> this == RUNNING ? STOPPING : null;
                case DELETE -> switch (this) {
                    case CREATED, RUNNING, STOPPED, FAILED -> DELETING;
                    default -> null;
                };
            };
        }

        public boolean canAdvanceTo(State next) {
            return switch (this) {
                case PROVISIONING -> next == STARTING || next == FAILED;
                case STARTING -> next == RUNNING || next == FAILED;
                case RUNNING -> next == FAILED;
                case STOPPING -> next == RUNNING || next == STOPPED || next == PROVISIONING || next == FAILED;
                case DELETING -> next == DELETED || next == FAILED;
                default -> false;
            };
        }
    }
}
