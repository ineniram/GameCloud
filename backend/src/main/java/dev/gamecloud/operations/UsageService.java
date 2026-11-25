package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldRequests;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class UsageService {
    public record Totals(long computeMs, long activeMs, long idleMs, long unclassifiedMs, long baselineMs,
                         long automaticShutdowns, double runtimeReductionPercent, BigDecimal estimatedComputeUsd,
                         BigDecimal estimatedAlwaysOnUsd, BigDecimal estimatedAvoidedUsd, BigDecimal estimatedIpv4Usd) {}
    public record Comparison(UUID serverId, String name, String hosting, String instanceType, int memoryMib,
                             Instant from, Instant to, BigDecimal computeUsdPerHour, Totals totals) {}
    public record Report(Totals totals, List<Comparison> servers, List<OperationStore.Session> sessions,
                         long cloudStoredBytes, BigDecimal estimatedMonthlyStorageUsd, BigDecimal ipv4UsdPerHour,
                         BigDecimal storageUsdPerGbMonth) {}

    private static final BigDecimal MILLIS_PER_HOUR = BigDecimal.valueOf(3_600_000);
    private final OperationStore store;
    private final ServerRepository repository;
    private final WorldRequests worlds;
    private final Clock clock;
    private final Map<String, BigDecimal> rates;
    private final BigDecimal ipv4;
    private final BigDecimal storage;

    public UsageService(OperationStore store, ServerRepository repository, WorldRequests worlds, Clock clock,
                        @Value("${gamecloud.pricing.t3-small:0.021}") BigDecimal small,
                        @Value("${gamecloud.pricing.t3-medium:0.042}") BigDecimal medium,
                        @Value("${gamecloud.pricing.ipv4:0.005}") BigDecimal ipv4,
                        @Value("${gamecloud.pricing.storage:0.023}") BigDecimal storage) {
        if (List.of(small, medium, ipv4, storage).stream().anyMatch(rate -> rate.signum() < 0)) {
            throw new IllegalArgumentException("GameCloud pricing assumptions must be nonnegative.");
        }
        this.store = store;
        this.repository = repository;
        this.worlds = worlds;
        this.clock = clock;
        this.rates = Map.of("t3.small", small, "t3.medium", medium);
        this.ipv4 = ipv4;
        this.storage = storage;
    }

    public BigDecimal hourly(String type) {
        return type == null ? null : rates.get(type);
    }

    public Report report(UUID owner, UUID specificServer) {
        var history = store.sessions(owner, specificServer);
        var now = clock.instant();
        var servers = repository.allOwned(owner).stream()
                .filter(server -> specificServer == null || specificServer.equals(server.id()))
                .map(server -> comparison(server, history.stream().filter(session -> session.serverId().equals(server.id())).toList(), now))
                .filter(item -> item.from() != null).sorted(Comparator.comparing(Comparison::name)).toList();
        long stored = worlds.list(owner).backups().stream()
                .filter(backup -> backup.hosting() == Server.Hosting.AWS
                        && (specificServer == null || specificServer.equals(backup.serverId())))
                .mapToLong(backup -> backup.sizeBytes()).sum();
        return new Report(merge(servers.stream().map(Comparison::totals).toList()),
                servers, history, stored, storage.multiply(BigDecimal.valueOf(stored))
                .divide(BigDecimal.valueOf(1_000_000_000), 6, RoundingMode.HALF_UP), ipv4, storage);
    }

    Comparison comparison(Server server, List<OperationStore.Session> history, Instant now) {
        Instant from = history.stream().map(OperationStore.Session::computeAt).filter(Objects::nonNull)
                .min(Instant::compareTo).orElse(null);
        Instant lastObserved = history.stream().map(OperationStore.Session::lastComputeAt).filter(Objects::nonNull)
                .max(Instant::compareTo).orElse(null);
        Instant to = switch (server.state()) {
            case STOPPED -> now;
            case DELETED -> server.updatedAt();
            default -> lastObserved;
        };
        long compute = history.stream().mapToLong(item -> between(item.computeAt(), item.lastComputeAt())).sum();
        long active = history.stream().mapToLong(OperationStore.Session::activeMs).sum();
        long idle = history.stream().mapToLong(OperationStore.Session::idleMs).sum();
        long baseline = Math.max(compute, between(from, to));
        long shutdowns = history.stream().filter(item -> item.reason() != null && item.reason().startsWith("IDLE_")).count();
        BigDecimal rate = hourly(server.instanceType());
        BigDecimal cost = cost(rate, compute);
        BigDecimal alwaysOn = cost(rate, baseline);
        return new Comparison(server.id(), server.name(), server.hosting().name(), server.instanceType(),
                server.memoryMib(), from, to, rate, totals(compute, active, idle, baseline, shutdowns, cost, alwaysOn,
                        server.hosting() == Server.Hosting.AWS ? cost(ipv4, compute) : BigDecimal.ZERO));
    }

    private static Totals merge(List<Totals> items) {
        return totals(items.stream().mapToLong(Totals::computeMs).sum(), items.stream().mapToLong(Totals::activeMs).sum(),
                items.stream().mapToLong(Totals::idleMs).sum(), items.stream().mapToLong(Totals::baselineMs).sum(),
                items.stream().mapToLong(Totals::automaticShutdowns).sum(), sum(items, Totals::estimatedComputeUsd),
                sum(items, Totals::estimatedAlwaysOnUsd), sum(items, Totals::estimatedIpv4Usd));
    }

    private static Totals totals(long compute, long active, long idle, long baseline, long shutdowns,
                                 BigDecimal cost, BigDecimal alwaysOn, BigDecimal ip) {
        return new Totals(compute, active, idle, Math.max(0, compute - active - idle), baseline, shutdowns,
                baseline == 0 ? 0 : 100.0 * (baseline - compute) / baseline, cost, alwaysOn,
                alwaysOn.subtract(cost).max(BigDecimal.ZERO), ip);
    }

    private static BigDecimal sum(List<Totals> items, java.util.function.Function<Totals, BigDecimal> field) {
        return items.stream().map(field).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal cost(BigDecimal rate, long elapsed) {
        return rate == null ? BigDecimal.ZERO : rate.multiply(BigDecimal.valueOf(elapsed))
                .divide(MILLIS_PER_HOUR, 6, RoundingMode.HALF_UP);
    }

    private static long between(Instant from, Instant to) {
        return from == null || to == null ? 0 : Math.max(0, Duration.between(from, to).toMillis());
    }
}
