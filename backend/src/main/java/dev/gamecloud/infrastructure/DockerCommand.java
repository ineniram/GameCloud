package dev.gamecloud.infrastructure;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

@Component
public class DockerCommand {
    private static final int OUTPUT_LIMIT = 512 * 1024;

    record Result(int exitCode, String output) {}

    void download(Duration timeout, Path path, String... args) throws IOException {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectOutput(path.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Docker archive transfer failed or timed out.");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("Docker archive transfer interrupted.", ex);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    Result run(Duration timeout, String... args) {
        var command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));

        Process process;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
        } catch (IOException ex) {
            throw new InfrastructureException("Docker CLI could not be started.", ex);
        }

        var read = new FutureTask<>(() -> {
            try (var stream = process.getInputStream()) {
                byte[] captured = stream.readNBytes(OUTPUT_LIMIT);
                stream.transferTo(java.io.OutputStream.nullOutputStream());
                return new String(captured, StandardCharsets.UTF_8).strip();
            }
        });
        Thread.startVirtualThread(read);

        try {
            if (!process.waitFor(timeout.toSeconds(), TimeUnit.SECONDS)) {
                throw new InfrastructureException("Docker " + args[0] + " timed out.");
            }
            return new Result(process.exitValue(), read.get(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new InfrastructureException("Docker " + args[0] + " was interrupted.", ex);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException ex) {
            throw new InfrastructureException("Could not read the Docker " + args[0] + " response.", ex);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            read.cancel(true);
        }
    }
}
