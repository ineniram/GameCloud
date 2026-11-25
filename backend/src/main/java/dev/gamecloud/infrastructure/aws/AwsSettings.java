package dev.gamecloud.infrastructure.aws;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.util.List;

@ConfigurationProperties("gamecloud.aws")
public record AwsSettings(boolean enabled, String region, String deployment, String ami, String subnet,
                          String securityGroup, String instanceProfile, int maxServers, int lifetimeMinutes) {
    public record Hardware(String instanceType, int maxHeapMib, BigDecimal computeUsdPerHour) {}
    public static final List<Hardware> HARDWARE = List.of(
            new Hardware("t3.small", 1024, new BigDecimal("0.021")),
            new Hardware("t3.medium", 2048, new BigDecimal("0.042")));
    public static final int PER_USER = 1;

    public AwsSettings {
        if (enabled && (!"us-east-1".equals(region)
                || !valid(deployment, "[a-z][a-z0-9-]{2,30}")
                || !valid(ami, "ami-[0-9a-f]{17}")
                || !valid(subnet, "subnet-[0-9a-f]{17}")
                || !valid(securityGroup, "sg-[0-9a-f]{17}")
                || !valid(instanceProfile, "[A-Za-z0-9+=,.@_-]{1,80}")
                || maxServers < 1 || maxServers > 4 || lifetimeMinutes < 15 || lifetimeMinutes > 240)) {
            throw new IllegalArgumentException("Invalid GameCloud AWS region, network, identity, quota or lifetime.");
        }
    }

    private static boolean valid(String value, String pattern) {
        return value != null && value.matches(pattern);
    }

    public boolean supports(String selectedRegion, String type, int memory) {
        return enabled && region.equals(selectedRegion) && HARDWARE.stream()
                .anyMatch(hw -> hw.instanceType().equals(type) && memory <= hw.maxHeapMib());
    }
}
