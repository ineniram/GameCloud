package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.world.AwsWorldBridge;
import dev.gamecloud.world.WorldCoordinator;
import dev.gamecloud.world.WorldRequests;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.UUID;

import static org.mockito.Mockito.*;

class IdleShutdownTest {
    private final OperationStore store = mock(OperationStore.class);
    private final ActivityService activity = mock(ActivityService.class);
    private final InfrastructureProvider provider = mock(InfrastructureProvider.class);
    private final WorldCoordinator world = mock(WorldCoordinator.class);
    private final WorldRequests requests = mock(WorldRequests.class);
    private final DockerWorldBridge docker = mock(DockerWorldBridge.class);
    @SuppressWarnings("unchecked") private final ObjectProvider<AwsWorldBridge> cloud = mock(ObjectProvider.class);
    private final IdleShutdown idle = new IdleShutdown(store, activity, provider, world, docker, cloud, requests);

    @Test
    void playerArrivingDuringAdmissionCancelsBeforeBackupOrStop() throws Exception {
        var server = server(Server.Hosting.LOCAL);
        when(store.activity(server.id())).thenReturn(progress(false, IdlePolicy.Action.STOP));
        when(docker.closeAdmission(server)).thenReturn(false);
        idle.stop(server);
        verify(docker).releaseAdmission(server);
        verify(activity).abortIdle(server, null, false);
        verifyNoInteractions(world, provider);
    }

    @Test
    void failedBackupReopensAdmissionAndDoesNotDestroyInfrastructure() throws Exception {
        var server = server(Server.Hosting.LOCAL);
        when(store.activity(server.id())).thenReturn(progress(false, IdlePolicy.Action.STOP));
        when(docker.closeAdmission(server)).thenReturn(true);
        when(world.beforeShutdown(server)).thenThrow(new InfrastructureException("Backup could not be verified."));
        idle.stop(server);
        verify(docker).releaseAdmission(server);
        verify(activity).abortIdle(eq(server), contains("Backup could not be verified"), eq(true));
        verifyNoInteractions(provider);
    }

    @Test
    void restartWithVerifiedCheckpointContinuesCloudTerminationWithoutRecapturing() {
        var server = server(Server.Hosting.AWS);
        when(store.activity(server.id())).thenReturn(progress(true, IdlePolicy.Action.TERMINATE));
        when(provider.deletionComplete(server)).thenReturn(false, true);
        idle.stop(server);
        idle.stop(server);
        verify(provider, times(2)).delete(server);
        verify(activity).completeIdle(server, InfrastructureProvider.Observation.missing(), true);
        verifyNoInteractions(world, cloud);
    }

    private static OperationStore.Activity progress(boolean committed, IdlePolicy.Action action) {
        return new OperationStore.Activity(true, 1, action, null, null, null, null, null, 0, 4, 0, committed, committed);
    }

    private static Server server(Server.Hosting hosting) {
        Instant now = Instant.now();
        return new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11", 1024, 4, true,
                Server.State.STOPPING, Server.Operation.HIBERNATE, "runtime", 25565, null, now, now, 1,
                UUID.randomUUID(), hosting, "us-east-1", "t3.small", "", null);
    }
}
