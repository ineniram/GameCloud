package dev.gamecloud.infrastructure.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.gamecloud.operations.PlayerSnapshot;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class MinecraftProbeTest {
    @Test
    void readsActualWireCountsAndRejectsMalformedStatusAsUnknown() throws Exception {
        assertThat(exchange("""
                {"version":{"name":"1.21.11"},"players":{"online":2,"max":4}}
                """)).contains(new PlayerSnapshot(2, 4));
        assertThat(exchange("""
                {"version":{"name":"1.21.11"},"players":{"max":4}}
                """)).isEmpty();
        assertThat(exchange("""
                {"version":{"name":"1.21.11"},"players":{"online":0,"max":4}}
                """)).contains(new PlayerSnapshot(0, 4));
    }

    private Optional<PlayerSnapshot> exchange(String payload) throws Exception {
        var host = InetAddress.getLoopbackAddress();
        try (var server = new ServerSocket(0, 1, host); var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setSoTimeout(2500);
            var worker = executor.submit(() -> {
                try (var connection = server.accept()) {
                    connection.setSoTimeout(2000);
                    var input = connection.getInputStream();
                    int handshakeLength = input.read();
                    input.readNBytes(handshakeLength);
                    input.readNBytes(2);
                    byte[] json = payload.strip().getBytes(StandardCharsets.UTF_8);
                    var output = connection.getOutputStream();
                    output.write(new byte[]{(byte) (json.length + 2), 0, (byte) json.length});
                    output.write(json);
                }
                return null;
            });
            var result = new MinecraftProbe(new ObjectMapper()).players(host.getHostAddress(), server.getLocalPort(), "1.21.11");
            worker.get(3, TimeUnit.SECONDS);
            return result;
        }
    }
}
