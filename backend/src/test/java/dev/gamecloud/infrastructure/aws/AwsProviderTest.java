package dev.gamecloud.infrastructure.aws;

import dev.gamecloud.domain.Server;
import dev.gamecloud.infrastructure.InfrastructureException;
import dev.gamecloud.infrastructure.RetryableInfrastructureException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.*;
import software.amazon.awssdk.services.ec2.paginators.DescribeInstancesIterable;

import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AwsProviderTest {
    private final Ec2Client ec2 = mock(Ec2Client.class);
    private final MinecraftProbe probe = mock(MinecraftProbe.class);
    private final AwsSettings settings = new AwsSettings(true, "us-east-1", "gamecloud-test",
            "ami-0123456789abcdef0", "subnet-0123456789abcdef0", "sg-0123456789abcdef0", "test-guest", 1, 30);
    private final Server server = new Server(UUID.randomUUID(), "Test", "MINECRAFT_JAVA", "1.21.11",
            1024, 4, true, Server.State.PROVISIONING, Server.Operation.START, null, null, null,
            Instant.now(), Instant.now(), 1, UUID.randomUUID(), Server.Hosting.AWS, "us-east-1", "t3.small",
            "TestPlayer,Other123", Instant.now().plusSeconds(1200));
    private AwsProvider provider;

    @BeforeEach
    void configure() throws Exception {
        provider = new AwsProvider(ec2, settings, probe);
        when(ec2.describeInstancesPaginator(any(DescribeInstancesRequest.class))).thenAnswer(call ->
                new DescribeInstancesIterable(ec2, call.getArgument(0, DescribeInstancesRequest.class)));
        describe();
    }

    @Test
    void buildsBoundedTaggedLaunchAndStableClientToken() {
        var request = provider.launchRequest(server);
        assertThat(request.clientToken()).isEqualTo(provider.launchRequest(server).clientToken());
        assertThat(request.minCount()).isEqualTo(1);
        assertThat(request.maxCount()).isEqualTo(1);
        assertThat(request.imageId()).isEqualTo(settings.ami());
        assertThat(request.instanceTypeAsString()).isEqualTo("t3.small");
        assertThat(request.metadataOptions().httpTokens()).isEqualTo(HttpTokensState.REQUIRED);
        assertThat(request.creditSpecification().cpuCredits()).isEqualTo("standard");
        assertThat(request.instanceInitiatedShutdownBehavior()).isEqualTo(ShutdownBehavior.TERMINATE);
        assertThat(request.networkInterfaces().getFirst().groups()).containsExactly(settings.securityGroup());
        assertThat(request.blockDeviceMappings().getFirst().ebs().encrypted()).isTrue();
        assertThat(request.blockDeviceMappings().getFirst().ebs().deleteOnTermination()).isTrue();
        assertThat(request.tagSpecifications()).hasSize(3).allSatisfy(spec ->
                assertThat(spec.tags()).extracting(Tag::key)
                        .contains("ManagedBy", "GameCloudDeployment", "GameCloudServer", "GameCloudExpiresAt"));
        assertThat(new String(Base64.getDecoder().decode(request.userData()), java.nio.charset.StandardCharsets.UTF_8))
                .contains("WHITELIST=TestPlayer,Other123", "ONLINE_MODE=true", "gamecloud-expire.timer",
                        "--memory 1536m --memory-swap 1536m", "ssm_minimum=3.3.2746.0")
                .doesNotContain("__DEADLINE__");
    }

    @Test
    void rediscoversExistingInstanceAfterAnAmbiguousLaunch() {
        var instance = instance(InstanceStateName.PENDING);
        when(ec2.runInstances(any(RunInstancesRequest.class))).thenReturn(RunInstancesResponse.builder()
                .instances(instance).build());
        assertThat(provider.start(server).infrastructureId()).isEqualTo(instance.instanceId());
        describe(instance);
        assertThat(provider.start(server).infrastructureId()).isEqualTo(instance.instanceId());
        verify(ec2, times(1)).runInstances(any(RunInstancesRequest.class));
    }

    @Test
    void runningEc2RequiresMinecraftProtocolReadiness() {
        describe(instance(InstanceStateName.RUNNING));
        assertThat(provider.inspect(server).ready()).isFalse();
        when(probe.ready("192.0.2.8", 25565, server.version())).thenReturn(true);
        assertThat(provider.inspect(server).connectionAddress()).isEqualTo("192.0.2.8:25565");
    }

    @Test
    void stoppedInstancesResumeAndTerminationWaitsForEc2() {
        var instance = instance(InstanceStateName.STOPPED);
        describe(instance);
        assertThat(provider.start(server).active()).isTrue();
        verify(ec2).startInstances(argThat((StartInstancesRequest request) ->
                request.instanceIds().contains(instance.instanceId())));
        provider.delete(server);
        verify(ec2).terminateInstances(argThat((TerminateInstancesRequest request) ->
                request.instanceIds().contains(instance.instanceId())));
        describe(instance(InstanceStateName.SHUTTING_DOWN));
        assertThat(provider.deletionComplete(server)).isFalse();
        describe();
        assertThat(provider.deletionComplete(server)).isTrue();
    }

    @Test
    void requiresExplicitTerminationForARecordedEc2Instance() {
        var running = instance(InstanceStateName.RUNNING).toBuilder()
                .tags(provider.launchRequest(server).tagSpecifications().getFirst().tags()).build();
        var recorded = new Server(server.id(), server.name(), server.game(), server.version(), server.memoryMib(),
                server.maxPlayers(), server.eulaAccepted(), server.state(), server.pendingOperation(), running.instanceId(),
                null, null, server.createdAt(), server.updatedAt(), server.revision(), server.ownerId(), server.hosting(),
                server.region(), server.instanceType(), server.players(), server.expiresAt());
        var direct = DescribeInstancesRequest.builder().instanceIds(running.instanceId()).build();

        when(ec2.describeInstances(direct)).thenReturn(DescribeInstancesResponse.builder()
                .reservations(Reservation.builder().instances(running).build()).build());
        assertThat(provider.deletionComplete(recorded)).isFalse();

        when(ec2.describeInstances(direct)).thenReturn(DescribeInstancesResponse.builder()
                .reservations(Reservation.builder().instances(instance(InstanceStateName.TERMINATED)).build()).build());
        assertThat(provider.deletionComplete(recorded)).isTrue();

        when(ec2.describeInstances(direct)).thenThrow(error("InvalidInstanceID.NotFound", 400));
        assertThatThrownBy(() -> provider.deletionComplete(recorded)).isInstanceOf(RetryableInfrastructureException.class);
    }

    @Test
    void classifyThrottlesAndReportTerminalErrorsWithoutLeakingAwsDetails() {
        when(ec2.runInstances(any(RunInstancesRequest.class))).thenThrow(error("RequestLimitExceeded", 503));
        assertThatThrownBy(() -> provider.start(server)).isInstanceOf(RetryableInfrastructureException.class);
        when(ec2.runInstances(any(RunInstancesRequest.class))).thenAnswer(call -> {
            throw error("UnauthorizedOperation", 403);
        });
        assertThatThrownBy(() -> provider.start(server)).isExactlyInstanceOf(InfrastructureException.class)
                .hasMessageContaining("UnauthorizedOperation").hasMessageNotContaining("private diagnostic");
    }

    @Test
    void refusesToMutateWhenAnOwnershipTagMatchesMultipleInstances() {
        describe(instance(InstanceStateName.RUNNING), instance(InstanceStateName.STOPPED));
        assertThatThrownBy(() -> provider.delete(server)).isInstanceOf(InfrastructureException.class)
                .hasMessageContaining("ownership");
        verify(ec2, never()).terminateInstances(any(TerminateInstancesRequest.class));
    }

    @Test
    void disabledAndInvalidSettingsFailClosedWithoutConnectingToAws() {
        assertThat(new AwsSettings(false, "invalid", "", "", "", "", "", 0, 0)
                .supports("us-east-1", "t3.small", 1024)).isFalse();
        assertThat(settings.supports("us-east-1", "t3.small", 2048)).isFalse();
        assertThatThrownBy(() -> new AwsSettings(true, "eu-west-1", "test", settings.ami(),
                settings.subnet(), settings.securityGroup(), settings.instanceProfile(), 8, 300))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void replacementLaunchHasANewStableTokenAndPreservesServerIdentity() {
        var replacement = new Server(server.id(), server.name(), server.game(), server.version(), server.memoryMib(),
                server.maxPlayers(), server.eulaAccepted(), server.state(), server.pendingOperation(), null, null,
                null, server.createdAt(), server.updatedAt(), server.revision(), server.ownerId(), server.hosting(),
                server.region(), server.instanceType(), server.players(), server.expiresAt(), 2);
        var original = provider.launchRequest(server);
        var next = provider.launchRequest(replacement);
        assertThat(next.clientToken()).endsWith("-2").isNotEqualTo(original.clientToken());
        assertThat(provider.launchRequest(replacement).clientToken()).isEqualTo(next.clientToken());
        assertThat(next.tagSpecifications().getFirst().tags()).contains(
                Tag.builder().key("GameCloudServer").value(server.id().toString()).build(),
                Tag.builder().key("GameCloudGeneration").value("2").build());
    }

    private void describe(Instance... instances) {
        when(ec2.describeInstances(any(DescribeInstancesRequest.class))).thenReturn(DescribeInstancesResponse.builder()
                .reservations(Reservation.builder().instances(instances).build()).build());
    }

    private Instance instance(InstanceStateName state) {
        return Instance.builder().instanceId("i-0123456789abcdef0")
                .state(InstanceState.builder().name(state).build()).publicIpAddress("192.0.2.8").build();
    }

    private Ec2Exception error(String code, int status) {
        return (Ec2Exception) Ec2Exception.builder().statusCode(status).message("private diagnostic")
                .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder().errorCode(code).build())
                .build();
    }
}
