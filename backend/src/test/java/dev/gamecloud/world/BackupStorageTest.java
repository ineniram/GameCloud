package dev.gamecloud.world;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BackupStorageTest {
    @TempDir Path directory;

    @Test
    void localWritesAndDeletesOnlyItsOwnPaths() throws Exception {
        var storage = new LocalBackupStorage(settings(directory));
        var key = key();
        var source = Files.writeString(directory.resolve("source"), "world-data");
        var copy = directory.resolve("copy");
        assertThat(storage.fetch(key, copy, 100)).isFalse();
        storage.put(key, source);
        assertThat(storage.fetch(key, copy, 100)).isTrue();
        assertThat(Files.readString(copy)).isEqualTo("world-data");
        assertThatThrownBy(() -> storage.fetch(key, copy, 1)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> storage.delete("worlds/../../source")).isInstanceOf(IOException.class);
        storage.delete(key);
        assertThat(storage.fetch(key, copy, 100)).isFalse();
        assertThat(Files.exists(source)).isTrue();
    }

    @Test
    void s3SignsOneKeySizeChecksumAndConditionalPutWithoutNetwork() throws Exception {
        var s3 = mock(S3Client.class);
        try (var signer = S3Presigner.builder().region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test-secret")))
                .build()) {
            var storage = new S3BackupStorage(s3, signer, "gamecloud-test-bucket");
            String key = key();
            String checksum = "0a".repeat(32);
            var put = storage.upload(key, 372219, checksum);
            assertThat(put.key()).isEqualTo(key);
            assertThat(put.contentLength()).isEqualTo(372219);
            assertThat(put.ifNoneMatch()).isEqualTo("*");
            assertThat(put.checksumSHA256()).isNotBlank();
            String url = java.net.URLDecoder.decode(storage.putUrl(key, put.contentLength(), checksum),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertThat(url).contains("gamecloud-test-bucket", key, "X-Amz-Expires=480",
                    "content-length", "x-amz-checksum-sha256", "if-none-match");
            assertThat(storage.getUrl(key)).contains(key, "X-Amz-Expires=480");

            when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(ListObjectsV2Response.builder().build());
            assertThat(storage.fetch(key, directory.resolve("missing"), 100)).isFalse();
            verify(s3).listObjectsV2(argThat((ListObjectsV2Request req) -> key.equals(req.prefix()) && req.maxKeys() == 1));
            verifyNoMoreInteractions(s3);
        }
    }

    static WorldSettings settings(Path root) {
        return new WorldSettings(root.toString(), 4, 4_000_000, 1_000_000,
                4_000_000, 14, "", "");
    }

    static String key() {
        return "worlds/" + UUID.randomUUID() + "/" + UUID.randomUUID() + ".tar.gz";
    }
}
