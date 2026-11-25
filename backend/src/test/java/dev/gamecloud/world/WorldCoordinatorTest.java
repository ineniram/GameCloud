package dev.gamecloud.world;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.DockerWorldBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorldCoordinatorTest {
    @TempDir Path directory;
    private final WorldRepository repo = mock(WorldRepository.class);
    private final WorldRequests requests = mock(WorldRequests.class);
    private final DockerWorldBridge docker = mock(DockerWorldBridge.class);
    private final LocalBackupStorage local = mock(LocalBackupStorage.class);
    private final UUID owner = UUID.randomUUID();
    private final Server server = new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11", 1024, 4,
            true, Server.State.RUNNING, null, "container", null, null, Instant.now(), Instant.now(), 0,
            owner, Server.Hosting.LOCAL, null, null, "", null);
    private final WorldBackup backup = new WorldBackup(UUID.randomUUID(), owner, server.id(), server.version(),
            server.hosting(), BackupStorageTest.key(), WorldBackup.Kind.MANUAL, WorldBackup.State.CREATING, null,
            Instant.now(), Instant.now(), 0, 0, null, null);

    @Test
    void resumesFromAnAlreadyCommittedArchiveAfterAnInterruptedJob() throws Exception {
        Path archive = WorldArchiveTest.fixture(directory.resolve("source.tar.gz"), "world/level.dat", new byte[1024]);
        when(repo.pending(server.id())).thenReturn(Optional.of(backup));
        when(repo.change(backup, WorldBackup.State.CREATING, null, null)).thenReturn(backup);
        when(local.fetch(eq(backup.objectKey()), any(Path.class), anyLong())).thenAnswer(call -> {
            Files.copy(archive, call.getArgument(1, Path.class), StandardCopyOption.REPLACE_EXISTING);
            return true;
        });

        assertThat(coordinator().handle(server)).isTrue();
        verify(repo).change(eq(backup), eq(WorldBackup.State.READY), argThat(integrity ->
                integrity.rawBytes() == 1024 && integrity.sha256().length() == 64), isNull());
        verifyNoInteractions(docker);
        verify(local, never()).put(anyString(), any());
    }

    @Test
    void failedUploadRecordsFailureAndCleansAnyPartialObject() throws Exception {
        Path archive = WorldArchiveTest.fixture(directory.resolve("source.tar.gz"), "world/level.dat", new byte[512]);
        when(repo.pending(server.id())).thenReturn(Optional.of(backup));
        when(repo.change(backup, WorldBackup.State.CREATING, null, null)).thenReturn(backup);
        doAnswer(call -> {
            Files.copy(archive, call.getArgument(2, Path.class), StandardCopyOption.REPLACE_EXISTING);
            return null;
        }).when(docker).capture(eq(server), eq(backup.id()), any(Path.class));
        doThrow(new IOException("Storage is full.")).when(local).put(eq(backup.objectKey()), any(Path.class));

        assertThat(coordinator().handle(server)).isTrue();
        verify(repo).change(backup, WorldBackup.State.FAILED, null, "Storage is full.");
        verify(local).delete(backup.objectKey());
    }

    @Test
    void retentionDeletesRetiredObjectsButSkipsPinnedOnes() throws Exception {
        var pinned = new WorldBackup(UUID.randomUUID(), owner, server.id(), server.version(), server.hosting(),
                BackupStorageTest.key(), WorldBackup.Kind.MANUAL, WorldBackup.State.READY, null,
                Instant.now(), Instant.now(), 20, 40, "0".repeat(64), null);
        when(repo.cleanup(any())).thenReturn(List.of(backup, pinned));
        when(requests.retire(backup)).thenReturn(backup);
        coordinator().retention();

        verify(local).delete(backup.objectKey());
        verify(local, never()).delete(pinned.objectKey());
        verify(repo).change(backup, WorldBackup.State.DELETED, null, null);
    }

    @Test
    void restorationNeverHandsACorruptArchiveToDocker() throws Exception {
        Path archive = WorldArchiveTest.fixture(directory.resolve("source.tar.gz"), "world/level.dat", new byte[512]);
        var ready = new WorldBackup(backup.id(), owner, server.id(), server.version(), server.hosting(),
                backup.objectKey(), WorldBackup.Kind.MANUAL, WorldBackup.State.READY, null, Instant.now(),
                Instant.now(), Files.size(archive), 512, "0".repeat(64), null);
        var destination = new Server(UUID.randomUUID(), "Destination", server.game(), server.version(), 1024, 4,
                true, Server.State.STOPPED, null, "target-container", null, null, Instant.now(), Instant.now(), 0,
                owner, Server.Hosting.LOCAL, null, null, "", null);
        var restore = new WorldRestore(UUID.randomUUID(), destination.id(), ready.id(), true,
                WorldRestore.State.QUEUED, null, Instant.now());
        when(repo.restore(destination.id())).thenReturn(Optional.of(restore));
        when(requests.beginRestore(destination, restore)).thenReturn(true);
        when(repo.find(ready.id(), owner, false)).thenReturn(Optional.of(ready));
        when(local.fetch(eq(ready.objectKey()), any(Path.class), anyLong())).thenAnswer(call -> {
            Files.copy(archive, call.getArgument(1, Path.class), StandardCopyOption.REPLACE_EXISTING);
            return true;
        });
        assertThat(coordinator().handle(destination)).isTrue();
        verify(repo).changeRestore(restore, WorldRestore.State.FAILED, "Backup integrity verification failed.");
        verifyNoInteractions(docker);
    }

    @SuppressWarnings("unchecked")
    private WorldCoordinator coordinator() {
        return new WorldCoordinator(repo, requests, BackupStorageTest.settings(directory), docker, local,
                mock(ObjectProvider.class), mock(ObjectProvider.class));
    }
}
