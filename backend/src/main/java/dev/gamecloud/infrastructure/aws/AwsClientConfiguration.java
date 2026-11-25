package dev.gamecloud.infrastructure.aws;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.time.Duration;

@Configuration
@EnableConfigurationProperties(AwsSettings.class)
public class AwsClientConfiguration {
    @Bean
    @ConditionalOnProperty(name = "gamecloud.aws.enabled", havingValue = "true")
    Ec2Client ec2(AwsSettings settings) {
        return Ec2Client.builder().region(Region.of(settings.region()))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(5))
                        .apiCallTimeout(Duration.ofSeconds(12)).build())
                .build();
    }
}
