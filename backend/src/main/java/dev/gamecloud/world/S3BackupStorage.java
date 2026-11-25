package dev.gamecloud.world;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

public class S3BackupStorage implements BackupStorage {
    private final S3Client s3;
    private final S3Presigner signer;
    private final String bucket;

    public S3BackupStorage(S3Client s3, S3Presigner signer, String bucket) {
        this.s3 = s3;
        this.signer = signer;
        this.bucket = bucket;
    }

    @Override
    public void put(String key, Path archive) throws IOException {
        s3.putObject(upload(key, Files.size(archive), WorldArchive.sha256(archive)), RequestBody.fromFile(archive));
    }

    PutObjectRequest upload(String key, long size, String sha256) {
        String checksum = Base64.getEncoder().encodeToString(HexFormat.of().parseHex(sha256));
        return PutObjectRequest.builder().bucket(bucket).key(key).contentLength(size).checksumSHA256(checksum)
                .contentType("application/gzip").ifNoneMatch("*").build();
    }

    public String putUrl(String key, long size, String sha256) throws IOException {
        var signed = signer.presignPutObject(builder -> builder.signatureDuration(Duration.ofMinutes(8))
                .putObjectRequest(upload(key, size, sha256)));
        if (!signed.signedHeaders().containsKey("content-length")) {
            throw new IOException("S3 did not sign the upload size limit.");
        }
        return signed.url().toString();
    }

    public String getUrl(String key) {
        return signer.presignGetObject(builder -> builder.signatureDuration(Duration.ofMinutes(8))
                .getObjectRequest(download(key))).url().toString();
    }

    GetObjectRequest download(String key) {
        return GetObjectRequest.builder().bucket(bucket).key(key).build();
    }

    @Override
    public boolean fetch(String key, Path archive, long limit) throws IOException {
        var listing = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(key).maxKeys(1).build());
        if (listing.contents().stream().noneMatch(item -> key.equals(item.key()))) return false;
        try (var body = s3.getObject(download(key))) {
            if (body.response().contentLength() == null || body.response().contentLength() > limit) {
                body.abort();
                throw new IOException("S3 backup exceeds its expected size.");
            }
            try (var out = Files.newOutputStream(archive)) {
                byte[] bytes = new byte[65536];
                long total = 0;
                for (int count; (count = body.read(bytes)) != -1; ) {
                    total += count;
                    if (total > limit) {
                        body.abort();
                        throw new IOException("S3 backup exceeded its expected size.");
                    }
                    out.write(bytes, 0, count);
                }
            }
            return true;
        } catch (S3Exception ex) {
            if (ex.statusCode() == 404) return false;
            throw ex;
        }
    }

    @Override
    public void delete(String key) {
        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
    }
}
