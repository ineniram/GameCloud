package dev.gamecloud.reliability;

import dev.gamecloud.domain.Server;
import dev.gamecloud.exception.ApiException;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.operations.OperationStore;
import dev.gamecloud.repository.ServerRepository;
import dev.gamecloud.world.WorldRequests;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.UUID;

@Service
public class RecoveryService {
    public record View(RecoveryStore.Policy policy, boolean recovering, String recoveryPointWarning) {}

    private final RecoveryStore recovery;
    private final ServerRepository servers;
    private final WorldRequests worlds;
    private final OperationStore events;
    private final DockerWorldBridge docker;
    private final Clock clock;

    private final int maxCloudGeneration;

    RecoveryService(RecoveryStore recovery, ServerRepository servers, WorldRequests worlds,
                    OperationStore events, DockerWorldBridge docker, Clock clock,
                    @Value("${gamecloud.aws.max-recovery-generation}") int maxCloudGeneration) {
        this.recovery=recovery;
        this.servers=servers;
        this.worlds=worlds;
        this.events=events;
        this.docker=docker;
        this.clock=clock;
        this.maxCloudGeneration = maxCloudGeneration;
    }

    public View view(Server server) {
        return new View(recovery.get(server.id()), server.pendingOperation()==Server.Operation.RECOVER,
                "Replacement can lose progress made since the last verified backup.");
    }

    @Transactional
    public View configure(UUID owner, UUID id, boolean enabled, int max) {
        var server=servers.findOwned(owner,id,true).orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,"Server was not found."));
        if (server.state()==Server.State.DELETED) throw new ApiException(HttpStatus.NOT_FOUND,"Server was not found.");
        if(max<1||max>3) throw new ApiException(HttpStatus.BAD_REQUEST,"Recovery attempts must be 1–3.");
        recovery.configure(id,enabled,max);
        return view(server);
    }

    static boolean eligible(Server server, RecoveryStore.Policy policy, java.time.Instant now) {
        return server.ownerId()!=null && server.state()==Server.State.FAILED && server.pendingOperation()==null
                && policy.enabled() && policy.candidate() && policy.attempts()<policy.maxAttempts()
                && (policy.nextAt()==null || !policy.nextAt().isAfter(now))
                && (server.hosting()!=Server.Hosting.AWS || server.expiresAt()!=null
                    && server.expiresAt().isAfter(now.plusSeconds(120)));
    }

    public boolean confirmed(Server server, InfrastructureProvider.Observation runtime) {
        if (server.ownerId()==null) return !runtime.active();
        if (runtime.ready()) {
            recovery.healthy(server.id());
            recovery.stable(server.id());
            return false;
        }
        recovery.unhealthy(server.id());
        var policy=recovery.get(server.id());
        // A known Docker process exit is definitive. Require repeated observations for EC2 or service health.
        return !runtime.active() && server.hosting()==Server.Hosting.LOCAL || policy.failures()>=3;
    }

    public void incident(Server server,boolean unhealthy) {
        if (server.ownerId()==null) return;
        recovery.candidate(server.id());
        if(unhealthy) events.alert(server.ownerId(),server.id(),"UNREACHABLE","ERROR",
                "Repeated checks confirmed Minecraft is unhealthy while infrastructure is still active.",clock.instant());
    }

    public boolean candidate(Server server) {
        return eligible(server, recovery.get(server.id()), clock.instant());
    }

    public boolean localVolume(Server server) {
        return server.hosting()==Server.Hosting.LOCAL && docker.exists(server);
    }

    @Transactional
    public void queue(Server snapshot, InfrastructureProvider.Observation runtime, boolean localVolume) {
        var server=servers.find(snapshot.id(),true).orElseThrow();
        if(server.revision()!=snapshot.revision() || !candidate(server)
                || worlds.backupPending(server) || worlds.restorePending(server)) return;
        boolean cloud=server.hosting()==Server.Hosting.AWS;
        if(cloud && (!"missing".equals(runtime.containerState()) || runtime.active())) {
            if ("shutting-down".equals(runtime.containerState())) return;
            blocked(server,"EC2 recovery requires confirmed absence of the prior instance.");
            return;
        }

        if (cloud && server.hostingGeneration() >= maxCloudGeneration) {
            blocked(server, "The EC2 recovery generation limit was reached.");
            return;
        }

        var latest=worlds.overview(server).lastSuccessful();
        if((cloud || !localVolume) && latest==null) {
            blocked(server,"Recovery was blocked because replacement has no verified world backup.");
            return;
        }
        if(cloud || !localVolume) worlds.queueInitial(server,latest.id(),false);
        if(!servers.recoverGeneration(server,cloud)) throw new StaleClaim();
        recovery.started(server.id(),latest==null?null:latest.id());
        events.event(server,"RECOVERY_QUEUED","Infrastructure recovery started.",clock.instant());
    }

    public void completed(Server server) {
        if(server.ownerId()==null) return;
        events.resolve(server.id(),"PROVISIONING_FAILED",clock.instant());
        if(server.pendingOperation()!=Server.Operation.RECOVER) return;
        recovery.resolved(server.id());
        events.resolve(server.id(),"RECOVERY_FAILED",clock.instant());
        events.alert(server.ownerId(),server.id(),"RECOVERY_SUCCEEDED","INFO",
                "Minecraft is ready after recovery. Progress since the last verified backup may have been lost.",clock.instant());
        events.resolve(server.id(),"RECOVERY_SUCCEEDED",clock.instant());
    }

    public void failure(Server server) {
        if(server.ownerId()==null) return;
        if(server.pendingOperation()==Server.Operation.RECOVER) {
            var policy=recovery.get(server.id());
            recovery.failed(server.id(),Math.min(120, 30*policy.attempts()));
            events.alert(server.ownerId(),server.id(),"RECOVERY_FAILED","ERROR",
                    policy.attempts()>=policy.maxAttempts()?"Recovery attempt limit reached. Review the recorded world recovery point."
                        :"Infrastructure recovery failed. A bounded retry may follow.",clock.instant());
        } else if(server.pendingOperation()==Server.Operation.START || server.pendingOperation()==Server.Operation.RESTART) {
            events.alert(server.ownerId(),server.id(),"PROVISIONING_FAILED","ERROR","Minecraft provisioning failed.",clock.instant());
        }
    }

    private void blocked(Server server,String description) {
        recovery.resolved(server.id());
        events.alert(server.ownerId(),server.id(),"RECOVERY_FAILED","ERROR",description,clock.instant());
    }
}
