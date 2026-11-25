package dev.gamecloud.world;

import dev.gamecloud.domain.Server;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

public interface WorldBridge {
    boolean exists(Server server);
    void capture(Server server, UUID backup, Path local) throws IOException;
    void restore(Server server, WorldRestore restore, Path archive, String sha256) throws IOException;
}
