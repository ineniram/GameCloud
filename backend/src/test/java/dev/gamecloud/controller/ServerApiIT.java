package dev.gamecloud.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.test.context.support.WithMockUser;
import software.amazon.awssdk.services.ec2.Ec2Client;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "gamecloud.reconcile-delay=3600000",
    "gamecloud.monitor-token=synthetic-monitor-token-for-integration-only",
    "gamecloud.aws.enabled=true",
    "gamecloud.aws.deployment=gamecloud-test",
    "gamecloud.aws.ami=ami-0123456789abcdef0",
    "gamecloud.aws.subnet=subnet-0123456789abcdef0",
    "gamecloud.aws.security-group=sg-0123456789abcdef0",
    "gamecloud.aws.instance-profile=gamecloud-test-guest",
    "gamecloud.aws.max-servers=2",
    "gamecloud.world.bucket=gamecloud-test-backup",
    "gamecloud.world.max-backups=2",
    "gamecloud.world.command-document=gamecloud-test-world"
})
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@AutoConfigureMockMvc
class ServerApiIT {
    private static final PostgreSQLContainer<?> DATABASE = new PostgreSQLContainer<>("postgres:17-alpine");
    static final String OWNER = "1c286c4f-e3bc-468e-971e-d3d032113423";
    private static final String OTHER = "de9e73ee-9f95-4e2f-bcdc-afc632b4d87b";
    private static final String HEADER = "X-GameCloud-Request";
    private static final String SPEC = """
            {"name":"Survival","version":"1.21.11","memoryMib":1024,"maxPlayers":4,"eulaAccepted":true}
            """;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired dev.gamecloud.reliability.ClaimStore claims;
    @Autowired dev.gamecloud.reliability.WorkerCoordinator workers;
    @Autowired dev.gamecloud.operations.OperationStore operations;
    @Autowired dev.gamecloud.repository.ServerRepository servers;
    @Autowired dev.gamecloud.world.WorldRequests worldRequests;
    @MockitoBean(name = "providerRouter") InfrastructureProvider provider;
    @MockitoBean Ec2Client ec2;

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        DATABASE.start();
        registry.add("spring.datasource.url", DATABASE::getJdbcUrl);
        registry.add("spring.datasource.username", DATABASE::getUsername);
        registry.add("spring.datasource.password", DATABASE::getPassword);
    }

    @AfterAll
    static void stopDatabase() {
        DATABASE.stop();
    }

    @BeforeEach
    void resetInventory() {
        jdbc.update("DELETE FROM alert_deliveries");
        jdbc.update("DELETE FROM operation_history");
        jdbc.update("DELETE FROM worker_claims");
        jdbc.update("DELETE FROM recovery_policy");
        jdbc.update("DELETE FROM server_activity_events");
        jdbc.update("DELETE FROM operational_alerts");
        jdbc.update("DELETE FROM compute_sessions");
        jdbc.update("DELETE FROM server_activity");
        jdbc.update("DELETE FROM world_restores");
        jdbc.update("DELETE FROM world_settings");
        jdbc.update("DELETE FROM world_backups");
        jdbc.update("DELETE FROM servers");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("INSERT INTO accounts (id, username, password_hash) VALUES (?, 'owner', 'unused'), (?, 'other', 'unused')",
                UUID.fromString(OWNER), UUID.fromString(OTHER));
    }

    @Test
    @WithMockUser(username = OWNER)
    void persistsConfigurationAndSerializesConflictingOperations() throws Exception {
        String id = create();
        mvc.perform(get("/api/servers")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(id));
        mvc.perform(post("/api/servers/{id}/start", id).with(csrf()).header(HEADER, "local"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PROVISIONING"));
        mvc.perform(post("/api/servers/{id}/start", id).with(csrf()).header(HEADER, "local"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.revision").value(1));
        mvc.perform(post("/api/servers/{id}/stop", id).with(csrf()).header(HEADER, "local"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail").exists());
        assertThat(jdbc.queryForObject("SELECT pending_operation FROM servers WHERE id = ?", String.class,
                UUID.fromString(id))).isEqualTo("START");
    }

    @Test
    @WithMockUser(username = OWNER)
    void validatesEulaConfigurationAndLocalRequestRequirements() throws Exception {
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "local").contentType("application/json")
                        .content(SPEC.replace("true", "false")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value(
                        org.hamcrest.Matchers.containsString("EULA")));
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "local").contentType("application/json")
                        .content(SPEC.replace("1.21.11", "latest")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/servers").with(csrf()).contentType("application/json").content(SPEC))
                .andExpect(status().isBadRequest());
        mvc.perform(get(java.net.URI.create("http://untrusted.example/api/servers"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/servers/{id}", UUID.randomUUID())).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM servers", Integer.class)).isZero();
    }

    @Test
    @WithMockUser(username = OWNER)
    void enforcesInventoryLimit() throws Exception {
        for (int index = 0; index < 4; index++) {
            create();
        }
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "local").contentType("application/json").content(SPEC))
                .andExpect(status().isConflict());
    }

    @Test
    @WithMockUser(username = OWNER)
    void returnsLiveStatusAndDescriptiveDockerErrors() throws Exception {
        String id = create();
        when(provider.inspect(any())).thenReturn(InfrastructureProvider.Observation.missing());
        mvc.perform(get("/api/servers/{id}/status", id))
                .andExpect(status().isOk()).andExpect(jsonPath("$.runtime.containerState").value("missing"));
        when(provider.inspect(any())).thenThrow(new dev.gamecloud.infrastructure.InfrastructureException("Daemon unavailable"));
        mvc.perform(get("/api/servers/{id}/status", id))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.detail").value("Daemon unavailable"));
    }

    @Test
    @WithMockUser(username = OWNER)
    void enforcesOwnershipAcrossReadsLogsAndMutations() throws Exception {
        String id = create();
        var other = user(OTHER);
        mvc.perform(get("/api/servers").with(other)).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        for (String suffix : new String[]{"", "/status", "/logs"}) {
            mvc.perform(get("/api/servers/" + id + suffix).with(other)).andExpect(status().isNotFound());
        }
        for (String operation : new String[]{"start", "stop", "restart"}) {
            mvc.perform(post("/api/servers/" + id + "/" + operation).with(other).with(csrf()).header(HEADER, "test"))
                    .andExpect(status().isNotFound());
        }
        mvc.perform(delete("/api/servers/" + id).with(other).with(csrf()).header(HEADER, "test"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/servers").with(anonymous())).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/servers/" + id + "/start").header(HEADER, "test")).andExpect(status().isForbidden());
        org.mockito.Mockito.verifyNoInteractions(provider);
    }

    @Test
    void registersHashesLogsInAndLogsOut() throws Exception {
        var credentials = """
                {"username":"TestPlayer","password":"a secure test password"}
                """;
        mvc.perform(post("/api/auth/register").with(anonymous()).with(csrf())
                        .contentType("application/json").content(credentials))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT password_hash FROM accounts WHERE username='testplayer'", String.class))
                .startsWith("$2").doesNotContain("secure test password");
        mvc.perform(post("/api/auth/login").with(anonymous()).with(csrf())
                        .contentType("application/json").content(credentials.replace("secure", "wrong")))
                .andExpect(status().isUnauthorized());
        var response = mvc.perform(post("/api/auth/login").with(anonymous()).with(csrf())
                        .contentType("application/json").content(credentials))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("testplayer")).andReturn();
        var session = response.getResponse().getCookie("SESSION");
        assertThat(session).isNotNull();
        mvc.perform(get("/api/auth/me").cookie(session))
                .andExpect(status().isOk()).andExpect(jsonPath("$.username").value("testplayer"));
        var csrfResponse=mvc.perform(get("/api/auth/csrf").cookie(session)).andExpect(status().isOk()).andReturn();
        var token=json.readTree(csrfResponse.getResponse().getContentAsString());
        mvc.perform(post("/api/auth/logout").cookie(session).header(token.path("headerName").asText(),
                token.path("token").asText())).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").cookie(session)).andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(username = OWNER)
    void validatesCloudSelectionAndEnforcesPerUserAndDeploymentQuotas() throws Exception {
        String cloud = SPEC.strip().replace("}", """
                ,"hosting":"AWS","region":"us-east-1","instanceType":"t3.small",
                 "players":["TestPlayer"],"costAccepted":true}
                """);
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test").contentType("application/json")
                        .content(cloud.replace("t3.small", "m8g.48xlarge"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test").contentType("application/json")
                        .content(cloud.replace("us-east-1", "us-west-2"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test").contentType("application/json")
                        .content(cloud.replace("TestPlayer", "illegal;player"))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test").contentType("application/json")
                        .content(cloud.replace("\"costAccepted\":true", "\"costAccepted\":false")))
                .andExpect(status().isBadRequest());
        var created = mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test")
                        .contentType("application/json").content(cloud))
                .andExpect(status().isCreated()).andExpect(jsonPath("$.hosting").value("AWS")).andReturn();
        String id = json.readTree(created.getResponse().getContentAsString()).path("id").asText();
        mvc.perform(post("/api/servers/" + id + "/start").with(csrf()).header(HEADER, "test"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.expiresAt").exists());
        mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "test").contentType("application/json").content(cloud))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/servers").with(user(OTHER)).with(csrf()).header(HEADER, "test")
                        .contentType("application/json").content(cloud)).andExpect(status().isCreated());
        var thirdOwner = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, username, password_hash) VALUES (?, 'thirdowner', 'unused')", thirdOwner);
        mvc.perform(post("/api/servers").with(user(thirdOwner.toString())).with(csrf()).header(HEADER, "test")
                        .contentType("application/json").content(cloud)).andExpect(status().isConflict());
    }

    @Test
    @WithMockUser(username = OWNER)
    void persistsSingleBackupAndProtectsOwnershipAndRestoreReferences() throws Exception {
        String source = create();
        String target = create();
        jdbc.update("UPDATE servers SET state='RUNNING' WHERE id=?", UUID.fromString(source));
        String backup;
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Callable<String> request = () -> {
                gate.await();
                return mvc.perform(post("/api/servers/" + source + "/backups").with(user(OWNER)).with(csrf()))
                        .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("QUEUED"))
                        .andReturn().getResponse().getContentAsString();
            };
            var first = executor.submit(request);
            var second = executor.submit(request);
            gate.countDown();
            backup = json.readTree(first.get()).path("id").asText();
            assertThat(json.readTree(second.get()).path("id").asText()).isEqualTo(backup);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM world_backups", Integer.class)).isEqualTo(1);
        mvc.perform(post("/api/servers/" + source + "/stop").with(csrf()).header(HEADER, "test"))
                .andExpect(status().isConflict());
        mvc.perform(get("/api/backups").with(user(OTHER))).andExpect(status().isOk())
                .andExpect(jsonPath("$.backups").isEmpty());
        mvc.perform(delete("/api/backups/" + backup).with(user(OTHER)).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(get("/api/servers/" + source + "/world").with(user(OTHER))).andExpect(status().isNotFound());

        jdbc.update("UPDATE world_backups SET state='READY', size_bytes=101, raw_bytes=401, checksum=? WHERE id=?",
                "a".repeat(64), UUID.fromString(backup));
        mvc.perform(get("/api/backups")).andExpect(status().isOk())
                .andExpect(jsonPath("$.storedBytes").value(101));
        mvc.perform(post("/api/servers/" + target + "/world/restore").with(csrf()).contentType("application/json")
                        .content(json.writeValueAsString(java.util.Map.of("backupId", backup))))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("QUEUED"));
        mvc.perform(delete("/api/backups/" + backup).with(csrf())).andExpect(status().isConflict());
        var nonOwnerTarget = createAs(OTHER);
        mvc.perform(post("/api/servers/" + nonOwnerTarget + "/world/restore").with(user(OTHER)).with(csrf())
                        .contentType("application/json").content(json.writeValueAsString(java.util.Map.of("backupId", backup))))
                .andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(username = OWNER)
    void persistsAutomaticScheduleAndQueuesOnlyOneDueSnapshot() throws Exception {
        var id = UUID.fromString(create());
        jdbc.update("UPDATE servers SET state='RUNNING', updated_at=now() - interval '11 minutes' WHERE id=?", id);
        var server = servers.find(id, false).orElseThrow();
        var due = worldRequests.scheduled(server);
        assertThat(due.kind()).isEqualTo(dev.gamecloud.world.WorldBackup.Kind.SCHEDULED);
        assertThat(worldRequests.scheduled(server)).isNull();
        mvc.perform(put("/api/servers/" + id + "/world/schedule").with(csrf())
                        .contentType("application/json").content("{\"minutes\":4}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/servers/" + id + "/world/schedule").with(csrf())
                        .contentType("application/json").content("{\"minutes\":null}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.schedule.minutes").isEmpty());
    }

    @Test
    @WithMockUser(username = OWNER)
    void quotaReservesPendingBackupsAndRejectsTheNextSnapshot() throws Exception {
        var id = UUID.fromString(create());
        jdbc.update("UPDATE servers SET state='RUNNING' WHERE id=?", id);
        for (int index = 0; index < 2; index++) {
            mvc.perform(post("/api/servers/" + id + "/backups").with(csrf()))
                    .andExpect(status().isAccepted());
            jdbc.update("UPDATE world_backups SET state='READY', size_bytes=100 WHERE server_id=?", id);
        }
        mvc.perform(post("/api/servers/" + id + "/backups").with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("quota")));
        mvc.perform(get("/api/backups"))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.storedBytes").value(200));
    }

    @Test
    @WithMockUser(username = OWNER)
    void protectsOperationalEndpointsAndDeduplicatesOpenIncidents() throws Exception {
        UUID owner = UUID.fromString(OWNER);
        UUID id = UUID.fromString(create());
        var policy = put("/api/servers/" + id + "/activity/policy").with(csrf()).contentType("application/json")
                .content("""
                        {"enabled":true,"minutes":1,"action":"STOP"}
                        """);
        mvc.perform(policy).andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        mvc.perform(get("/api/servers/" + id + "/activity").with(user(OTHER))).andExpect(status().isNotFound());
        mvc.perform(get("/api/servers/" + id + "/usage").with(user(OTHER))).andExpect(status().isNotFound());
        mvc.perform(get("/api/servers/" + id + "/activity/timeline").with(user(OTHER))).andExpect(status().isNotFound());
        mvc.perform(post("/api/servers/" + id + "/resume").with(user(OTHER)).with(csrf()).header(HEADER, "test"))
                .andExpect(status().isNotFound());

        var now = java.time.Instant.now();
        operations.alert(owner, id, "MONITORING_FAILURE", "WARNING", "First failed observation", now);
        operations.alert(owner, id, "MONITORING_FAILURE", "WARNING", "Repeated failed observation", now.plusSeconds(1));
        mvc.perform(get("/api/alerts")).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].description").value("Repeated failed observation"));
        mvc.perform(get("/api/alerts").with(user(OTHER))).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        operations.resolve(id, "MONITORING_FAILURE", now.plusSeconds(2));
        operations.alert(owner, id, "MONITORING_FAILURE", "WARNING", "New incident", now.plusSeconds(3));
        mvc.perform(get("/api/alerts")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].resolvedAt").isNotEmpty());
    }

    @Test
    @WithMockUser(username = OWNER)
    void resumeIsIdempotentAndHistoryRecoveryDoesNotInventRuntime() throws Exception {
        UUID id = UUID.fromString(create());
        var at = java.time.Instant.now().minusSeconds(40);
        jdbc.update("UPDATE servers SET state='STOPPED' WHERE id=?", id);
        var server = servers.find(id, false).orElseThrow();
        operations.open(server, at);
        operations.compute(id, at.plusSeconds(4));
        operations.compute(id, at.plusSeconds(12));
        operations.recoverClosed();
        mvc.perform(get("/api/servers/" + id + "/usage")).andExpect(status().isOk())
                .andExpect(jsonPath("$.totals.computeMs").value(8000))
                .andExpect(jsonPath("$.sessions[0].reason").value("RECOVERED"));
        for (int call = 0; call < 2; call++) {
            mvc.perform(post("/api/servers/" + id + "/resume").with(csrf()).header(HEADER, "test"))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.state").value("PROVISIONING"))
                    .andExpect(jsonPath("$.revision").value(1));
        }
    }

    @Test
    @WithMockUser(username = OWNER)
    void cloudResumePinsLatestVerifiedBackupForTheSameLogicalServer() throws Exception {
        UUID owner = UUID.fromString(OWNER);
        UUID server = UUID.fromString(create());
        UUID older = UUID.randomUUID();
        UUID latest = UUID.randomUUID();
        jdbc.update("""
                UPDATE servers SET state='STOPPED', hosting='AWS', hosting_generation=1, region='us-east-1',
                    instance_type='t3.small', players='PlayerOne' WHERE id=?
                """, server);
        for (var candidate : new UUID[]{older, latest}) {
            jdbc.update("""
                    INSERT INTO world_backups(id, owner_id, server_id, minecraft_version, hosting, object_key,
                        kind, state, checksum, created_at)
                    VALUES (?, ?, ?, '1.21.11','AWS',?,'SHUTDOWN','READY',?,?::timestamptz)
                    """, candidate, owner, server, "worlds/" + owner + "/" + candidate + ".tar.gz",
                    "a".repeat(64), candidate.equals(latest) ? "2026-11-24T01:01:00Z" : "2026-11-24T01:00:00Z");
        }
        var path = "/api/servers/" + server;
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post(path + "/resume").with(csrf()).header(HEADER, "test"))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(server.toString()))
                    .andExpect(jsonPath("$.hostingGeneration").value(1)).andExpect(jsonPath("$.revision").value(1));
        }
        assertThat(jdbc.queryForObject("SELECT backup_id FROM world_restores WHERE server_id=?", UUID.class, server))
                .isEqualTo(latest);
    }

    @Test
    @WithMockUser(username = OWNER)
    void ownerMonitoringAndPrometheusSecurityAreSeparate() throws Exception {
        var id=create();
        mvc.perform(get("/api/servers/" + id + "/monitoring")).andExpect(status().isOk())
                .andExpect(jsonPath("$.resource").isEmpty()).andExpect(jsonPath("$.externalAlertsEnabled").value(false));
        mvc.perform(get("/api/servers/" + id + "/monitoring").with(user(OTHER))).andExpect(status().isNotFound());
        mvc.perform(put("/api/servers/" + id + "/monitoring/recovery").with(csrf()).with(user(OTHER))
                .contentType("application/json").content("{\"enabled\":true,\"maxAttempts\":2}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/actuator/health").with(anonymous())).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/health/readiness").header("Authorization","Bearer synthetic-monitor-token-for-integration-only")
                .with(anonymous())).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/actuator/prometheus").header("Authorization","Bearer synthetic-monitor-token-for-integration-only")
                .with(anonymous())).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("gamecloud_workers_available")));
    }

    @Test
    @WithMockUser(username = OWNER)
    void atomicClaimsRejectContentionStaleWritesAndRecoverAbandonment() throws Exception {
        var server=UUID.fromString(create());
        var task=new dev.gamecloud.reliability.Work(UUID.randomUUID(),"START");
        long began=System.nanoTime();
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var gate=new java.util.concurrent.CountDownLatch(1);
            var contenders=new java.util.ArrayList<java.util.concurrent.Future<java.util.Optional<dev.gamecloud.reliability.ClaimStore.Claim>>>();
            for(int i=0;i<48;i++) contenders.add(pool.submit(()->{
                gate.await();
                return claims.claim(server,UUID.randomUUID(),task,1,false);
            }));
            gate.countDown();
            var won=new java.util.ArrayList<dev.gamecloud.reliability.ClaimStore.Claim>();
            for(var contender:contenders) contender.get().ifPresent(won::add);
            assertThat(won).hasSize(1);
            long contentionMs=java.time.Duration.ofNanos(System.nanoTime()-began).toMillis();
            var old=won.getFirst();
            dev.gamecloud.reliability.ClaimStore.Claim recovered=null;
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
            while(recovered==null && System.nanoTime()<deadline) {
                recovered=claims.claim(server,UUID.randomUUID(),task,10,false).orElse(null);
                if(recovered==null) Thread.sleep(10);
            }
            assertThat(recovered).isNotNull();
            assertThat(recovered.abandoned()).isTrue();
            assertThat(claims.finish(old,0,0)).isFalse();
            assertThat(claims.renew(recovered,10)).isTrue();
            assertThat(claims.finish(recovered,0,0)).isTrue();
            long abandonedMs=java.time.Duration.ofNanos(System.nanoTime()-began).toMillis();
            System.out.println("GC5_CLAIMS contested=48 contenders=8 winners=1 contention_ms="+contentionMs+" expiration_recovery_ms="+abandonedMs);
        }

        workers.run(server,snapshot->{
            jdbc.update("UPDATE worker_claims SET expires_at=clock_timestamp()-interval '1 second' WHERE server_id=?",server);
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    servers.update(snapshot,dev.gamecloud.domain.Server.State.FAILED,null,null,null,"stale"))
                    .isInstanceOf(dev.gamecloud.reliability.StaleClaim.class);
        }, (snapshot,work)->{});
        assertThat(servers.find(server,false).orElseThrow().state()).isEqualTo(dev.gamecloud.domain.Server.State.CREATED);
    }

    @Test
    @WithMockUser(username = OWNER)
    void alertOutboxHasOneDeliveryPerOpenIncident() throws Exception {
        var id=UUID.fromString(create());
        var owner=UUID.fromString(OWNER);
        operations.alert(owner,id,"BACKUP_FAILED","ERROR","Backup failed.",java.time.Instant.now());
        operations.alert(owner,id,"BACKUP_FAILED","ERROR","Backup failed again.",java.time.Instant.now());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alert_deliveries",Integer.class)).isEqualTo(1);
    }

    private String createAs(String username) throws Exception {
        var response = mvc.perform(post("/api/servers").with(user(username)).with(csrf()).header(HEADER, "local")
                        .contentType("application/json").content(SPEC))
                .andExpect(status().isCreated()).andReturn().getResponse();
        return json.readTree(response.getContentAsString()).path("id").asText();
    }

    private String create() throws Exception {
        var response = mvc.perform(post("/api/servers").with(csrf()).header(HEADER, "local")
                        .contentType("application/json").content(SPEC))
                .andExpect(status().isCreated()).andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.state").value("CREATED")).andReturn().getResponse();
        return json.readTree(response.getContentAsString()).path("id").asText();
    }
}
