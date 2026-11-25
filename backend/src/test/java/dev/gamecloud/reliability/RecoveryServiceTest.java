package dev.gamecloud.reliability;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import dev.gamecloud.infrastructure.InfrastructureProvider.Observation;
import dev.gamecloud.operations.OperationStore;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldRequests;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RecoveryServiceTest {
    private final Instant now=Instant.parse("2026-11-25T00:01:00Z");
    private final RecoveryStore policy=mock(RecoveryStore.class);
    private final ServerRepository servers=mock(ServerRepository.class);
    private final WorldRequests worlds=mock(WorldRequests.class);
    private final OperationStore events=mock(OperationStore.class);
    private final RecoveryService recovery=new RecoveryService(policy,servers,worlds,events,
            mock(DockerWorldBridge.class),Clock.fixed(now,ZoneOffset.UTC),1);

    @Test void exhaustedStoppedExpiredAndDisabledServersAreIneligible() {
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,false,null),limit(0,true),now)).isTrue();
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,false,null),limit(0,false),now)).isFalse();
        assertThat(RecoveryService.eligible(server(Server.State.STOPPED,false,null),limit(0,true),now)).isFalse();
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,false,null),limit(2,true),now)).isFalse();
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,true,now.minusSeconds(1)),limit(0,true),now)).isFalse();
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,true,now.plusSeconds(100)),limit(0,true),now)).isFalse();
        assertThat(RecoveryService.eligible(server(Server.State.FAILED,true,now.plusSeconds(600)),limit(0,true),now)).isTrue();
    }

    @Test void cloudReplacementWithoutVerifiedBackupIsBlocked() {
        var server=server(Server.State.FAILED,true,now.plusSeconds(600));
        when(policy.get(server.id())).thenReturn(limit(0,true));
        when(servers.find(server.id(),true)).thenReturn(Optional.of(server));
        when(worlds.overview(server)).thenReturn(new WorldRequests.Overview(null,null,null));
        recovery.queue(server,Observation.missing(),false);
        verify(servers,never()).recoverGeneration(any(),anyBoolean());
        verify(policy).resolved(server.id());
        verify(events).alert(eq(server.ownerId()),eq(server.id()),eq("RECOVERY_FAILED"),eq("ERROR"),contains("verified"),eq(now));
    }

    @Test void absoluteCloudGenerationLimitAppliesEvenWhenIncidentAttemptsReset() {
        var original = server(Server.State.FAILED, true, now.plusSeconds(600));
        var replacement = new Server(original.id(), original.name(), original.game(), original.version(),
                original.memoryMib(), original.maxPlayers(), original.eulaAccepted(), original.state(),
                original.pendingOperation(), original.infrastructureId(), original.port(), original.failure(),
                original.createdAt(), original.updatedAt(), original.revision(), original.ownerId(),
                original.hosting(), original.region(), original.instanceType(), original.players(), original.expiresAt(), 1);
        when(policy.get(replacement.id())).thenReturn(limit(0, true));
        when(servers.find(replacement.id(), true)).thenReturn(Optional.of(replacement));
        recovery.queue(replacement, Observation.missing(), false);
        verify(servers, never()).recoverGeneration(any(), anyBoolean());
        verify(events).alert(eq(replacement.ownerId()), eq(replacement.id()), eq("RECOVERY_FAILED"),
                eq("ERROR"), contains("generation limit"), eq(now));
    }

    @Test void activeUnhealthyInstancesRequireRepeatedEvidence() {
        var server=server(Server.State.RUNNING,true,now.plusSeconds(600));
        var observation=new Observation("instance",25565,true,false,"running","unhealthy");
        when(policy.get(server.id())).thenReturn(new RecoveryStore.Policy(true,2,0,false,2,null,null,null),
                new RecoveryStore.Policy(true,2,0,false,3,null,null,null));
        assertThat(recovery.confirmed(server,observation)).isFalse();
        assertThat(recovery.confirmed(server,observation)).isTrue();
    }

    @Test void backoffIsExponentialAndBounded() {
        assertThat(WorkerCoordinator.backoff(1)).isEqualTo(2);
        assertThat(WorkerCoordinator.backoff(2)).isEqualTo(4);
        assertThat(WorkerCoordinator.backoff(99)).isEqualTo(60);
    }

    private RecoveryStore.Policy limit(int attempts,boolean enabled) {
        return new RecoveryStore.Policy(enabled,2,attempts,true,3,now.minusSeconds(1),null,null);
    }

    private Server server(Server.State state,boolean aws,Instant expires) {
        return new Server(UUID.randomUUID(),"Test","MINECRAFT_JAVA","1.21.11",1024,4,true,state,null,
                "runtime",null,null,now,now,1,UUID.randomUUID(),
                aws?Server.Hosting.AWS:Server.Hosting.LOCAL,null,null,"",expires);
    }
}
