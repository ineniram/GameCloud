package dev.gamecloud.infrastructure.aws;

import dev.gamecloud.domain.Server;
import dev.gamecloud.game.Minecraft;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

@Component
@ConditionalOnProperty(name = "gamecloud.aws.enabled", havingValue = "true")
public class AwsProvider implements InfrastructureProvider {
    private static final String MANAGED = "ManagedBy";
    private static final String DEPLOYMENT = "GameCloudDeployment";
    private static final String SERVER = "GameCloudServer";
    private static final String EXPIRES = "GameCloudExpiresAt";
    private final Ec2Client ec2;
    private final AwsSettings settings;
    private final MinecraftProbe probe;
    private final String bootstrap;
    private final String worldIo;
    private final String worldAgent;
    private final String idleIo;

    public AwsProvider(Ec2Client ec2, AwsSettings settings, MinecraftProbe probe) throws IOException {
        this.ec2 = ec2;
        this.settings = settings;
        this.probe = probe;
        this.bootstrap = new ClassPathResource("aws/bootstrap.sh").getContentAsString(StandardCharsets.UTF_8);
        this.worldIo = encodedResource("world/world-io.sh");
        this.worldAgent = encodedResource("world/ec2-world-agent.sh");
        this.idleIo = encodedResource("world/idle-io.sh");
    }

    private static String encodedResource(String name) throws IOException {
        try (var input = new ClassPathResource(name).getInputStream()) {
            return Base64.getEncoder().encodeToString(input.readAllBytes());
        }
    }

    @Override
    public Observation start(Server server) {
        validateLaunch(server);
        var found = find(server);
        if (found.isEmpty()) {
            if (server.infrastructureId() != null) {
                throw new InfrastructureException("The original EC2 instance is missing. Delete this server and create a new one.");
            }
            var result = aws(() -> ec2.runInstances(launchRequest(server)));
            var instance = result.instances().stream().findFirst().orElseThrow(() ->
                    new RetryableInfrastructureException("EC2 has not returned the instance yet.", null));
            return observation(server, instance, false);
        }
        var instance = found.get();
        if (instance.state().name() == InstanceStateName.STOPPED) {
            aws(() -> ec2.startInstances(StartInstancesRequest.builder().instanceIds(instance.instanceId()).build()));
            return new Observation(instance.instanceId(), Minecraft.PORT, true, false, "pending", "waiting for Minecraft", null);
        }
        if (instance.state().name() == InstanceStateName.STOPPING) {
            throw new RetryableInfrastructureException("EC2 is still stopping.", null);
        }
        return observation(server, instance, false);
    }

    @Override
    public void stop(Server server) {
        find(server).filter(instance -> switch (instance.state().name()) {
            case RUNNING, PENDING -> true;
            default -> false;
        }).ifPresent(instance -> aws(() -> ec2.stopInstances(
                StopInstancesRequest.builder().instanceIds(instance.instanceId()).build())));
    }

    @Override
    public void delete(Server server) {
        find(server).filter(instance -> instance.state().name() != InstanceStateName.SHUTTING_DOWN)
                .ifPresent(instance -> aws(() -> ec2.terminateInstances(
                        TerminateInstancesRequest.builder().instanceIds(instance.instanceId()).build())));
    }

    @Override
    public boolean deletionComplete(Server server) {
        return find(server).isEmpty();
    }

    @Override
    public Observation inspect(Server server) {
        return find(server).map(instance -> observation(server, instance, true)).orElseGet(Observation::missing);
    }

    public boolean supportsIdleAdmission(Server server) {
        return find(server).stream().flatMap(instance -> instance.tags().stream())
                .anyMatch(tag -> "GameCloudIdleGate".equals(tag.key()) && "v1".equals(tag.value()));
    }

    @Override
    public java.util.Optional<dev.gamecloud.operations.PlayerSnapshot> players(Server server, Observation observation) {
        if (!observation.ready() || observation.host() == null) return java.util.Optional.empty();
        return probe.players(observation.host(), Minecraft.PORT, server.version());
    }

