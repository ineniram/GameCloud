package dev.gamecloud.service;

import dev.gamecloud.domain.Server;
import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.Server.State;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider.Observation;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldCoordinator;
import dev.gamecloud.operations.ActivityService;
import dev.gamecloud.operations.IdleShutdown;
import dev.gamecloud.reliability.Work;
import dev.gamecloud.reliability.WorkerCoordinator;
import dev.gamecloud.reliability.RecoveryService;
import org.springframework.beans.factory.annotation.Autowired;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@Component
public class LifecycleWorker {
    private static final Logger LOG = LoggerFactory.getLogger(LifecycleWorker.class);
    private static final Duration READY_TIMEOUT = Duration.ofMinutes(6);

    private final ServerRepository repository;
    private final InfrastructureProvider provider;
    private final Executor executor;
    private WorldCoordinator worlds;
    private ActivityService activity;
    private IdleShutdown idle;
    private WorkerCoordinator coordinator;
    private RecoveryService recovery;
    @Autowired private io.micrometer.core.instrument.MeterRegistry metrics;
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();

    public LifecycleWorker(ServerRepository repository, InfrastructureProvider provider,
                           @Qualifier("lifecycleExecutor") Executor executor) {
        this.repository = repository;
        this.provider = provider;
        this.executor = executor;
    }

    @Autowired
    void setWorldCoordinator(WorldCoordinator worlds) {
        this.worlds = worlds;
    }

    @Autowired
    void setOperations(ActivityService activity, IdleShutdown idle) {
        this.activity = activity;
        this.idle = idle;
    }

    @Autowired
    void setReliability(WorkerCoordinator coordinator, RecoveryService recovery) {
        this.coordinator=coordinator;
        this.recovery=recovery;
    }

    @Scheduled(fixedDelayString = "${gamecloud.reconcile-delay}")
    public void reconcile() {
        for (Server server : repository.list()) {
            if (!inFlight.add(server.id())) {
                continue;
            }
            try {
                executor.execute(() -> {
                    try {
                        coordinator.run(server.id(), this::process, this::exhaust);
                    } catch (RuntimeException ex) {
                        LOG.warn("event=lifecycle_scheduling_failed server_id={} category={}", server.id(), ex.getClass().getSimpleName());
                    } finally {
                        inFlight.remove(server.id());
                    }
                });
            } catch (RejectedExecutionException ex) {
                inFlight.remove(server.id());
            }
        }
    }

    void process(Server server) {
        if (server.expiresAt() != null && !server.expiresAt().isAfter(Instant.now())
                && server.state() != State.DELETING && server.state() != State.DELETED
                && !(server.state()==State.FAILED && "Lease cleanup retry budget exhausted.".equals(server.failure()))) {
            if (worlds != null) worlds.cancelForExpiry(server);
            repository.update(server, State.DELETING, Operation.DELETE, server.infrastructureId(), null,
                    "Cloud lease expired.");
            return;
        }
        try {
            if (activity != null) activity.health(server);
            if (activity != null && server.state() == State.STARTING) activity.runtime(server, provider.inspect(server));
            if (worlds != null && server.state() == State.STARTING && server.hosting() == Server.Hosting.AWS
                    && Instant.now().isAfter(server.updatedAt().plus(READY_TIMEOUT))) {
                worlds.failPreparation(server);
            }
            if (worlds != null && (server.expiresAt() == null || server.expiresAt().isAfter(Instant.now())) && worlds.handle(server)) return;
            switch (server.state()) {
                case PROVISIONING -> {
                    if (activity != null) activity.provisioning(server);
                    if (idle != null) idle.repairBeforeStart(server);
                    if (server.pendingOperation()==Operation.RECOVER && server.hosting()==Server.Hosting.LOCAL) {
                        var prior=provider.inspect(server);
                        if (prior.active() && !prior.ready()) provider.stop(server);
                    }
                    var runtime = provider.start(server);
                    if (activity != null) activity.runtime(server, runtime);
                    advance(server, State.STARTING, server.pendingOperation(), runtime, null);
                }
                case STARTING -> checkReadiness(server);
                case RUNNING -> checkRunning(server);
                case STOPPING -> {
                    if (server.pendingOperation() == Operation.HIBERNATE && idle != null) {
                        idle.stop(server);
                        return;
                    }
                    if (worlds != null && server.hosting() == Server.Hosting.AWS && !worlds.beforeShutdown(server)) return;
                    provider.stop(server);
                    var observation = provider.inspect(server);
                    if (observation.active()) {
                        if (server.hosting() == Server.Hosting.LOCAL) {
                            throw new InfrastructureException("Container is still active after stop.");
                        }
                        return;
                    }
                    boolean restart = server.pendingOperation() == Operation.RESTART;
                    advance(server, restart ? State.PROVISIONING : State.STOPPED,
                            restart ? Operation.RESTART : null, observation, null);
                }
                case DELETING -> {
                    if (worlds != null && server.expiresAt() != null && !server.expiresAt().isAfter(Instant.now())) {
                        worlds.cancelForExpiry(server);
                    }
                    if (worlds != null && (server.expiresAt() == null || server.expiresAt().isAfter(Instant.now())) && !worlds.beforeShutdown(server)) return;
                    provider.delete(server);
                    if (provider.deletionComplete(server)) {
                        advance(server, State.DELETED, null, Observation.missing(), null);
                    }
                }
                case FAILED -> {
                    if(recovery!=null && recovery.candidate(server)) {
                        recovery.queue(server, provider.inspect(server), recovery.localVolume(server));
                    }
                }
                default -> { }
            }
        } catch (RetryableInfrastructureException ex) {
            WorkerCoordinator.retry("INFRASTRUCTURE_TRANSIENT");
            if (server.pendingOperation() != null) repository.recordRetry(server, ex.getMessage());
            LOG.debug("event=infrastructure_retry server_id={} category=transient", server.id());
        } catch (WorldCoordinator.RestoreBlocked ex) {
            fail(server, ex.getMessage(), false);
        } catch (dev.gamecloud.exception.ApiException ex) {
            fail(server, ex.getMessage(), false);
        } catch (InfrastructureException ex) {
            if (server.state() == State.RUNNING) {
                if (activity != null) activity.monitoringFailure(server);
                LOG.warn("Could not inspect running server {}: {}", server.id(), ex.getMessage());
                return;
            }
            fail(server, ex.getMessage(), server.state() == State.STARTING || server.state() == State.PROVISIONING);
        }
    }

