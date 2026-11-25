package dev.gamecloud.world;

import java.io.IOException;
import java.nio.file.Path;

public interface BackupStorage {
    void put(String key, Path archive) throws IOException;
    boolean fetch(String key, Path archive, long limit) throws IOException;
    void delete(String key) throws IOException;
}
