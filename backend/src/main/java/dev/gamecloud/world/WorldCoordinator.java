package dev.gamecloud.world;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

@Component
public class WorldCoordinator {
    private static final Logger LOG = LoggerFactory.getLogger(WorldCoordinator.class);
    private final WorldRepository worlds;
    private final WorldRequests requests;
    private final WorldSettings settings;
    private final DockerWorldBridge docker;
    private final LocalBackupStorage local;
    private final ObjectProvider<S3BackupStorage> s3;
    private final ObjectProvider<AwsWorldBridge> aws;

    public WorldCoordinator(WorldRepository worlds, WorldRequests requests, WorldSettings settings,
                            DockerWorldBridge docker, LocalBackupStorage local, ObjectProvider<S3BackupStorage> s3,
                            ObjectProvider<AwsWorldBridge> aws) {
        this.worlds = worlds;
        this.requests = requests;
        this.settings = settings;
        this.docker = docker;
        this.local = local;
        this.s3 = s3;
        this.aws = aws;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private dev.gamecloud.operations.AlertEvents alerts;
    @org.springframework.beans.factory.annotation.Autowired
    private dev.gamecloud.reliability.WorkerCoordinator coordination;
    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry metrics;

    public static class RestoreBlocked extends InfrastructureException {
        RestoreBlocked(String message) {
            super(message);
        }
    }

    public void validateCloud() {
        cloud();
    }

    public boolean handle(Server server) {
        if (server.ownerId() == null || server.state() == Server.State.DELETED) return false;
        var pending = worlds.pending(server.id()).orElse(null);
        if (pending != null) {
            backup(server, pending);
            return true;
        }

        var restore = worlds.restore(server.id()).orElse(null);
        boolean cloudStarting = server.hosting() == Server.Hosting.AWS && server.state() == Server.State.STARTING;
        boolean localIdle = server.hosting() == Server.Hosting.LOCAL
                && (server.state() == Server.State.CREATED || server.state() == Server.State.STOPPED
                    || server.state()==Server.State.PROVISIONING && server.pendingOperation()==Server.Operation.RECOVER);
        if (localIdle && server.pendingOperation()==Server.Operation.RECOVER && restore!=null
                && restore.state()==WorldRestore.State.FAILED) throw new RestoreBlocked("Recovery restore failed. Minecraft remains offline.");
        if (restore != null && restore.pending() && (cloudStarting || localIdle)) {
            if (cloudStarting && !cloud().isRunning(server)) return false;
            restore(server, restore);
            return true;
        }
        if (cloudStarting && !server.updatedAt().equals(worlds.schedule(server.id()).prepared())) {
            if (restore != null && restore.state() == WorldRestore.State.FAILED) {
                throw new RestoreBlocked("Restore failed. Minecraft was held offline. " + restore.failure());
            }
            if (!cloud().isRunning(server)) return false;
            try {
                cloud().startGame(server);
                worlds.prepared(server.id(), server.updatedAt());
            } catch (IOException ex) {
                throw new InfrastructureException("Could not start Minecraft on the EC2 host.", ex);
            }
            return true;
        }
        if (server.state() == Server.State.RUNNING) {
            var schedule = worlds.schedule(server.id());
            Instant next = schedule.next() == null && schedule.minutes() != null
                    ? server.updatedAt().plus(schedule.minutes(), ChronoUnit.MINUTES) : schedule.next();
            if (next != null && !Instant.now().isBefore(next)) {
                var scheduled = requests.scheduled(server);
                if (scheduled != null) {
                    backup(server, scheduled);
                    return true;
                }
            }
        }
        return false;
    }

    public void failPreparation(Server server) {
        var restore = worlds.restore(server.id()).orElse(null);
        if (restore != null && restore.state() != WorldRestore.State.READY) {
            if (restore.pending()) {
                worlds.changeRestore(restore, WorldRestore.State.FAILED, "The cloud restore did not finish before startup timed out.");
            }
            throw new RestoreBlocked("Cloud restore did not complete. Minecraft remains offline.");
        }
        throw new InfrastructureException("Cloud bootstrap or world preparation timed out.");
    }

    public void cancelForExpiry(Server server) {
        worlds.pending(server.id()).ifPresent(backup -> worlds.change(backup, WorldBackup.State.FAILED, null,
                "The emergency cloud lease expired before the backup finished."));
        worlds.restore(server.id()).filter(WorldRestore::pending).ifPresent(restore ->
                worlds.changeRestore(restore, WorldRestore.State.FAILED, "The emergency cloud lease expired."));
    }

    public boolean beforeShutdown(Server server) {
        if (server.ownerId() == null) return true;
        long trigger = server.updatedAt().getEpochSecond() * 1_000_000 + server.updatedAt().getNano() / 1000;
        var existing = worlds.shutdown(server.id(), trigger).orElse(null);
        if (existing != null && existing.state() == WorldBackup.State.READY) return true;
        if (existing != null && existing.state() == WorldBackup.State.FAILED) {
            throw new InfrastructureException("Shutdown cancelled because the world backup failed. " + existing.failure());
        }
        boolean cloud = server.hosting() == Server.Hosting.AWS;
        if (cloud) {
            if (server.infrastructureId() == null) return true;
            if (!cloud().isRunning(server)) {
                var state = cloud().state(server);
                if ("missing".equals(state) || "shutting-down".equals(state)) return true;
                if ("stopped".equals(state) || "stopping".equals(state)) {
                    return verifiedStoppedBackup(server);
                }
                return false;
            }
        } else if (!docker.hasWorld(server)) {
            return true;
        }

        var snapshot = requests.shutdown(server, trigger);
        backup(server, snapshot);
        return false;
    }

    private boolean verifiedStoppedBackup(Server server) {
        var snapshot = worlds.latestShutdown(server.id()).orElseThrow(() -> new InfrastructureException(
                "Shutdown blocked. Start the EC2 instance and take a verified shutdown backup first."));
        Path path = null;
        try {
            path = Files.createTempFile("gamecloud-world-", ".tar.gz");
            verifiedCopy(snapshot, path);
            return true;
        } catch (IOException ex) {
            throw new InfrastructureException("Shutdown blocked because the previous backup could not be verified.", ex);
        } finally {
            remove(path);
        }
    }

    private void backup(Server server, WorldBackup request) {
        var backup = worlds.change(request, WorldBackup.State.CREATING, null, null);
        Path path = null;
        WorldArchive.Integrity integrity;
        try {
            path = Files.createTempFile("gamecloud-world-", ".tar.gz");
            var storage = storage(backup.hosting());
            boolean recovered = storage.fetch(backup.objectKey(), path, settings.maxArchiveBytes());
            if (!recovered) {
                if (server.hosting() == Server.Hosting.LOCAL) docker.capture(server, backup.id(), path);
                else cloud().capture(server, backup, path);
            }
            integrity = WorldArchive.verify(path, settings.maxArchiveBytes(), settings.maxExpandedBytes());
            if (!recovered && server.hosting() == Server.Hosting.LOCAL) {
                storage.put(backup.objectKey(), path);
                if (!storage.fetch(backup.objectKey(), path, integrity.sizeBytes())
                        || !WorldArchive.sha256(path).equals(integrity.sha256())) {
                    throw new IOException("Stored backup does not match the captured archive.");
                }
            }
        } catch (RetryableInfrastructureException ex) {
            dev.gamecloud.reliability.WorkerCoordinator.retry("BACKUP_TRANSIENT");
            LOG.debug("event=world_backup_retry backup_id={}",backup.id());
            return;
        } catch (IOException | RuntimeException ex) {
            String failure = safeError(ex, "Backup failed in storage or world I/O.");
            worlds.change(backup, WorldBackup.State.FAILED, null, failure);
            measured("backup",backup.createdAt(),"failed");
            if (alerts != null) alerts.backupFailed(backup.ownerId(), backup.serverId(), failure);
            try {
                storage(backup.hosting()).delete(backup.objectKey());
            } catch (IOException | RuntimeException cleanup) {
                LOG.warn("Backup {} object cleanup will retry during retention.", backup.id());
            }
            return;
        } finally {
            remove(path);
        }
        worlds.change(backup, WorldBackup.State.READY, integrity, null);
        measured("backup",backup.createdAt(),"ready");
        if (alerts != null) alerts.resolution(backup.serverId(), "BACKUP_FAILED");
    }

    private void restore(Server server, WorldRestore request) {
        if (!requests.beginRestore(server, request)) return;
        Path path = null;
        try {
            var backup = worlds.find(request.backupId(), server.ownerId(), false)
                    .filter(candidate -> candidate.state() == WorldBackup.State.READY)
                    .orElseThrow(() -> new IOException("The selected backup is no longer ready."));
            path = Files.createTempFile("gamecloud-world-", ".tar.gz");
            verifiedCopy(backup, path);
            if (server.hosting() == Server.Hosting.LOCAL) docker.restore(server, request, path, backup.checksum());
            else cloud().restore(server, backup, request);
        } catch (RetryableInfrastructureException ex) {
            dev.gamecloud.reliability.WorkerCoordinator.retry("RESTORE_TRANSIENT");
            LOG.debug("event=world_restore_retry restore_id={}",request.id());
            return;
        } catch (IOException | RuntimeException ex) {
            worlds.changeRestore(request, WorldRestore.State.FAILED, safeError(ex, "Restoration failed in storage or world I/O."));
            measured("restore",request.updatedAt(),"failed");
            return;
        } finally {
            remove(path);
        }
        worlds.changeRestore(request, WorldRestore.State.READY, null);
        measured("restore",request.updatedAt(),"ready");
    }

    private void verifiedCopy(WorldBackup backup, Path path) throws IOException {
        if (!storage(backup.hosting()).fetch(backup.objectKey(), path,
                Math.min(settings.maxArchiveBytes(), backup.sizeBytes()))) {
            throw new IOException("The backup object is missing.");
        }
        var actual = WorldArchive.verify(path, backup.sizeBytes(), settings.maxExpandedBytes());
        if (actual.sizeBytes() != backup.sizeBytes() || !actual.sha256().equals(backup.checksum())) {
            throw new IOException("Backup integrity verification failed.");
        }
    }

    public void exhaust(Server server, UUID id, String kind) {
        if ("BACKUP".equals(kind)) worlds.pending(server.id()).filter(job -> job.id().equals(id)).ifPresent(job -> {
            worlds.change(job,WorldBackup.State.FAILED,null,"Backup retry budget exhausted.");
            if(alerts!=null) alerts.backupFailed(job.ownerId(),job.serverId(),"Backup retry budget exhausted.");
        });
        if ("RESTORE".equals(kind)) worlds.restore(server.id()).filter(job -> job.id().equals(id) && job.pending())
                .ifPresent(job -> worlds.changeRestore(job,WorldRestore.State.FAILED,"Restore retry budget exhausted."));
    }

    @Scheduled(fixedDelayString = "${gamecloud.world.cleanup-delay:15000}")
    void retention() {
        if(coordination!=null) { coordination.maintenance(-98713401L,this::retireArchives); return; }
        retireArchives();
    }

    private void retireArchives() {
        for (var candidate : worlds.cleanup(Instant.now().minus(settings.retentionDays(), ChronoUnit.DAYS))) {
            try {
                var backup = requests.retire(candidate);
                if (backup != null) {
                    storage(backup.hosting()).delete(backup.objectKey());
                    worlds.change(backup, WorldBackup.State.DELETED, null, null);
                }
            } catch (IOException | RuntimeException ex) {
                LOG.warn("Backup {} cleanup will retry.", candidate.id());
            }
        }
    }

    @Scheduled(initialDelay = 60000, fixedDelay = 3600000)
    void pruneLocalOrphans() {
        Instant threshold = Instant.now().minus(1, ChronoUnit.DAYS);
        try {
            local.pruneOrphans(threshold, worlds::ownsObject);
            try (var files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
                for (Path file : files.filter(path -> path.getFileName().toString().matches(
                        "gamecloud-world-[0-9]+\\.tar\\.gz")).limit(100).toList()) {
                    if (Files.getLastModifiedTime(file).toInstant().isBefore(threshold)) Files.deleteIfExists(file);
                }
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("Temporary world cleanup will retry.");
        }
    }

    private void measured(String type,Instant began,String outcome) {
        if(metrics!=null) metrics.timer("gamecloud.world.duration","kind",type,"outcome",outcome)
                .record(java.time.Duration.between(began,Instant.now()));
    }

    private BackupStorage storage(Server.Hosting hosting) {
        if (hosting == Server.Hosting.LOCAL) return local;
        cloud();
        return s3.getObject();
    }

    private AwsWorldBridge cloud() {
        var bridge = aws.getIfAvailable();
        if (bridge == null || !bridge.available()) {
            throw new InfrastructureException("The AWS world bucket and command document must be configured.");
        }
        return bridge;
    }

    private static String safeError(Exception ex, String fallback) {
        return ex instanceof IOException || ex instanceof InfrastructureException ? ex.getMessage() : fallback;
    }

    private static void remove(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ex) {
                LOG.warn("Could not remove a temporary world archive.");
            }
        }
    }
}