    private void checkReadiness(Server server) {
        var current = provider.inspect(server);
        if (current.ready()) {
            if(recovery!=null) recovery.completed(server);
            advance(server, State.RUNNING, null, current, null);
        } else if (!current.active() && (server.hosting() == Server.Hosting.LOCAL || current.infrastructureId() != null)) {
            fail(server, "Minecraft exited before becoming ready. Check the server logs.", true);
        } else if (Instant.now().isAfter(server.updatedAt().plus(READY_TIMEOUT))) {
            fail(server, "Minecraft did not become ready within six minutes. Check the server logs.", true);
        }
    }

    private void checkRunning(Server server) {
        var current = provider.inspect(server);
        boolean failed = recovery == null ? !current.ready() && (activity == null || !current.active())
                : recovery.confirmed(server,current);
        if (failed) {
            if (activity != null && !current.active()) activity.unexpected(server);
            if (recovery != null) recovery.incident(server,current.active());
            fail(server, "Minecraft stopped responding. Check the server logs.", false);
            return;
        }
        if (activity != null) {
            var sample = current.ready() ? provider.players(server, current) : java.util.Optional.<dev.gamecloud.operations.PlayerSnapshot>empty();
            activity.observe(server, current, sample);
        }
        if (current.ready() && (!java.util.Objects.equals(server.port(), current.port())
                || !java.util.Objects.equals(server.infrastructureId(), current.infrastructureId()))) {
            repository.update(server, State.RUNNING, null, current.infrastructureId(), current.port(), null);
        }
    }

    private void fail(Server server, String message, boolean stop) {
        if (recovery!=null) recovery.failure(server);
        if (stop) {
            try {
                if (server.hosting() == Server.Hosting.AWS) {
                    provider.delete(server);
                } else {
                    provider.stop(server);
                }
            } catch (InfrastructureException cleanupError) {
                message += " Infrastructure cleanup failed. Review the logs or retry deletion.";
                LOG.warn("Could not clean up server {}: {}", server.id(), cleanupError.getMessage());
            }
        }
        advance(server, State.FAILED, null,
                new Observation(server.infrastructureId(), null, false, false, "unknown", null), message);
    }

    private void exhaust(Server server, Work work) {
        if(server.state()==State.DELETED) return;
        if ("BACKUP".equals(work.kind()) || "RESTORE".equals(work.kind())) {
            worlds.exhaust(server, work.id(), work.kind());
            return;
        }
        if(server.pendingOperation()!=null && server.state().canAdvanceTo(State.FAILED)) {
            if (server.pendingOperation()==Operation.HIBERNATE && idle!=null) idle.abandon(server);
            boolean expiredDelete = server.pendingOperation()==Operation.DELETE && server.expiresAt()!=null
                    && !server.expiresAt().isAfter(Instant.now());
            fail(server,expiredDelete?"Lease cleanup retry budget exhausted."
                    :"Retry budget exhausted. Inspect the operation history and retry explicitly.",false);
        }
    }

    private void advance(Server server, State next, Operation operation, Observation observation, String failure) {
        if (!server.state().canAdvanceTo(next)) {
            throw new IllegalStateException("Invalid worker transition " + server.state() + " to " + next);
        }
        if (metrics!=null && (next==State.STARTING || (server.state()==State.STARTING && next==State.RUNNING))) {
            metrics.timer(next==State.STARTING ? "gamecloud.provisioning.duration" : "gamecloud.readiness.duration",
                    "hosting",server.hosting().name()).record(Duration.between(server.updatedAt(),Instant.now()));
        }
        if (activity != null) {
            activity.transition(server, next, operation, observation, failure);
        } else {
            repository.update(server, next, operation, observation.infrastructureId(),
                    next == State.RUNNING ? observation.port() : null, failure);
        }
    }
}
