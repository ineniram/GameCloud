package dev.gamecloud.world;

import dev.gamecloud.domain.Server;
import dev.gamecloud.exception.ApiException;
import dev.gamecloud.repository.ServerRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class WorldRequests {
    public record Overview(WorldRepository.Schedule schedule, WorldRestore restore, WorldBackup lastSuccessful) {}
    public record Inventory(List<WorldBackup> backups, long storedBytes, int count, long maxBytes, int maxBackups) {}

    private final WorldRepository worlds;
    private final ServerRepository servers;
    private final WorldSettings settings;
    private final dev.gamecloud.operations.AlertEvents alerts;

    public WorldRequests(WorldRepository worlds, ServerRepository servers, WorldSettings settings, dev.gamecloud.operations.AlertEvents alerts) {
        this.worlds = worlds;
        this.servers = servers;
        this.settings = settings;
        this.alerts = alerts;
    }

    public Inventory list(UUID owner) {
        var backups = worlds.list(owner);
        var usage = worlds.usage(owner, 0);
        return new Inventory(backups, usage.bytes(), usage.count(), settings.maxBytes(), settings.maxBackups());
    }

    public Overview overview(Server server) {
        return new Overview(worlds.schedule(server.id()), worlds.restore(server.id()).orElse(null),
                worlds.latestReady(server.id()).orElse(null));
    }

    @Transactional
    public WorldBackup manual(UUID owner, UUID id) {
        var server = owned(owner, id);
        if (server.pendingOperation() != null || restorePending(server)
                || !(server.state() == Server.State.RUNNING
                    || server.state() == Server.State.STOPPED && server.hosting() == Server.Hosting.LOCAL)) {
            throw conflict("Back up a running server or a stopped Docker server when no operation is in progress.");
        }
        return queueLocked(server, WorldBackup.Kind.MANUAL, null);
    }

    @Transactional
    public WorldBackup scheduled(Server snapshot) {
        var server = servers.find(snapshot.id(), true).orElseThrow();
        var schedule = worlds.schedule(server.id());
        if (server.state() != Server.State.RUNNING || server.pendingOperation() != null || restorePending(server)
                || schedule.minutes() == null) return null;
        Instant next = schedule.next() == null ? server.updatedAt().plus(schedule.minutes(), ChronoUnit.MINUTES) : schedule.next();
        if (Instant.now().isBefore(next)) return null;
        worlds.schedule(server.id(), schedule.minutes(), Instant.now().plus(schedule.minutes(), ChronoUnit.MINUTES));
        try {
            return queueLocked(server, WorldBackup.Kind.SCHEDULED, null);
        } catch (ApiException ex) {
            // Delay a quota-blocked schedule instead of retrying it every scheduler tick.
            return null;
        }
    }

    @Transactional
    public WorldBackup shutdown(Server snapshot, long trigger) {
        var server = servers.find(snapshot.id(), true).orElseThrow();
        return worlds.shutdown(server.id(), trigger)
                .orElseGet(() -> queueLocked(server, WorldBackup.Kind.SHUTDOWN, trigger));
    }

    @Transactional
    public void schedule(UUID owner, UUID id, Integer minutes) {
        var server = owned(owner, id);
        if (minutes != null && (minutes < 5 || minutes > 1440)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The backup interval must be 5 to 1440 minutes.");
        }
        worlds.schedule(server.id(), minutes, minutes == null ? null : Instant.now().plus(minutes, ChronoUnit.MINUTES));
    }

    @Transactional
    public WorldRestore restore(UUID owner, UUID id, UUID backupId, boolean replace) {
        var server = owned(owner, id);
        var current = worlds.restore(id).orElse(null);
        boolean failedCloudRestore = server.hosting() == Server.Hosting.AWS && server.state() == Server.State.FAILED
                && current != null && current.state() == WorldRestore.State.FAILED;
        if (server.pendingOperation() != null || worlds.pending(id).isPresent()
                || !(server.state() == Server.State.CREATED || server.state() == Server.State.STOPPED || failedCloudRestore)) {
            throw conflict("Restore requires a created or stopped server with no backup in progress.");
        }
        if ((server.state() == Server.State.STOPPED || failedCloudRestore) && !replace) {
            throw conflict("Confirm replacement of the current world.");
        }
        if (current != null && current.pending()) {
            if (current.backupId().equals(backupId)) return current;
            if (current.state() == WorldRestore.State.APPLYING) throw conflict("A restoration is already in progress.");
        }
        return queueInitial(server, backupId, replace);
    }

    public void queueResume(Server server) {
        if (server.hostingGeneration() == 0 || server.infrastructureId() != null || restorePending(server)) return;
        var latest = worlds.latestReady(server.id()).orElseThrow(() -> conflict(
                "The hibernated server has no verified recovery point. Choose a compatible backup before resuming."));
        queueInitial(server, latest.id(), false);
    }

    public boolean hasShutdownBackup(Server server) {
        long trigger = server.updatedAt().getEpochSecond() * 1_000_000 + server.updatedAt().getNano() / 1000;
        return worlds.shutdown(server.id(), trigger).filter(backup -> backup.state() == WorldBackup.State.READY).isPresent();
    }

    public WorldRestore queueInitial(Server server, UUID backupId, boolean replace) {
        var backup = worlds.find(backupId, server.ownerId(), true).orElseThrow(WorldRequests::missing);
        if (backup.state() != WorldBackup.State.READY
                || !backup.minecraftVersion().equals(server.version()) || backup.hosting() != server.hosting()) {
            throw conflict("Choose a ready backup from the same Minecraft version and hosting provider.");
        }
        return worlds.queueRestore(server.id(), backupId, replace);
    }

    @Transactional
    public boolean beginRestore(Server server, WorldRestore snapshot) {
        servers.find(server.id(), true).orElseThrow();
        var current = worlds.restore(server.id()).orElse(null);
        if (current == null || !current.id().equals(snapshot.id()) || !current.pending()) return false;
        worlds.changeRestore(current, WorldRestore.State.APPLYING, null);
        return true;
    }

    @Transactional
    public WorldBackup delete(UUID owner, UUID id) {
        var backup = worlds.find(id, owner, false).orElseThrow(WorldRequests::missing);
        var source = servers.find(backup.serverId(), true).orElseThrow();
        backup = worlds.find(id, owner, true).orElseThrow(WorldRequests::missing);
        if (backup.state() == WorldBackup.State.DELETED || backup.state() == WorldBackup.State.DELETING) return backup;
        if (worlds.referenced(id) || source.pendingOperation() != null
                || backup.state() == WorldBackup.State.QUEUED || backup.state() == WorldBackup.State.CREATING) {
            throw conflict("The backup is in use or has not finished.");
        }
        return worlds.change(backup, WorldBackup.State.DELETING, null, null);
    }

    @Transactional
    public WorldBackup retire(WorldBackup candidate) {
        var server = servers.find(candidate.serverId(), true).orElseThrow();
        var backup = worlds.find(candidate.id(), candidate.ownerId(), true).orElseThrow(WorldRequests::missing);
        if (backup.state() == WorldBackup.State.DELETING) return backup;
        if (server.pendingOperation() != null || worlds.referenced(backup.id())
                || !(backup.state() == WorldBackup.State.READY || backup.state() == WorldBackup.State.FAILED)) return null;
        return worlds.change(backup, WorldBackup.State.DELETING, null, null);
    }

    public boolean backupPending(Server server) {
        return worlds.pending(server.id()).isPresent();
    }

    public boolean restorePending(Server server) {
        return worlds.restore(server.id()).map(WorldRestore::pending).orElse(false);
    }

    public void validateLifecycle(Server server, Server.Operation operation) {
        var restore = worlds.restore(server.id()).orElse(null);
        boolean deferredCloud = server.hosting() == Server.Hosting.AWS && operation == Server.Operation.START
                && restore != null && restore.state() == WorldRestore.State.QUEUED;
        if (backupPending(server) || (restore != null && restore.pending() && !deferredCloud)) {
            throw conflict("Wait for the current world operation before changing server state.");
        }
        if (operation == Server.Operation.START && restore != null && restore.state() == WorldRestore.State.FAILED) {
            throw conflict("Queue a compatible backup again before starting this failed restoration.");
        }
    }

    private WorldBackup queueLocked(Server server, WorldBackup.Kind kind, Long trigger) {
        if (worlds.pending(server.id()).isPresent()) return worlds.pending(server.id()).orElseThrow();
        servers.lockInventory();
        var usage = worlds.usage(server.ownerId(), settings.maxArchiveBytes());
        if (usage.count() >= settings.maxBackups() || usage.bytes() > settings.maxBytes() - settings.maxArchiveBytes()) {
            alerts.quota(server.ownerId(), "BACKUP_QUOTA", "The account backup quota was reached.");
            throw conflict("Backup quota reached. Delete an older backup or adjust the storage limit.");
        }
        alerts.resolution(server.ownerId(), "BACKUP_QUOTA");
        return worlds.insert(server, kind, trigger);
    }

    private Server owned(UUID owner, UUID id) {
        var server = servers.findOwned(owner, id, true).orElseThrow(WorldRequests::missing);
        if (server.state() == Server.State.DELETED) throw WorldRequests.missing();
        return server;
    }

    private static ApiException missing() {
        return new ApiException(HttpStatus.NOT_FOUND, "Server or backup was not found.");
    }

    static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, message);
    }
}
