package dev.gamecloud.infrastructure;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.gamecloud.domain.Server;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class DockerProviderTest {
    private final DockerCommand cli = mock(DockerCommand.class);
    private final DockerProvider provider = new DockerProvider(cli, new ObjectMapper());
    private final Server server = new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11",
            1024, 4, true, Server.State.CREATED, null, null, null, null, Instant.now(), Instant.now(), 0);

    @Test
    void inspectsPublishedPortAndChecksGameHealth() {
        mockInspect("""
                {"Id":"abc","Config":{"Labels":{"dev.gamecloud.managed":"true","dev.gamecloud.server":"%s"}},
                 "State":{"Status":"running","Running":true,"Health":{"Status":"healthy"}},
                 "NetworkSettings":{"Ports":{"25565/tcp":[{"HostIp":"127.0.0.1","HostPort":"32776"}]}}}
                """.formatted(server.id()));
        var observation = provider.inspect(server);
        assertThat(observation.infrastructureId()).isEqualTo("abc");
        assertThat(observation.port()).isEqualTo(32776);
        assertThat(observation.ready()).isTrue();
    }

    @Test
    void deletionRefusesUnlabeledResources() {
        mockInspect("""
                {"Id":"unrelated","Config":{"Labels":{}},"State":{"Status":"exited"}}
                """);
        assertThatThrownBy(() -> provider.delete(server)).isInstanceOf(InfrastructureException.class)
                .hasMessageContaining("ownership");
        verify(cli).run(Duration.ofSeconds(10), "container", "inspect", "--format", "{{json .}}",
                DockerProvider.containerName(server));
        verifyNoMoreInteractions(cli);
    }

    @Test
    void deletionRefusesAnUnrelatedNamedVolumeEvenWhenContainerIsMissing() {
        String container = DockerProvider.containerName(server);
        when(cli.run(Duration.ofSeconds(10), "container", "inspect", "--format", "{{json .}}", container))
                .thenReturn(new DockerCommand.Result(1, "Error response from daemon: No such container: " + container));
        when(cli.run(Duration.ofSeconds(10), "volume", "inspect", "--format", "{{json .}}",
                DockerProvider.volumeName(server))).thenReturn(new DockerCommand.Result(0, "{\"Labels\":{}}"));

        assertThatThrownBy(() -> provider.delete(server)).isInstanceOf(InfrastructureException.class)
                .hasMessageContaining("ownership");
        verify(cli, times(2)).run(Duration.ofSeconds(10), "container", "inspect", "--format", "{{json .}}", container);
        verify(cli).run(Duration.ofSeconds(10), "volume", "inspect", "--format", "{{json .}}",
                DockerProvider.volumeName(server));
        verifyNoMoreInteractions(cli);
    }

    private void mockInspect(String response) {
        when(cli.run(Duration.ofSeconds(10), "container", "inspect", "--format", "{{json .}}",
                DockerProvider.containerName(server))).thenReturn(new DockerCommand.Result(0, response));
    }
}
