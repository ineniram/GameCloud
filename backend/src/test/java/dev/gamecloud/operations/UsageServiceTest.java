package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldRequests;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class UsageServiceTest {
    @Test
    void comparesTheSameHardwareAndLeavesUnobservedPlayerTimeUnclassified() {
        var start = Instant.parse("2026-11-24T01:00:00Z");
        Instant end = start.plusSeconds(7200);
        UUID id = UUID.randomUUID();
        var server = new Server(id, "Test", "MINECRAFT_JAVA", "1.21.11", 1024, 4, true,
                Server.State.STOPPED, null, null, null, null, start, start.plusSeconds(3600), 1,
                UUID.randomUUID(), Server.Hosting.AWS, "us-east-1", "t3.small", "player", null);
        var service = new UsageService(mock(OperationStore.class), mock(ServerRepository.class),
                mock(WorldRequests.class), Clock.fixed(end, ZoneOffset.UTC), new BigDecimal("0.03"),
                new BigDecimal("0.05"), new BigDecimal("0.005"), new BigDecimal("0.023"));
        var session = new OperationStore.Session(UUID.randomUUID(), id, "AWS", "t3.small", 1024, 0,
                start.minusSeconds(14), start, start.plusSeconds(3600), start.plusSeconds(3600),
                900_000, 1_800_000, "IDLE_TERMINATE");
        var report = service.comparison(server, List.of(session), end);
        assertThat(report.totals().computeMs()).isEqualTo(3_600_000);
        assertThat(report.totals().baselineMs()).isEqualTo(7_200_000);
        assertThat(report.totals().unclassifiedMs()).isEqualTo(900_000);
        assertThat(report.totals().runtimeReductionPercent()).isEqualTo(50);
        assertThat(report.totals().estimatedComputeUsd()).isEqualByComparingTo("0.03");
        assertThat(report.totals().estimatedAlwaysOnUsd()).isEqualByComparingTo("0.06");
        assertThat(report.totals().estimatedAvoidedUsd()).isEqualByComparingTo("0.03");
        assertThat(report.totals().estimatedIpv4Usd()).isEqualByComparingTo("0.005");
    }
}
