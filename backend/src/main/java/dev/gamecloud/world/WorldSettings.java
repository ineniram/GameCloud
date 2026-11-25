package dev.gamecloud.world;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@ConfigurationProperties("gamecloud.world")
public record WorldSettings(String directory, int maxBackups, long maxBytes, long maxArchiveBytes,
                            long maxExpandedBytes, int retentionDays, String bucket, String commandDocument) {
    public WorldSettings {
        if (maxBackups < 1 || maxBytes < 1024 || maxArchiveBytes < 1024 || maxArchiveBytes > maxBytes
                || maxExpandedBytes < maxArchiveBytes || retentionDays < 1 || retentionDays > 365
                || directory == null || directory.isBlank()) {
            throw new IllegalArgumentException("Invalid GameCloud backup quotas, retention, or directory.");
        }
    }
}
