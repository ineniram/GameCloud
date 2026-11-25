package dev.gamecloud.infrastructure.aws;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;

@Component
public class MinecraftProbe {
    private final ObjectMapper json;

    public MinecraftProbe(ObjectMapper json) {
        this.json = json;
    }

    public boolean ready(String host, int port, String version) {
        return players(host, port, version).isPresent();
    }

    public java.util.Optional<dev.gamecloud.operations.PlayerSnapshot> players(String host, int port, String version) {
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 1500);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1500);
            var body = new ByteArrayOutputStream();
            var handshake = new DataOutputStream(body);
            var address = host.getBytes(StandardCharsets.US_ASCII);
            writeVarInt(handshake, 0);
            writeVarInt(handshake, 999);
            writeVarInt(handshake, address.length);
            handshake.write(address);
            handshake.writeShort(port);
            writeVarInt(handshake, 1);
            var out = new DataOutputStream(socket.getOutputStream());
            writeVarInt(out, body.size());
            body.writeTo(out);
            out.write(new byte[]{1, 0});
            out.flush();

            var in = new DataInputStream(beforeDeadline(socket, deadline));
            int frameLength = readVarInt(in);
            if (frameLength < 3 || frameLength > 64 * 1024) return java.util.Optional.empty();
            var frame = new DataInputStream(new ByteArrayInputStream(in.readNBytes(frameLength)));
            if (readVarInt(frame) != 0) return java.util.Optional.empty();
            int length = readVarInt(frame);
            if (length < 1 || length != frame.available()) return java.util.Optional.empty();
            var status = json.readTree(frame.readNBytes(length));
            if (status == null || !version.equals(status.path("version").path("name").asText())) {
                return java.util.Optional.empty();
            }
            var players = status.path("players");
            if (!players.path("online").canConvertToInt() || !players.path("max").canConvertToInt()
                    || !players.path("online").isIntegralNumber() || !players.path("max").isIntegralNumber()) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new dev.gamecloud.operations.PlayerSnapshot(
                    players.path("online").intValue(), players.path("max").intValue()));
        } catch (IOException | IllegalArgumentException ex) {
            return java.util.Optional.empty();
        }
    }

    private static InputStream beforeDeadline(Socket socket, long deadline) throws IOException {
        return new FilterInputStream(socket.getInputStream()) {
            private void constrainRead() throws IOException {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new SocketTimeoutException("Minecraft status exchange timed out.");
                socket.setSoTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
            }

            @Override public int read() throws IOException {
                constrainRead();
                return in.read();
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                constrainRead();
                return in.read(bytes, offset, length);
            }
        };
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int result = 0;
        for (int shift = 0; shift < 35; shift += 7) {
            int value = in.readUnsignedByte();
            result |= (value & 127) << shift;
            if ((value & 128) == 0) return result;
        }
        throw new IOException("Invalid Minecraft VarInt");
    }

    private static void writeVarInt(DataOutputStream out, int value) throws IOException {
        while ((value & ~127) != 0) {
            out.writeByte((value & 127) | 128);
            value >>>= 7;
        }
        out.writeByte(value);
    }
}
