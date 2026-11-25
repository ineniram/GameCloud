package dev.gamecloud.reliability;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerProvider;
import dev.gamecloud.service.ServerService;
import dev.gamecloud.world.WorldRequests;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class MonitorController {
    record Metrics(Double cpuPercent,Long memoryBytes,Long memoryLimitBytes) {}
    record Monitor(List<ClaimStore.Entry> history, RecoveryService.View recovery, Metrics resource,
                   UUID lastBackupId, java.time.Instant lastBackupAt, boolean externalAlertsEnabled) {}
    record Policy(boolean enabled,int maxAttempts) {}

    private final ServerService servers;
    private final ClaimStore claims;
    private final RecoveryService recovery;
    private final WorldRequests worlds;
    private final DockerProvider docker;
    private final DiscordDelivery delivery;

    public MonitorController(ServerService servers,ClaimStore claims,RecoveryService recovery,
                             WorldRequests worlds,DockerProvider docker,DiscordDelivery delivery) {
        this.servers=servers;
        this.claims=claims;
        this.recovery=recovery;
        this.worlds=worlds;
        this.docker=docker;
        this.delivery=delivery;
    }

    @GetMapping("/servers/{id}/monitoring")
    Monitor monitor(@PathVariable UUID id,Principal principal) {
        UUID owner=UUID.fromString(principal.getName());
        Server server=servers.get(owner,id);
        var backup=worlds.overview(server).lastSuccessful();
        var stat=server.hosting()==Server.Hosting.LOCAL && server.state()==Server.State.RUNNING
                ? docker.resourceUsage(server) : null;
        var metrics=stat==null?null:new Metrics(stat.cpuPercent(),stat.memoryBytes(),stat.memoryLimitBytes());
        return new Monitor(claims.history(owner,id),recovery.view(server),metrics,
                backup==null?null:backup.id(),backup==null?null:backup.createdAt(),delivery.enabled());
    }

    @PutMapping("/servers/{id}/monitoring/recovery")
    RecoveryService.View configure(@PathVariable UUID id,@RequestBody Policy policy,Principal principal) {
        return recovery.configure(UUID.fromString(principal.getName()),id,policy.enabled(),policy.maxAttempts());
    }
}
