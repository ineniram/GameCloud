package dev.gamecloud.game;

import dev.gamecloud.domain.Server;
import java.util.List;
import java.util.Map;

public final class Minecraft {
    public static final String GAME = "MINECRAFT_JAVA";
    public static final String IMAGE = "itzg/minecraft-server:java21";
    public static final List<String> VERSIONS = List.of("1.21.11", "1.21.10");
    public static final List<Integer> MEMORY = List.of(1024, 2048, 3072, 4096);
    public static final int PORT = 25565;

    private Minecraft() {}

    public static Map<String, String> environment(Server server) {
        if (!GAME.equals(server.game()) || !server.eulaAccepted() || !VERSIONS.contains(server.version())
                || !MEMORY.contains(server.memoryMib()) || server.maxPlayers() < 1 || server.maxPlayers() > 20) {
            throw new IllegalArgumentException("Unsupported Minecraft configuration.");
        }
        return Map.of(
                "EULA", "TRUE",
                "TYPE", "VANILLA",
                "VERSION", server.version(),
                "MEMORY", server.memoryMib() + "M",
                "MAX_PLAYERS", Integer.toString(server.maxPlayers()),
                "MOTD", server.name(),
                "STOP_DURATION", "60",
                "ENABLE_RCON", "true"
        );
    }
}
