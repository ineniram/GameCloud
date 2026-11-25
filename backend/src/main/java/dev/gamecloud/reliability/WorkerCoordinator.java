package dev.gamecloud.reliability;

import dev.gamecloud.domain.Server;
import dev.gamecloud.repository.ServerRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

@Component
public class WorkerCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(WorkerCoordinator.class);
    public static final int MAX_RETRIES = 5;
    private final UUID worker = UUID.randomUUID();
    private final ScheduledExecutorService renewals = Executors.newScheduledThreadPool(
            2, Thread.ofPlatform().daemon().name("gamecloud-lease-", 0).factory());
    private final DataSource dataSource;
    private final ClaimStore store;
    private final ServerRepository servers;
    private final TransactionTemplate transactions;
    private final MeterRegistry metrics;
    private final int leaseSeconds;

    public WorkerCoordinator(DataSource dataSource, ClaimStore store, ServerRepository servers,
                             TransactionTemplate transactions, MeterRegistry metrics,
                             @Value("${gamecloud.worker.lease-seconds:15}") int leaseSeconds) {
        if (leaseSeconds < 6 || leaseSeconds > 120) throw new IllegalArgumentException("Claim lease must be 6–120 seconds.");
        this.dataSource = dataSource;
        this.store = store;
        this.servers = servers;
        this.transactions = transactions;
        this.metrics = metrics;
        this.leaseSeconds = leaseSeconds;
        metrics.gauge("gamecloud.workers.available", store, value -> safeGauge(value::recentWorkers));
        metrics.gauge("gamecloud.operations.active", store, value -> safeGauge(value::active));
        metrics.gauge("gamecloud.operations.pending", store, value -> safeGauge(value::pending));
        metrics.gauge("gamecloud.servers.running", store, value -> safeGauge(value::running));
    }

    @Scheduled(fixedDelay = 5000)
    public void heartbeat() { store.heartbeat(worker); }

    @PreDestroy
    void close() { renewals.shutdownNow(); }

    public void run(UUID id, Consumer<Server> action, BiConsumer<Server, Work> exhaust) {
        long lock = id.getMostSignificantBits() ^ id.getLeastSignificantBits();
        withLock(lock, connection -> {
            var server = servers.find(id, false).orElse(null);
            if (server == null || server.state() == Server.State.DELETED) return;
            Work work = store.work(id);
            boolean urgent = server.expiresAt() != null && !server.expiresAt().isAfter(Instant.now())
                    && server.state() != Server.State.DELETING;
            var claim = store.claim(id, worker, work, leaseSeconds, urgent).orElse(null);
            if (claim == null) return;
            try {
                runClaim(connection, server, work, claim, action, exhaust, urgent);
            } catch (StaleClaim ex) {
                metrics.counter("gamecloud.reconciliation.failures", "category", "stale_claim").increment();
                LOG.warn("event=worker_claim_lost worker_id={} server_id={} operation_id={}",
                        worker, server.id(), work.id());
            }
        });
    }

    private void runClaim(Connection connection, Server server, Work work, ClaimStore.Claim claim,
                          Consumer<Server> action, BiConsumer<Server, Work> exhaust, boolean urgent) {
        var context = new WorkerContext(server.id(), claim.token(), connection);
        var renewal = renewals.scheduleWithFixedDelay(() -> {
            try { store.renew(claim, leaseSeconds); }
            catch (RuntimeException ex) { metrics.counter("gamecloud.reconciliation.failures", "category", "lease").increment(); }
        }, leaseSeconds / 3, leaseSeconds / 3, TimeUnit.SECONDS);
        WorkerContext.CURRENT.set(context);
        try (var node = MDC.putCloseable("worker_id", worker.toString());
             var operation = MDC.putCloseable("operation_id", work.id() == null ? claim.token().toString() : work.id().toString())) {
            var start = Instant.now();
            fenced(context, () -> store.open(server, work, claim));
            if (claim.abandoned()) {
                metrics.counter("gamecloud.operations.abandoned", "kind", work.kind()).increment();
                LOG.info("event=abandoned_claim_recovered server_id={} kind={}", server.id(), work.kind());
            }

            try {
                action.accept(server);
            } catch (StaleClaim ex) {
                throw ex;
            } catch (RuntimeException ex) {
                retry("RECONCILIATION");
                metrics.counter("gamecloud.reconciliation.failures", "category", "worker").increment();
            }
            int retries = claim.attempts();
            if (context.retry != null && work.id() != null) retries++;
            if (context.retry != null && retries >= MAX_RETRIES && !urgent && work.id() != null && work.equals(store.work(server.id()))) {
                exhaust.accept(servers.find(server.id(), false).orElse(server), work);
            }
            var current = servers.find(server.id(), false).orElse(server);
            var next = store.work(server.id());
            boolean ended = work.id() != null && !work.equals(next);
            int delay = !ended && context.retry != null ? backoff(retries) : 0;
            String status = ended ? store.outcome(work, current) : delay == 0 ? "RUNNING" : "RETRYING";
            String category = ended && "FAILED".equals(status) && context.retry == null ? "OPERATION_FAILED" : context.retry;
            if (ended && "SUCCEEDED".equals(status)) category = null;
            final String result = category;
            int attempt = retries;
            fenced(context, () -> {
                store.record(work, status, attempt, result, delay);
                if (!store.finish(claim, attempt, delay)) throw new StaleClaim();
            });

            if (context.retry != null) metrics.counter("gamecloud.operations.retries", "kind", work.kind()).increment();
            if (ended) {
                Duration step = Duration.between(start, Instant.now());
                Instant opened = server.ownerId()==null ? start : store.history(server.ownerId(), server.id()).stream().filter(row -> row.id().equals(work.id()))
                        .map(ClaimStore.Entry::startedAt).findFirst().orElse(start);
                metrics.timer("gamecloud.operation.duration", "kind", work.kind(), "outcome", status)
                        .record(Duration.between(opened, Instant.now()));
                if ("FAILED".equals(status)) metrics.counter("gamecloud.operations.failures", "kind", work.kind()).increment();
                LOG.info("event=operation_finished server_id={} kind={} outcome={} last_step_ms={} retries={} category={}",
                        server.id(), work.kind(), status, step.toMillis(), retries, result);
            }
        } finally {
            WorkerContext.CURRENT.remove();
            renewal.cancel(false);
        }
    }

    public void maintenance(long key, Runnable action) {
        withLock(key, connection -> action.run());
    }

    private void fenced(WorkerContext context, Runnable action) {
        transactions.executeWithoutResult(tx -> {
            context.checkConnection();
            store.guard(context.server, context.token, true);
            action.run();
        });
    }

    private void withLock(long key, Consumer<Connection> action) {
        try (var connection = dataSource.getConnection()) {
            boolean locked;
            try (var query = connection.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                query.setLong(1, key);
                try (var result = query.executeQuery()) { locked = result.next() && result.getBoolean(1); }
            }
            if (!locked) return;
            try {
                action.accept(connection);
            } finally {
                try (var unlock = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
                    unlock.setLong(1, key);
                    unlock.execute();
                } catch (SQLException ex) {
                    try { connection.abort(Runnable::run); } catch (SQLException ignored) { }
                    throw ex;
                }
            }
        } catch (SQLException ex) {
            metrics.counter("gamecloud.reconciliation.failures", "category", "coordination").increment();
        }
    }

    public static boolean current() { return WorkerContext.CURRENT.get() != null; }

    public static void retry(String category) {
        var context = WorkerContext.CURRENT.get();
        if (context != null) context.retry = category;
    }

    public static int backoff(int attempts) { return Math.min(60, 1 << Math.min(6, Math.max(0, attempts))); }

    private static double safeGauge(java.util.function.LongSupplier supplier) {
        try { return supplier.getAsLong(); } catch (RuntimeException ex) { return Double.NaN; }
    }
}
