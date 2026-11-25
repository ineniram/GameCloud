package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.exception.ApiException;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldRequests;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class ActivityService {
    public record Summary(boolean enabled, int idleMinutes, IdlePolicy.Action action, Instant suspendedUntil,
                          IdlePolicy.Health health, Integer online, Integer capacity, Instant lastObservedAt,
                          Instant lastActiveAt, long uptimeSeconds, int consecutiveFailures,
                          Long idleSeconds, Instant estimatedShutdownAt, boolean admissionClosed) {}

    private final OperationStore store;
    private final ServerRepository servers;
    private final WorldRequests worlds;
    private final Clock clock;

    public ActivityService(OperationStore store, ServerRepository servers, WorldRequests worlds, Clock clock) {
        this.store = store;
        this.servers = servers;
        this.worlds = worlds;
        this.clock = clock;
    }

    @Transactional
    public Summary configure(UUID owner, UUID id, boolean enabled, int minutes, IdlePolicy.Action action) {
        var server = locked(owner, id);
        if (minutes < IdlePolicy.MIN_MINUTES || minutes > IdlePolicy.MAX_MINUTES || action == null
                || (server.hosting() == Server.Hosting.LOCAL && action != IdlePolicy.Action.STOP)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Use 1–120 minutes and an available idle action.");
        }
        store.policy(id, enabled, minutes, action);
        return summary(server);
    }

    @Transactional
    public Summary cancel(UUID owner, UUID id, Integer minutes) {
        var server = locked(owner, id);
        if (minutes != null && (minutes < 0 || minutes > IdlePolicy.MAX_SUSPEND_MINUTES)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Suspend for 0–1440 minutes.");
        }
        Instant until = minutes == null ? store.activity(id).suspendedUntil()
                : minutes == 0 ? null : clock.instant().plusSeconds(minutes * 60L);
        store.suspend(id, until);
        return summary(server);
    }

    public Summary summary(Server server) {
        var current = store.activity(server.id());
        var now = clock.instant();
        boolean running = server.state() == Server.State.RUNNING;
        boolean fresh = IdlePolicy.fresh(current.observedAt(), now);
        boolean currentCount = running && fresh && current.failures() == 0 && current.online() != null;
        IdlePolicy.Health health;
        if (server.state() == Server.State.STARTING || server.state() == Server.State.PROVISIONING) {
            health = IdlePolicy.Health.STARTING;
        } else if (server.state() == Server.State.STOPPING || server.state() == Server.State.DELETING) {
            health = IdlePolicy.Health.SHUTTING_DOWN;
        } else if (!running) {
            health = server.state() == Server.State.FAILED ? IdlePolicy.Health.UNREACHABLE : IdlePolicy.Health.OFFLINE;
        } else if (current.observedAt() != null && !fresh) {
            health = IdlePolicy.Health.STALE;
        } else if (current.failures() > 0) {
            health = IdlePolicy.Health.UNREACHABLE;
        } else if (!currentCount) {
            health = IdlePolicy.Health.UNKNOWN;
        } else {
            health = current.online() == 0 ? IdlePolicy.Health.EMPTY : IdlePolicy.Health.ACTIVE;
        }
        Long idleSeconds = currentCount && current.zeroSince() != null
                ? Math.max(0, Duration.between(current.zeroSince(), now).toSeconds()) : null;
        Instant deadline = current.enabled() && idleSeconds != null
                ? current.zeroSince().plusSeconds(current.minutes() * 60L) : null;
        if (deadline != null && current.suspendedUntil() != null && current.suspendedUntil().isAfter(deadline)) {
            deadline = current.suspendedUntil();
        }
        long uptime = running && current.readySince() != null
                ? Math.max(0, Duration.between(current.readySince(), now).toSeconds()) : 0;
        return new Summary(current.enabled(), current.minutes(), current.action(), current.suspendedUntil(),
                health, currentCount ? current.online() : null, currentCount ? current.capacity() : null,
                current.observedAt(), current.lastActiveAt(), uptime, current.failures(), idleSeconds,
                deadline, current.committed());
    }

    @Transactional
    public void observe(Server snapshot, InfrastructureProvider.Observation runtime, Optional<PlayerSnapshot> sample) {
        if (snapshot.ownerId() == null) return;
        var server = servers.find(snapshot.id(), true).orElseThrow();
        if (server.state() != Server.State.RUNNING || server.revision() != snapshot.revision()) return;
        Instant now = clock.instant();
        store.open(server, server.updatedAt());
        if ("running".equals(runtime.containerState())) store.compute(server.id(), now);
        store.ready(server.id(), now);
        var prior = store.activity(server.id());
        if (sample.isEmpty()) {
            monitoringFailure(server, prior, now);
            return;
        }
        PlayerSnapshot players = sample.orElseThrow();
        boolean gapSafe = prior.failures() == 0 && IdlePolicy.fresh(prior.observedAt(), now)
                && prior.online() != null;
        if (gapSafe) {
            long elapsed = Duration.between(prior.observedAt(), now).toMillis();
            // Mixed edges have an unknown connect/disconnect time.
            if (prior.online() > 0 && players.online() > 0) store.time(server.id(), elapsed, 0);
            if (prior.online() == 0 && players.online() == 0) store.time(server.id(), 0, elapsed);
        }
        Instant zero = IdlePolicy.zeroSince(prior.online(), prior.observedAt(), prior.zeroSince(),
                prior.failures(), players.online(), now);
        store.record(server.id(), players, now, zero);
        if (!Integer.valueOf(players.online()).equals(prior.online())) {
            store.event(server, "PLAYER_COUNT", "Observed " + players.online() + " of " + players.capacity() + " connected players.", now);
        }
        store.resolve(server.id(), "MONITORING_FAILURE", now);
        store.resolve(server.id(), "UNREACHABLE", now);
        if (IdlePolicy.eligible(prior.enabled(), players.online(), now, zero, 0,
                prior.suspendedUntil(), prior.minutes(), now) && !worlds.backupPending(server) && !worlds.restorePending(server)) {
            if (servers.update(server, Server.State.STOPPING, Server.Operation.HIBERNATE, server.infrastructureId(),
                    server.port(), null).isPresent()) {
                store.event(server, "IDLE_QUEUED", "Fresh zero-player readings reached the idle timeout.", now);
            }
        }
    }

    public void runtime(Server server, InfrastructureProvider.Observation observation) {
        if (server.ownerId() != null && "running".equals(observation.containerState())) store.compute(server.id(), clock.instant());
    }

    public void provisioning(Server server) {
        if (server.ownerId() != null) store.open(server, server.updatedAt());
    }

    public void ready(Server server) {
        if (server.ownerId() == null) return;
        store.ready(server.id(), clock.instant());
        store.event(server, "READY", "Minecraft accepted a readiness probe.", clock.instant());
        store.resolve(server.id(), "UNEXPECTED_TERMINATION", clock.instant());
    }

    @Transactional
    public void monitoringFailure(Server server) {
        if (server.ownerId() != null) {
            var current = servers.find(server.id(), true).orElseThrow();
            if (current.state() == Server.State.RUNNING && current.revision() == server.revision()) {
                monitoringFailure(server, store.activity(server.id()), clock.instant());
            }
        }
    }

    private void monitoringFailure(Server server, OperationStore.Activity prior, Instant now) {
        store.failed(server.id());
        if (prior.failures() >= 1) {
            store.alert(server.ownerId(), server.id(), "MONITORING_FAILURE", "WARNING",
                    "Minecraft player status could not be verified. Idle shutdown is paused.", now);
        }
        if (prior.failures() >= 2) {
            store.alert(server.ownerId(), server.id(), "UNREACHABLE", "WARNING",
                    "Repeated checks could not reach the Minecraft service.", now);
        }
    }

    public void health(Server server) {
        if (server.ownerId() == null) return;
        var now = clock.instant();
        var overview = worlds.overview(server);
        var activity = store.activity(server.id());
        var interval = overview.schedule().minutes();
        var last = overview.lastSuccessful();
        Instant newest = last == null ? activity.readySince() : last.createdAt();
        boolean stale = server.state() == Server.State.RUNNING && interval != null && newest != null
                && newest.plusSeconds(Math.max(20, interval * 2L) * 60).isBefore(now);
        signal(server, "STALE_BACKUP", stale, "WARNING", "No verified backup has been published within the expected interval.", now);
        boolean lease = server.expiresAt() != null && server.expiresAt().isAfter(now)
                && server.expiresAt().isBefore(now.plusSeconds(600));
        signal(server, "LEASE_EXPIRING", lease, "WARNING",
                "The emergency lease expires within ten minutes. Progress after the last backup may be lost.", now);
    }

    private void signal(Server server, String kind, boolean open, String severity, String description, Instant now) {
        if (open) store.alert(server.ownerId(), server.id(), kind, severity, description, now);
        else store.resolve(server.id(), kind, now);
    }

    public void unexpected(Server server) {
        if (server.ownerId() != null) store.alert(server.ownerId(), server.id(), "UNEXPECTED_TERMINATION", "ERROR",
                "The provider reported that previously running infrastructure exited.", clock.instant());
    }

    public void closed(Server server, String reason, boolean observedStop) {
        if (server.ownerId() == null) return;
        Instant now = clock.instant();
        store.close(server.id(), now, reason, observedStop);
        store.event(server, reason, "Compute session ended (" + reason.toLowerCase(java.util.Locale.ROOT).replace('_',' ') + ").", now);
        store.reset(server.id());
        store.resolve(server.id(), "MONITORING_FAILURE", now);
        store.resolve(server.id(), "UNREACHABLE", now);
        if ("DELETE".equals(reason) || "LEASE_EXPIRED".equals(reason)) store.resolveServer(server.id(), now);
    }

    @Transactional
    public void transition(Server server, Server.State next, Server.Operation operation,
                           InfrastructureProvider.Observation observation, String failure) {
        if (servers.update(server, next, operation, observation.infrastructureId(),
                next == Server.State.RUNNING ? observation.port() : null, failure).isEmpty()) {
            return;
        }
        switch (next) {
            case RUNNING -> ready(server);
            case STOPPED -> closed(server, "MANUAL_STOP", true);
            case PROVISIONING -> closed(server, "RESTART", true);
            case DELETED -> closed(server, server.expiresAt() != null && !server.expiresAt().isAfter(clock.instant())
                    ? "LEASE_EXPIRED" : "DELETE", true);
            case FAILED -> {
                if (server.state() == Server.State.RUNNING) closed(server, "UNEXPECTED_EXIT", false);
                if (server.state() == Server.State.STARTING || server.state() == Server.State.PROVISIONING) {
                    closed(server, "START_FAILED", false);
                }
            }
            default -> { }
        }
    }

    public void idleFailure(Server server, String message) {
        if (server.ownerId() != null) {
            store.alert(server.ownerId(), server.id(), "IDLE_SHUTDOWN_FAILED", "ERROR", message, clock.instant());
        }
    }

    @Transactional
    public void abortIdle(Server snapshot, String message, boolean suppressed) {
        var server = servers.find(snapshot.id(), true).orElseThrow();
        if (server.pendingOperation() != Server.Operation.HIBERNATE) return;
        Instant now = clock.instant();
        servers.update(server, Server.State.RUNNING, null, server.infrastructureId(), server.port(), message);
        store.gate(server.id(), false, false);
        store.suspend(server.id(), suppressed ? now.plusSeconds(300) : null);
        store.event(server, "IDLE_CANCELLED", message == null ? "Player admission reopened after activity changed." : message, now);
        if (message != null) store.alert(server.ownerId(), server.id(), "IDLE_SHUTDOWN_FAILED", "ERROR", message, now);
    }

    @Transactional
    public boolean completeIdle(Server server, InfrastructureProvider.Observation observation, boolean replaced) {
        boolean changed = replaced ? servers.completeReplacement(server)
                : servers.update(server, Server.State.STOPPED, null, observation.infrastructureId(), null, null).isPresent();
        if (changed) {
            closed(server, replaced ? "IDLE_TERMINATE" : "IDLE_STOP", true);
            store.resolve(server.id(), "IDLE_SHUTDOWN_FAILED", clock.instant());
            store.resolve(server.id(), "LEASE_EXPIRING", clock.instant());
        }
        return changed;
    }

    private Server locked(UUID owner, UUID id) {
        var server = servers.findOwned(owner, id, true)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Server was not found."));
        if (server.state() == Server.State.DELETED) throw new ApiException(HttpStatus.NOT_FOUND, "Server was not found.");
        if (server.pendingOperation() == Server.Operation.HIBERNATE) {
            throw new ApiException(HttpStatus.CONFLICT, "The final idle shutdown is in progress.");
        }
        return server;
    }
}
