package dev.gamecloud.infrastructure;

import dev.gamecloud.domain.Server;
import dev.gamecloud.game.Minecraft;
import dev.gamecloud.world.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

@Component
public class DockerWorldBridge implements WorldBridge {
    private static final Duration SHORT = Duration.ofSeconds(30);
    private static final Duration WORLD_IO = Duration.ofSeconds(260);
    private final DockerProvider provider;
    private final DockerCommand docker;
    private final WorldSettings settings;
    private final String script;
    private final String idleScript;

    public DockerWorldBridge(DockerProvider provider, DockerCommand docker, WorldSettings settings) throws IOException {
        this.provider = provider;
        this.docker = docker;
        this.settings = settings;
        script = new ClassPathResource("world/world-io.sh").getContentAsString(StandardCharsets.UTF_8);
        idleScript = new ClassPathResource("world/idle-io.sh").getContentAsString(StandardCharsets.UTF_8);
    }

    @Override
    public boolean exists(Server server) {
        return provider.ownedVolumeExists(server);
    }

    public boolean hasWorld(Server server) {
        if (!exists(server)) return false;
        var container = provider.inspect(server);
        try {
            if (container.active()) return worldDirectory(container.infrastructureId());
            var result = new java.util.concurrent.atomic.AtomicBoolean();
            withVolume(server, helper -> result.set(worldDirectory(helper)));
            return result.get();
        } catch (IOException ex) {
            throw new InfrastructureException("Could not inspect the Docker world volume.", ex);
        }
    }

    public boolean closeAdmission(Server server) throws IOException {
        var container = provider.inspect(server);
        if (!container.active()) throw new IOException("Minecraft is offline while closing admission.");
        return "CLOSED".equals(idleCommand(container.infrastructureId(), "close"));
    }

    public void releaseAdmission(Server server) throws IOException {
        var container = provider.inspect(server);
        if (container.active()) idleCommand(container.infrastructureId(), "live");
        else if (exists(server)) withVolume(server, helper -> idleCommand(helper, "offline"));
    }

    private String idleCommand(String container, String action) throws IOException {
        var result = docker.run(Duration.ofSeconds(100), "exec", container, "bash", "-c",
                idleScript, "gamecloud-idle", action);
        if (result.exitCode() == 75) throw new RetryableInfrastructureException("World admission is temporarily busy.", null);
        if (result.exitCode() != 0) throw new IOException("Minecraft admission command failed. " + result.output());
        return result.output();
    }

    private boolean worldDirectory(String container) throws IOException {
        var result = docker.run(SHORT, "exec", container, "bash", "-c",
                "if [ -e /data/world ]; then echo present; else echo absent; fi");
        if (result.exitCode() != 0) throw new IOException("Could not check for a Minecraft world.");
        return "present".equals(result.output());
    }

    @Override
    public void capture(Server server, UUID backup, Path local) throws IOException {
        var runtime = provider.inspect(server);
        if (!exists(server)) throw new IOException("The source has no world volume.");
        if (runtime.active()) {
            snapshot(runtime.infrastructureId(), backup, "yes", local);
        } else {
            withVolume(server, helper -> snapshot(helper, backup, "no", local));
        }
    }

    @Override
    public void restore(Server server, WorldRestore restore, Path archive, String sha256) throws IOException {
        if (provider.inspect(server).active()) {
            throw new IOException("Stop Minecraft before restoring a world.");
        }
        provider.ensureWorldVolume(server);
        withVolume(server, helper -> {
            checked(WORLD_IO, "cp", archive.toString(), helper + ":" + remote(restore.id()));
            checked(WORLD_IO, "exec", helper, "bash", "-c", script, "gamecloud", "restore",
                    restore.id().toString(), sha256, restore.replaceWorld() ? "yes" : "no");
        });
    }

    private void snapshot(String container, UUID backup, String running, Path local) throws IOException {
        String file = remote(backup);
        try {
            checked(WORLD_IO, "exec", container, "bash", "-c", script, "gamecloud", "capture",
                    backup.toString(), running, Long.toString(settings.maxArchiveBytes()),
                    Long.toString(settings.maxExpandedBytes()));
            docker.download(WORLD_IO, local, "exec", container, "cat", file);
        } finally {
            docker.run(SHORT, "exec", container, "rm", "-f", file, file + ".partial");
        }
    }

    private void withVolume(Server server, VolumeAction work) throws IOException {
        String helper = "gamecloud-world-helper-" + UUID.randomUUID();
        checked(Duration.ofMinutes(4), "run", "--rm", "-d", "--name", helper,
                "--label", "dev.gamecloud.world-helper=true", "--label", DockerProvider.MANAGED_LABEL + "=true",
                "--label", DockerProvider.SERVER_LABEL + "=" + server.id(),
                "--network", "none", "--security-opt", "no-new-privileges",
                "--memory", "256m", "--pids-limit", "32", "--cpus", "1",
                "--mount", "type=volume,source=" + DockerProvider.volumeName(server) + ",target=/data",
                "--entrypoint", "sleep", Minecraft.IMAGE, "600");
        try {
            work.run(helper);
        } finally {
            docker.run(SHORT, "container", "rm", "-f", helper);
        }
    }

    private void checked(Duration timeout, String... args) throws IOException {
        var result = docker.run(timeout, args);
        if (result.exitCode() == 75) throw new RetryableInfrastructureException("The world volume is busy.", null);
        if (result.exitCode() != 0) {
            String output = result.output();
            throw new IOException("Docker world I/O failed. " + output.substring(0, Math.min(240, output.length())));
        }
    }

    private static String remote(UUID id) {
        return "/tmp/gamecloud-" + id + ".tar.gz";
    }

    @FunctionalInterface
    private interface VolumeAction {
        void run(String helper) throws IOException;
    }
}
