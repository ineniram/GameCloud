package dev.gamecloud.world;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.*;

class WorldArchiveTest {
    @TempDir Path directory;

    @Test
    void measuresCompressionAndRejectsModifiedGzip() throws Exception {
        var archive = fixture(directory.resolve("world.tar.gz"), "world/level.dat", new byte[16_384]);
        var integrity = WorldArchive.verify(archive, 100_000, 100_000);
        assertThat(integrity.sizeBytes()).isLessThan(integrity.rawBytes());
        assertThat(integrity.rawBytes()).isEqualTo(16_384);
        assertThat(integrity.sha256()).matches("[0-9a-f]{64}");
        var bytes = Files.readAllBytes(archive);
        bytes[bytes.length - 8] ^= 1;
        Files.write(archive, bytes);
        assertThatThrownBy(() -> WorldArchive.verify(archive, 100_000, 100_000))
                .isInstanceOf(IOException.class);
    }

    @Test
    void rejectsTraversalSymlinksAndExpansionBeyondTheQuota() throws Exception {
        for (String name : new String[]{"world/../escape", "/world/level.dat", "world/a\\escape"}) {
            var archive = fixture(directory.resolve("unsafe.tar.gz"), name, new byte[]{1});
            assertThatThrownBy(() -> WorldArchive.verify(archive, 100_000, 100_000))
                    .isInstanceOf(IOException.class).hasMessageContaining("unsafe");
        }
        var archive = fixture(directory.resolve("large.tar.gz"), "world/level.dat", new byte[4096]);
        assertThatThrownBy(() -> WorldArchive.verify(archive, 100_000, 1024))
                .isInstanceOf(IOException.class).hasMessageContaining("oversized");
        var symlink = directory.resolve("symlink.tar.gz");
        try (var tar = new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(symlink)))) {
            var entry = new TarArchiveEntry("world/link", (byte) '2');
            entry.setLinkName("/etc/passwd");
            tar.putArchiveEntry(entry);
            tar.closeArchiveEntry();
        }
        assertThatThrownBy(() -> WorldArchive.verify(symlink, 100_000, 100_000))
                .isInstanceOf(IOException.class).hasMessageContaining("unsafe");
    }

    static Path fixture(Path archive, String name, byte[] data) throws IOException {
        try (var tar = new TarArchiveOutputStream(new GZIPOutputStream(Files.newOutputStream(archive)))) {
            var entry = new TarArchiveEntry(name, true);
            entry.setSize(data.length);
            tar.putArchiveEntry(entry);
            tar.write(data);
            tar.closeArchiveEntry();
        }
        return archive;
    }
}
