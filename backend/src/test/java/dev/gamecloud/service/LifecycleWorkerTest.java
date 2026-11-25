package dev.gamecloud.service;

import dev.gamecloud.domain.Server;
import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.Server.State;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.infrastructure.InfrastructureProvider.Observation;
import dev.gamecloud.repository.ServerRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.*;

class LifecycleWorkerTest {
    private final ServerRepository repository = mock(ServerRepository.class);
    private final InfrastructureProvider provider = mock(InfrastructureProvider.class);
    private final LifecycleWorker worker = new LifecycleWorker(repository, provider, Runnable::run);

    @Test
    void startingContainerDoesNotCountAsReadyUntilHealthCheckSucceeds() {
        var server = server(State.STARTING, Operation.START);
        when(provider.inspect(server)).thenReturn(
                new Observation("container", 32768, true, false, "running", "starting"),
                new Observation("container", 32768, true, true, "running", "healthy"));
        worker.process(server);
        verifyNoInteractions(repository);

        worker.process(server);
        verify(repository).update(server, State.RUNNING, null, "container", 32768, null);
    }

    @Test
    void startupFailureStopsPartialContainerAndRecordsReason() {
        var server = server(State.PROVISIONING, Operation.START);
        when(provider.start(server)).thenThrow(new InfrastructureException("Publish failed"));

        worker.process(server);

        verify(provider).stop(server);
        verify(repository).update(server, State.FAILED, null, "container", null, "Publish failed");
    }

    @Test
    void runningServerThatExitedIsReconciledToFailed() {
        var server = server(State.RUNNING, null);
        when(provider.inspect(server)).thenReturn(new Observation("container", null, false, false, "exited", "unhealthy"));

        worker.process(server);

        verify(repository).update(server, State.FAILED, null, "container", null,
                "Minecraft stopped responding. Check the server logs.");
    }

    @Test
    void dockerUnavailableDoesNotInventAnExit() {
        var server = server(State.RUNNING, null);
        when(provider.inspect(server)).thenThrow(new InfrastructureException("Daemon unavailable"));

        worker.process(server);

        verifyNoInteractions(repository);
    }

    @Test
    void interruptedRestartCanResumeFromPersistedStopStage() {
        var server = server(State.STOPPING, Operation.RESTART);
        when(provider.inspect(server)).thenReturn(new Observation("container", null, false, false, "exited", null));

        worker.process(server);

        verify(provider).stop(server);
        verify(repository).update(server, State.PROVISIONING, Operation.RESTART, "container", null, null);
    }

    @Test
    void expiredCloudLeaseQueuesTerminationForStoppedInstances() {
        var server = cloud(State.STOPPED, null, Instant.now().minusSeconds(1));
        worker.process(server);
        verify(repository).update(server, State.DELETING, Operation.DELETE, "i-owned", null, "Cloud lease expired.");
        verifyNoInteractions(provider);
    }

    @Test
    void cloudStartupErrorAttemptsTermination() {
        var server = cloud(State.PROVISIONING, Operation.START, Instant.now().plusSeconds(120));
        when(provider.start(server)).thenThrow(new InfrastructureException("EC2 launch error"));
        worker.process(server);
        verify(provider).delete(server);
        verify(repository).update(server, State.FAILED, null, "i-owned", null, "EC2 launch error");
    }

    @Test
    void cloudDeleteWaitsForTheServiceToConfirmTermination() {
        var server = cloud(State.DELETING, Operation.DELETE, Instant.now().minusSeconds(1));
        when(provider.deletionComplete(server)).thenReturn(false, true);
        worker.process(server);
        verifyNoInteractions(repository);
        worker.process(server);
        verify(repository).update(server, State.DELETED, null, null, null, null);
    }

    @Test
    void aFailedPreTerminationBackupKeepsTheInfrastructure() {
        var server = cloud(State.DELETING, Operation.DELETE, Instant.now().plusSeconds(120));
        var worlds = mock(dev.gamecloud.world.WorldCoordinator.class);
        worker.setWorldCoordinator(worlds);
        when(worlds.beforeShutdown(server)).thenThrow(new InfrastructureException("Backup failed."));
        worker.process(server);
        verifyNoInteractions(provider);
        verify(repository).update(server, State.FAILED, null, "i-owned", null, "Backup failed.");
    }

    private Server cloud(State state, Operation operation, Instant deadline) {
        return new Server(UUID.randomUUID(), "Cloud test", "MINECRAFT_JAVA", "1.21.11", 1024, 4,
                true, state, operation, "i-owned", null, null, Instant.now(), Instant.now(), 1,
                UUID.randomUUID(), Server.Hosting.AWS, "us-east-1", "t3.small", "TestPlayer", deadline);
    }

    private Server server(State state, Operation operation) {
        return new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11", 1024, 4,
                true, state, operation, "container", null, null, Instant.now(), Instant.now(), 1);
    }
}
