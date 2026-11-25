package dev.gamecloud.service;

import dev.gamecloud.domain.Server;
import dev.gamecloud.domain.Server.Hosting;
import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.Server.State;
import dev.gamecloud.domain.ServerSpec;
import dev.gamecloud.exception.ApiException;
import dev.gamecloud.game.Minecraft;
import dev.gamecloud.infrastructure.aws.AwsSettings;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldCoordinator;
import dev.gamecloud.world.WorldRequests;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class ServerService {
    public static final int CAPACITY = 4;
    private final ServerRepository repository;
    private final AwsSettings aws;

    private final WorldRequests worlds;
    private final WorldCoordinator coordinator;
    private final dev.gamecloud.operations.AlertEvents alerts;

    public ServerService(ServerRepository repository, AwsSettings aws, WorldRequests worlds, WorldCoordinator coordinator,
                         dev.gamecloud.operations.AlertEvents alerts) {
        this.repository = repository;
        this.aws = aws;
        this.worlds = worlds;
        this.coordinator = coordinator;
        this.alerts = alerts;
    }

    @Transactional
    public Server create(UUID owner, ServerSpec spec) {
        if (!Minecraft.VERSIONS.contains(spec.version()) || !Minecraft.MEMORY.contains(spec.memoryMib())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Choose a supported Minecraft version and memory allocation.");
        }
        Hosting hosting = spec.hosting() == null ? Hosting.LOCAL : spec.hosting();
        List<String> players = spec.players() == null ? List.of() : spec.players();
        if (hosting == Hosting.AWS) {
            if (!aws.supports(spec.region(), spec.instanceType(), spec.memoryMib()) || !spec.costAccepted()
                    || players.isEmpty() || players.size() > spec.maxPlayers()
                    || players.stream().anyMatch(name -> name == null || !name.matches("[A-Za-z0-9_]{3,16}"))) {
                throw new ApiException(HttpStatus.BAD_REQUEST,
                        "AWS requires supported hardware and region, cost consent, and a valid Minecraft player allowlist.");
            }
        } else if (spec.region() != null || spec.instanceType() != null || !players.isEmpty() || spec.costAccepted()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cloud settings require AWS hosting.");
        }
        repository.lockInventory();
        if (repository.countOwned(owner, hosting) >= (hosting == Hosting.LOCAL ? CAPACITY : AwsSettings.PER_USER)
                || repository.countActive(hosting) >= (hosting == Hosting.LOCAL ? CAPACITY : aws.maxServers())) {
            alerts.quota(owner, "SERVER_QUOTA_" + hosting.name(), "The " + hosting + " server quota was reached.");
            throw new ApiException(HttpStatus.CONFLICT, "The " + hosting + " server quota has been reached.");
        }
        alerts.resolution(owner, "SERVER_QUOTA_" + hosting.name());
        var server = repository.insert(UUID.randomUUID(), owner, spec, Minecraft.GAME, hosting, String.join(",", players));
        if (spec.restoreBackupId() != null) worlds.queueInitial(server, spec.restoreBackupId(), false);
        return server;
    }

    public List<Server> list(UUID owner) {
        return repository.listOwned(owner);
    }

    public Server get(UUID owner, UUID id) {
        return find(owner, id, false);
    }

    @Transactional
    public Server request(UUID owner, UUID id, Operation operation) {
        var current = find(owner, id, true);
        if (current.hosting() == Hosting.AWS && (operation == Operation.START || operation == Operation.RESTART)
                && (!aws.enabled() || current.expiresAt() != null && !current.expiresAt().isAfter(Instant.now()))) {
            throw new ApiException(HttpStatus.CONFLICT, "AWS hosting is disabled or the cloud lease has expired.");
        }
        if (current.pendingOperation() == operation
                || (operation == Operation.START && current.state() == State.RUNNING)
                || (operation == Operation.STOP && current.state() == State.STOPPED)
                || (operation == Operation.DELETE && current.state() == State.DELETED)) {
            return current;
        }
        if (operation == Operation.START && current.state() == State.STOPPED) worlds.queueResume(current);
        worlds.validateLifecycle(current, operation);
        if (current.hosting() == Hosting.AWS && (operation == Operation.START || operation == Operation.RESTART)) {
            coordinator.validateCloud();
        }
        var next = current.state().begin(operation);
        if (next == null) {
            throw new ApiException(HttpStatus.CONFLICT, "Cannot " + operation.name().toLowerCase(java.util.Locale.ROOT)
                    + " a server in state " + current.state() + ".");
        }
        Instant lease = current.hosting() == Hosting.AWS && operation == Operation.START
                ? Instant.now().plus(aws.lifetimeMinutes(), ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS) : null;
        return repository.update(current, next, operation, current.infrastructureId(), current.port(), null, lease)
                .orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "Server state changed. Retry the operation."));
    }

    private Server find(UUID owner, UUID id, boolean lock) {
        return repository.findOwned(owner, id, lock).orElseThrow(
                () -> new ApiException(HttpStatus.NOT_FOUND, "Server " + id + " was not found."));
    }
}
