package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import dev.gamecloud.world.AwsWorldBridge;
import dev.gamecloud.world.WorldCoordinator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
public class IdleShutdown {
    private final OperationStore store;
    private final ActivityService activity;
    private final InfrastructureProvider provider;
    private final WorldCoordinator worlds;
    private final DockerWorldBridge docker;
    private final dev.gamecloud.world.WorldRequests requests;
    private final ObjectProvider<AwsWorldBridge> cloud;

    public IdleShutdown(OperationStore store, ActivityService activity, InfrastructureProvider provider,
                        WorldCoordinator worlds, DockerWorldBridge docker, ObjectProvider<AwsWorldBridge> cloud, dev.gamecloud.world.WorldRequests requests) {
        this.store = store;
        this.activity = activity;
        this.provider = provider;
        this.worlds = worlds;
        this.docker = docker;
        this.cloud = cloud;
        this.requests = requests;
    }

    public void stop(Server server) {
        var progress = store.activity(server.id());
        boolean aws = server.hosting() == Server.Hosting.AWS;
        boolean replace = aws && progress.action() == IdlePolicy.Action.TERMINATE;
        if (!progress.committed()) {
            try {
                store.gate(server.id(), true, false);
                boolean closed = aws ? cloud.getObject().closeAdmission(server) : docker.closeAdmission(server);
                if (!closed) {
                    release(server, aws);
                    activity.abortIdle(server, null, false);
                    return;
                }
                if (!worlds.beforeShutdown(server)) return;
                if (!requests.hasShutdownBackup(server)) throw new IOException("No verified idle shutdown backup was produced.");
                store.gate(server.id(), true, true);
            } catch (RetryableInfrastructureException ex) {
                throw ex;
            } catch (IOException | RuntimeException ex) {
                try {
                    release(server, aws);
                } catch (IOException | RuntimeException releaseFailure) {
                    activity.idleFailure(server, "Idle shutdown failed. The worker is retrying player admission recovery.");
                    throw new RetryableInfrastructureException(
                            "Idle shutdown failed and will retry reopening player admission.", releaseFailure);
                }
                activity.abortIdle(server, "Automatic shutdown cancelled. " + ex.getMessage(), true);
                return;
            }
        }

        try {
            if (replace) {
                provider.delete(server);
                if (provider.deletionComplete(server)) activity.completeIdle(server, InfrastructureProvider.Observation.missing(), true);
            } else {
                provider.stop(server);
                var runtime = provider.inspect(server);
                if (!runtime.active()) {
                    if (!aws) release(server, false);
                    activity.completeIdle(server, runtime, false);
                }
            }
        } catch (IOException | RuntimeException ex) {
            // Stop/terminate may already have taken effect. Keep the durable checkpoint and reconcile.
            activity.idleFailure(server, "Verified backup retained. Infrastructure shutdown is being reconciled.");
            throw new RetryableInfrastructureException("Verified backup retained. Retrying idle infrastructure shutdown.", ex);
        }
    }

    public void repairBeforeStart(Server server) {
        if (server.hosting() == Server.Hosting.LOCAL && store.activity(server.id()).gatePending()) {
            try {
                release(server, false);
            } catch (IOException ex) {
                throw new RetryableInfrastructureException("Waiting to restore player admission before startup.", ex);
            }
            store.gate(server.id(), false, false);
        }
    }

    public void abandon(Server server) {
        var state=store.activity(server.id());
        if(!state.gatePending() || state.committed()) return;
        try {
            release(server,server.hosting()==Server.Hosting.AWS);
            store.gate(server.id(),false,false);
        } catch(IOException | RuntimeException ex) {
            activity.idleFailure(server,"Idle retry budget exhausted. Manual admission recovery may be needed.");
        }
    }

    private void release(Server server, boolean aws) throws IOException {
        if (aws) cloud.getObject().releaseAdmission(server);
        else docker.releaseAdmission(server);
    }
}
