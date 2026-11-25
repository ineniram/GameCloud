package dev.gamecloud.world;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.function.Predicate;

@Component
public class LocalBackupStorage implements BackupStorage {
    private final Path root;

    public LocalBackupStorage(WorldSettings settings) throws IOException {
        root = Files.createDirectories(Path.of(settings.directory()).toAbsolutePath().normalize());
    }

    @Override
    public void put(String key, Path archive) throws IOException {
        Path destination = resolve(key);
        Files.createDirectories(destination.getParent());
        Path temp = destination.resolveSibling(destination.getFileName() + ".part");
        try {
            Files.copy(archive, temp, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override
    public boolean fetch(String key, Path archive, long limit) throws IOException {
        Path source = resolve(key);
        if (!Files.exists(source)) return false;
        if (Files.size(source) > limit) throw new IOException("Stored backup exceeds its expected size.");
        Files.copy(source, archive, StandardCopyOption.REPLACE_EXISTING);
        return true;
    }

    @Override
    public void delete(String key) throws IOException {
        Path path = resolve(key);
        Files.deleteIfExists(path);
        Files.deleteIfExists(path.resolveSibling(path.getFileName() + ".part"));
    }

    void pruneOrphans(Instant olderThan, Predicate<String> active) throws IOException {
        Path worlds = root.resolve("worlds");
        if (!Files.isDirectory(worlds)) return;
        try (var files = Files.find(worlds, 2, (path, attrs) ->
                attrs.isRegularFile() && attrs.lastModifiedTime().toInstant().isBefore(olderThan))) {
            var candidates = files.limit(200).toList();
            for (Path file : candidates) {
                String key = root.relativize(file).toString();
                if (key.endsWith(".part")) key = key.substring(0, key.length() - 5);
                if (!key.matches("worlds/[0-9a-f-]{36}/[0-9a-f-]{36}\\.tar\\.gz")) continue;
                if (!active.test(key)) Files.deleteIfExists(file);
            }
        }
    }

    Path resolve(String key) throws IOException {
        if (!key.matches("worlds/[0-9a-f-]{36}/[0-9a-f-]{36}\\.tar\\.gz")) {
            throw new IOException("Invalid backup object key.");
        }
        return root.resolve(key);
    }
}
