package dev.gamecloud.infrastructure.aws;

import dev.gamecloud.repository.ServerRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "gamecloud.aws.enabled", havingValue = "true")
class AwsInventory {
    private static final Logger LOG = LoggerFactory.getLogger(AwsInventory.class);
    private final AwsProvider provider;
    private final ServerRepository servers;
    private final dev.gamecloud.reliability.WorkerCoordinator workers;
    private final io.micrometer.core.instrument.MeterRegistry metrics;

    AwsInventory(AwsProvider provider, ServerRepository servers,
                 dev.gamecloud.reliability.WorkerCoordinator workers, io.micrometer.core.instrument.MeterRegistry metrics) {
        this.provider = provider;
        this.servers = servers;
        this.workers=workers;
        this.metrics=metrics;
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 60000)
    void detectOrphans() {
        workers.maintenance(-98713402L,() -> {
            try { scan(); }
            catch(RuntimeException ex) {
                metrics.counter("gamecloud.reconciliation.failures","category","aws_inventory").increment();
                LOG.warn("event=aws_inventory_failed category={}",ex.getClass().getSimpleName());
            }
        });
    }

    private void scan() {
        var known = servers.list();
        for (var instance : provider.inventory()) {
            var identifier = instance.tags().stream().filter(tag -> "GameCloudServer".equals(tag.key()))
                    .map(tag -> tag.value()).findFirst().orElse("");
            if (known.stream().noneMatch(server -> server.id().toString().equals(identifier)
                    && server.hosting() == dev.gamecloud.domain.Server.Hosting.AWS
                    && (server.infrastructureId()==null && server.pendingOperation()!=null
                        || instance.instanceId().equals(server.infrastructureId())))) {
                metrics.counter("gamecloud.reconciliation.failures","category","orphan_instance").increment();
                LOG.warn("event=orphan_instance_detected state={}",instance.state().nameAsString());
            }
        }
    }
}
