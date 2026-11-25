package dev.gamecloud.world;

import dev.gamecloud.infrastructure.aws.AwsSettings;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.time.Duration;

@Configuration
@ConditionalOnProperty(name = "gamecloud.aws.enabled", havingValue = "true")
class AwsWorldConfiguration {
    @Bean
    S3Client worldS3(AwsSettings settings) {
        return S3Client.builder().region(Region.of(settings.region()))
                .overrideConfiguration(builder -> builder.apiCallTimeout(Duration.ofSeconds(120))
                        .apiCallAttemptTimeout(Duration.ofSeconds(50))).build();
    }

    @Bean
    S3Presigner worldPresigner(AwsSettings settings) {
        return S3Presigner.builder().region(Region.of(settings.region())).build();
    }

    @Bean
    S3BackupStorage s3BackupStorage(S3Client s3, S3Presigner signer, WorldSettings settings) {
        return new S3BackupStorage(s3, signer, settings.bucket());
    }

    @Bean
    SsmClient worldSsm(AwsSettings settings) {
        return SsmClient.builder().region(Region.of(settings.region()))
                .overrideConfiguration(builder -> builder.apiCallTimeout(Duration.ofSeconds(12))
                        .apiCallAttemptTimeout(Duration.ofSeconds(5))).build();
    }
}