    @Override
    public String logs(Server server, int lines) {
        return find(server).map(instance -> {
            var output = aws(() -> ec2.getConsoleOutput(GetConsoleOutputRequest.builder()
                    .instanceId(instance.instanceId()).latest(true).build())).output();
            if (output == null || output.isBlank()) return "";
            String decoded;
            try {
                decoded = new String(Base64.getMimeDecoder().decode(output), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                decoded = output;
            }
            var entries = decoded.lines().toList();
            return String.join("\n", entries.subList(Math.max(0, entries.size() - lines), entries.size()));
        }).orElse("");
    }

    RunInstancesRequest launchRequest(Server server) {
        validateLaunch(server);
        List<Tag> tags = List.of(tag(MANAGED, "GameCloud"), tag(DEPLOYMENT, settings.deployment()),
                tag(SERVER, server.id().toString()), tag(EXPIRES, Long.toString(server.expiresAt().getEpochSecond())),
                tag("GameCloudGeneration", Integer.toString(server.hostingGeneration())), tag("GameCloudIdleGate", "v1"));
        String script = bootstrap
                .replace("__DEADLINE__", Long.toString(server.expiresAt().getEpochSecond()))
                .replace("__LIMIT__", Integer.toString(server.memoryMib() + ("t3.small".equals(server.instanceType()) ? 512 : 768)))
                .replace("__VERSION__", server.version())
                .replace("__MEMORY__", Integer.toString(server.memoryMib()))
                .replace("__MAX_PLAYERS__", Integer.toString(server.maxPlayers()))
                .replace("__PLAYERS__", server.players())
                .replace("__WORLD_IO__", worldIo).replace("__WORLD_AGENT__", worldAgent).replace("__IDLE_IO__", idleIo);
        if (script.getBytes(StandardCharsets.UTF_8).length > 16 * 1024) {
            throw new InfrastructureException("EC2 bootstrap exceeds its user data limit.");
        }
        return RunInstancesRequest.builder()
                .clientToken("gamecloud-" + server.id() + (server.hostingGeneration() == 0 ? "" : "-" + server.hostingGeneration()))
                .imageId(settings.ami()).instanceType(server.instanceType()).minCount(1).maxCount(1)
                .instanceInitiatedShutdownBehavior(ShutdownBehavior.TERMINATE)
                .iamInstanceProfile(IamInstanceProfileSpecification.builder().name(settings.instanceProfile()).build())
                .metadataOptions(InstanceMetadataOptionsRequest.builder().httpTokens(HttpTokensState.REQUIRED)
                        .httpEndpoint(InstanceMetadataEndpointState.ENABLED).httpPutResponseHopLimit(1).build())
                .creditSpecification(CreditSpecificationRequest.builder().cpuCredits("standard").build())
                .networkInterfaces(InstanceNetworkInterfaceSpecification.builder().deviceIndex(0)
                        .subnetId(settings.subnet()).groups(settings.securityGroup()).associatePublicIpAddress(true)
                        .deleteOnTermination(true).build())
                .blockDeviceMappings(BlockDeviceMapping.builder().deviceName("/dev/xvda")
                        .ebs(EbsBlockDevice.builder().encrypted(true).volumeType(VolumeType.GP3)
                                .volumeSize(12).deleteOnTermination(true).build()).build())
                .tagSpecifications(Stream.of(ResourceType.INSTANCE, ResourceType.VOLUME, ResourceType.NETWORK_INTERFACE)
                        .map(type -> TagSpecification.builder().resourceType(type).tags(tags).build()).toList())
                .userData(Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8))).build();
    }

    List<Instance> inventory() {
        return aws(() -> ec2.describeInstancesPaginator(DescribeInstancesRequest.builder().filters(
                filter("tag:" + MANAGED, "GameCloud"),
                filter("tag:" + DEPLOYMENT, settings.deployment()),
                filter("instance-state-name", "pending", "running", "stopping", "stopped", "shutting-down")
        ).build()).reservations().stream().flatMap(reservation -> reservation.instances().stream()).toList());
    }

    private Optional<Instance> find(Server server) {
        var filters = new java.util.ArrayList<>(List.of(
                filter("tag:" + MANAGED, "GameCloud"), filter("tag:" + DEPLOYMENT, settings.deployment()),
                filter("tag:" + SERVER, server.id().toString()),
                filter("instance-state-name", "pending", "running", "stopping", "stopped", "shutting-down")));
        if (server.hostingGeneration() > 0) filters.add(filter("tag:GameCloudGeneration", Integer.toString(server.hostingGeneration())));
        var matches = aws(() -> ec2.describeInstancesPaginator(DescribeInstancesRequest.builder().filters(filters)
                .build()).reservations().stream().flatMap(reservation -> reservation.instances().stream()).toList());
        if (matches.size() > 1 || (matches.size() == 1 && server.infrastructureId() != null
                && !server.infrastructureId().equals(matches.getFirst().instanceId()))) {
            throw new InfrastructureException("EC2 resource ownership or uniqueness could not be verified.");
        }
        if (!matches.isEmpty() || server.infrastructureId() == null) {
            return matches.stream().findFirst();
        }

        // Filtered inventory can lag EC2 state. Confirm termination by the recorded ID.
        var observed = aws(() -> ec2.describeInstances(DescribeInstancesRequest.builder()
                .instanceIds(server.infrastructureId()).build())).reservations().stream()
                .flatMap(reservation -> reservation.instances().stream()).toList();
        if (observed.isEmpty()) {
            throw new RetryableInfrastructureException("EC2 has not confirmed the recorded instance state.", null);
        }
        if (observed.size() != 1 || !server.infrastructureId().equals(observed.getFirst().instanceId())) {
            throw new InfrastructureException("EC2 resource ownership or uniqueness could not be verified.");
        }
        var instance = observed.getFirst();
        if (instance.state().name() == InstanceStateName.TERMINATED) return Optional.empty();
        var tags = instance.tags();
        if (!tags.containsAll(List.of(tag(MANAGED, "GameCloud"), tag(DEPLOYMENT, settings.deployment()),
                tag(SERVER, server.id().toString()))) || (server.hostingGeneration() > 0
                && !tags.contains(tag("GameCloudGeneration", Integer.toString(server.hostingGeneration()))))) {
            throw new InfrastructureException("EC2 resource ownership or uniqueness could not be verified.");
        }
        return Optional.of(instance);
    }

    private Observation observation(Server server, Instance instance, boolean inspectGame) {
        var state = instance.state().name();
        String host = instance.publicIpAddress();
        boolean active = switch (state) {
            case PENDING, RUNNING, STOPPING, SHUTTING_DOWN -> true;
            default -> false;
        };
        boolean ready = inspectGame && state == InstanceStateName.RUNNING && host != null
                && probe.ready(host, Minecraft.PORT, server.version());
        return new Observation(instance.instanceId(), Minecraft.PORT, active, ready, instance.state().nameAsString(),
                ready ? "healthy" : active ? "waiting for Minecraft" : null, host);
    }

    private void validateLaunch(Server server) {
        if (server.hosting() != Server.Hosting.AWS || server.expiresAt() == null
                || !server.expiresAt().isAfter(Instant.now())
                || !settings.supports(server.region(), server.instanceType(), server.memoryMib())
                || !server.players().matches("[A-Za-z0-9_]{3,16}(,[A-Za-z0-9_]{3,16}){0,19}")) {
            throw new InfrastructureException("Invalid or expired EC2 launch configuration.");
        }
        Minecraft.environment(server);
    }

    private static Filter filter(String name, String... values) {
        return Filter.builder().name(name).values(values).build();
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static <T> T aws(Supplier<T> action) {
        try {
            return action.get();
        } catch (Ec2Exception ex) {
            String code = ex.awsErrorDetails() == null ? "unknown" : ex.awsErrorDetails().errorCode();
            if (ex.isThrottlingException() || ex.statusCode() >= 500
                    || List.of("IncorrectInstanceState", "InvalidInstanceID.NotFound", "RequestLimitExceeded").contains(code)) {
                throw new RetryableInfrastructureException("EC2 will be retried (" + code + ").", ex);
            }
            throw new InfrastructureException("EC2 rejected the request (" + code + "). Check the deployment configuration.", ex);
        } catch (SdkClientException ex) {
            throw new RetryableInfrastructureException("EC2 client unavailable. Check credentials and connectivity.", ex);
        }
    }
}
