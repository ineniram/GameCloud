package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.InfrastructureProvider.Observation;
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

class ActivityServiceTest {
    private final Instant now = Instant.parse("2026-11-24T00:02:00Z");
    private final Server server = new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11", 1024, 4,
            true, Server.State.RUNNING, null, "local", 12345, null, now.minusSeconds(120), now.minusSeconds(120),
            2, UUID.randomUUID(), Server.Hosting.LOCAL, null, null, "", null);
    private final OperationStore store = mock(OperationStore.class);
    private final ServerRepository servers = mock(ServerRepository.class);
    private final WorldRequests worlds = mock(WorldRequests.class);
    private final ActivityService service = new ActivityService(store, servers, worlds, Clock.fixed(now, ZoneOffset.UTC));
    private final Observation runtime = new Observation("local", 12345, true, true, "running", "healthy");

    @Test
    void verifiedEmptySampleAccumulatesIdleTimeAndQueuesExactlyOneShutdown() {
        when(servers.find(server.id(), true)).thenReturn(Optional.of(server));
        when(store.activity(server.id())).thenReturn(prior(0, now.minusSeconds(2), 0));
        when(servers.update(server, Server.State.STOPPING, Server.Operation.HIBERNATE, "local", 12345, null))
                .thenReturn(Optional.of(server));
        service.observe(server, runtime, Optional.of(new PlayerSnapshot(0, 4)));

        verify(store).time(server.id(), 0, 2000);
        verify(servers).update(server, Server.State.STOPPING, Server.Operation.HIBERNATE, "local", 12345, null);
        verify(store).event(eq(server), eq("IDLE_QUEUED"), anyString(), eq(now));
    }

    @Test
    void staleOrFailedReadingShowsNoCountAndNeverQueuesShutdown() {
        when(servers.find(server.id(), true)).thenReturn(Optional.of(server));
        when(store.activity(server.id())).thenReturn(prior(0, now.minusSeconds(60), 2));
        assertThat(service.summary(server).health()).isEqualTo(IdlePolicy.Health.STALE);
        assertThat(service.summary(server).online()).isNull();
        assertThat(service.summary(server).estimatedShutdownAt()).isNull();

        service.observe(server, runtime, Optional.empty());

        verify(store).failed(server.id());
        verify(store).alert(eq(server.ownerId()), eq(server.id()), eq("MONITORING_FAILURE"), eq("WARNING"), anyString(), eq(now));
        verify(store, never()).time(any(), anyLong(), anyLong());
        verify(servers, never()).update(any(), any(), any(), any(), any(), any());
    }

    @Test
    void reconnectingSeparatesUnknownTransitionTimeFromActiveOrIdle() {
        when(servers.find(server.id(), true)).thenReturn(Optional.of(server));
        when(store.activity(server.id())).thenReturn(prior(0, now.minusSeconds(2), 0));

        service.observe(server, runtime, Optional.of(new PlayerSnapshot(2, 4)));

        verify(store).record(server.id(), new PlayerSnapshot(2, 4), now, null);
        verify(store).event(eq(server), eq("PLAYER_COUNT"), anyString(), eq(now));
        verify(store, never()).time(any(), anyLong(), anyLong());
        verify(servers, never()).update(any(), any(), any(), any(), any(), any());
    }

    private OperationStore.Activity prior(int online, Instant at, int failures) {
        return new OperationStore.Activity(true, 1, IdlePolicy.Action.STOP, null, at, null, now.minusSeconds(80),
                now.minusSeconds(120), online, 4, failures, false, false);
    }
}
