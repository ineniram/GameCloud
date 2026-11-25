package dev.gamecloud.world;

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

public final class WorldArchive {
    private WorldArchive() {}

    public record Integrity(long sizeBytes, long rawBytes, String sha256) {}

    public static Integrity verify(Path archive, long maxCompressed, long maxExpanded) throws IOException {
        long compressed = Files.size(archive);
        if (compressed == 0 || compressed > maxCompressed) {
            throw new IOException("The compressed world exceeds its size limit or is empty.");
        }
        long expanded = 0;
        Set<String> paths = new HashSet<>();
        boolean levelFound = false;
        long minimumTarBytes = 1024;
        try (var gzip = new GzipCompressorInputStream(Files.newInputStream(archive), true);
             var bounded = new TarEnvelope(gzip, Math.addExact(maxExpanded, 128L * 1024 * 1024));
             var tar = new TarArchiveInputStream(bounded)) {
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                String name = entry.getName();
                if (name.endsWith("/")) name = name.substring(0, name.length() - 1);
                if ((!name.equals("world") && !name.startsWith("world/"))
                        || name.contains("\\") || name.chars().anyMatch(Character::isISOControl)
                        || java.util.Arrays.stream(name.split("/", -1)).anyMatch(
                                part -> part.isEmpty() || part.equals(".") || part.equals(".."))
                        || name.equals("world/.gamecloud-restored") || !paths.add(name) || paths.size() > 100_000
                        || entry.isSymbolicLink() || entry.isLink() || entry.isSparse()
                        || (!entry.isDirectory() && !entry.isFile()) || (name.equals("world") && !entry.isDirectory())
                        || entry.getSize() < 0 || entry.getSize() > maxExpanded - expanded) {
                    throw new IOException("The archive contains unsupported, unsafe, or oversized world entries.");
                }
                if (name.equals("world/level.dat") && entry.isFile() && entry.getSize() > 0) levelFound = true;
                expanded += entry.getSize();
                minimumTarBytes += 512 + 512 * ((entry.getSize() + 511) / 512);
                if (entry.isFile() && drain(tar, entry.getSize()) != entry.getSize()) {
                    throw new IOException("The world archive is incomplete.");
                }
            }
            // Read through the gzip trailer to verify CRC and reject non-padding data after the tar.
            byte[] buffer = new byte[8192];
            long padding = 0;
            for (int count; (count = bounded.read(buffer)) != -1; ) {
                padding += count;
                if (padding > 64 * 1024) throw new IOException("Unexpected data after the world archive.");
                for (int i = 0; i < count; i++) if (buffer[i] != 0) throw new IOException("Unexpected archive data.");
            }
            if (bounded.total < minimumTarBytes || !bounded.zeroTerminator()) {
                throw new IOException("The world archive does not have a complete tar terminator.");
            }
        }
        if (!levelFound) throw new IOException("The archive does not contain a Minecraft world.");
        return new Integrity(compressed, expanded, sha256(archive));
    }

    public static String sha256(Path archive) throws IOException {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = new java.security.DigestInputStream(Files.newInputStream(archive), digest)) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class TarEnvelope extends FilterInputStream {
        private final byte[] tail = new byte[1024];
        private final long limit;
        private long total;

        TarEnvelope(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int count = in.read(bytes, offset, length);
            if (count > 0) {
                total += count;
                if (total > limit) throw new IOException("The full expanded archive exceeds its size limit.");
                int retained = Math.min(count, tail.length);
                System.arraycopy(tail, retained, tail, 0, tail.length - retained);
                System.arraycopy(bytes, offset + count - retained, tail, tail.length - retained, retained);
            }
            return count;
        }

        @Override
        public long skip(long length) throws IOException {
            return drain(this, length);
        }

        boolean zeroTerminator() {
            for (byte value : tail) if (value != 0) return false;
            return true;
        }
    }

    private static long drain(InputStream input, long max) throws IOException {
        byte[] buffer = new byte[8192];
        long read = 0;
        while (read < max) {
            int count = input.read(buffer, 0, (int) Math.min(buffer.length, max - read));
            if (count < 0) break;
            read += count;
        }
        return read;
    }
}
