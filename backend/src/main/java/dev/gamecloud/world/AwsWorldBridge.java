package dev.gamecloud.world;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import dev.gamecloud.infrastructure.aws.AwsProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;

@Component
@ConditionalOnProperty(name = "gamecloud.aws.enabled", havingValue = "true")
public class AwsWorldBridge {
    private final AwsProvider ec2;
    private final SsmClient ssm;
    private final S3BackupStorage storage;
    private final WorldSettings settings;

    public AwsWorldBridge(AwsProvider ec2, SsmClient ssm, S3BackupStorage storage, WorldSettings settings) {
        this.ec2 = ec2;
        this.ssm = ssm;
        this.storage = storage;
        this.settings = settings;
    }

    void capture(Server server, WorldBackup backup, Path local) throws IOException {
        var output = run(server, "capture", List.of(backup.id().toString(),
                Long.toString(settings.maxArchiveBytes()), Long.toString(settings.maxExpandedBytes())));
        var result = output.strip().split("\\s+");
        if (result.length != 2 || !result[0].matches("[0-9]{1,12}") || !result[1].matches("[a-f0-9]{64}")) {
            throw new IOException("The EC2 host did not report a valid archive size and checksum.");
        }
        long size = Long.parseLong(result[0]);
        if (size < 1 || size > settings.maxArchiveBytes()) throw new IOException("Cloud archive exceeds the backup limit.");
        String url = storage.putUrl(backup.objectKey(), size, result[1]);
        run(server, "upload", List.of(backup.id().toString(), url, result[1]));
        if (!storage.fetch(backup.objectKey(), local, size) || !WorldArchive.sha256(local).equals(result[1])) {
            throw new IOException("Cloud backup checksum verification failed.");
        }
    }

    void restore(Server server, WorldBackup backup, WorldRestore restore) throws IOException {
        run(server, "restore", List.of(restore.id().toString(), storage.getUrl(backup.objectKey()),
                backup.checksum(), restore.replaceWorld() ? "yes" : "no", Long.toString(backup.sizeBytes())));
    }

    public boolean closeAdmission(Server server) throws IOException {
        if (!ec2.supportsIdleAdmission(server)) throw new IOException("This EC2 generation lacks the idle admission agent.");
        return "CLOSED".equals(run(server, "idleClose", List.of()).strip());
    }

    public void releaseAdmission(Server server) throws IOException {
        if (ec2.supportsIdleAdmission(server)) run(server, "idleRelease", List.of());
    }

    void startGame(Server server) throws IOException {
        run(server, "start", List.of());
    }

    boolean isRunning(Server server) {
        return state(server).equals("running");
    }

    String state(Server server) {
        return ec2.inspect(server).containerState();
    }

    boolean available() {
        return settings.bucket() != null && settings.bucket().matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
                && settings.commandDocument() != null && settings.commandDocument().matches("[A-Za-z0-9_.-]{3,128}");
    }

    private String run(Server server, String action, List<String> arguments) throws IOException {
        if (!available()) throw new IOException("Configure the Terraform backup bucket and SSM document.");
        var target = ec2.inspect(server);
        if (!"running".equals(target.containerState()) || target.infrastructureId() == null) {
            throw new RetryableInfrastructureException("Waiting for the EC2 world agent.", null);
        }
        String payload = Base64.getEncoder().encodeToString(String.join("\n", arguments).getBytes(StandardCharsets.UTF_8));
        final String id;
        try {
            id = ssm.sendCommand(SendCommandRequest.builder().documentName(settings.commandDocument())
                    .instanceIds(target.infrastructureId()).timeoutSeconds(300)
                    .parameters(Map.of("Action", List.of(action), "Payload", List.of(payload.isEmpty() ? "Cg==" : payload)))
                    .build()).command().commandId();
        } catch (InvalidInstanceIdException ex) {
            throw new RetryableInfrastructureException("The EC2 world agent is registering.", ex);
        } catch (SsmException ex) {
            if (ex.isThrottlingException() || ex.statusCode() >= 500) {
                throw new RetryableInfrastructureException("The EC2 world agent will be retried.", ex);
            }
            throw new IOException("The EC2 world command was rejected. Check SSM configuration.");
        }
        var deadline = Instant.now().plus(Duration.ofSeconds(310));
        while (Instant.now().isBefore(deadline)) {
            try {
                var result = ssm.getCommandInvocation(GetCommandInvocationRequest.builder()
                        .commandId(id).instanceId(target.infrastructureId()).build());
                switch (result.status()) {
                    case SUCCESS -> { return result.standardOutputContent(); }
                    case FAILED, CANCELLED, TIMED_OUT, CANCELLING -> {
                        if (result.responseCode() == 75) {
                            throw new RetryableInfrastructureException("The EC2 world agent is bootstrapping.", null);
                        }
                        // Never surface command output that could contain a presigned URL.
                        throw new IOException("EC2 world command failed (exit " + result.responseCode() + ").");
                    }
                    default -> { }
                }
            } catch (InvocationDoesNotExistException ignored) {
                // Run Command is eventually consistent.
            } catch (SsmException ex) {
                if (!ex.isThrottlingException() && ex.statusCode() < 500) throw new IOException("Cannot poll the EC2 world command.");
            }
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IOException("The EC2 world command was interrupted.");
            }
        }
        throw new IOException("The EC2 world command timed out.");
    }
}
