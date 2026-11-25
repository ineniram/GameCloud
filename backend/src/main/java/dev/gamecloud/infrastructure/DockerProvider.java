package dev.gamecloud.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.gamecloud.domain.Server;
import dev.gamecloud.game.Minecraft;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Component
public class DockerProvider implements InfrastructureProvider {
    static final String MANAGED_LABEL = "dev.gamecloud.managed";
    static final String SERVER_LABEL = "dev.gamecloud.server";
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

    private final DockerCommand docker;
    private final ObjectMapper json;

    public DockerProvider(DockerCommand docker, ObjectMapper json) {
        this.docker = docker;
        this.json = json;
    }

    @Override
    public Observation start(Server server) {
        Observation current = inspect(server);
        if (current.active()) {
            return current;
        }

        if (current.infrastructureId() == null) {
            var environment = Minecraft.environment(server);
            ensureWorldVolume(server);

            var args = new ArrayList<>(List.of("container", "create",
                    "--name", containerName(server),
                    "--label", MANAGED_LABEL + "=true", "--label", SERVER_LABEL + "=" + server.id(),
                    "--publish", "127.0.0.1::" + Minecraft.PORT,
                    "--mount", "type=volume,source=" + volumeName(server) + ",target=/data",
                    "--memory", (server.memoryMib() + 768) + "m",
                    "--memory-swap", (server.memoryMib() + 768) + "m", "--cpus", "2",
                    "--pids-limit", "512", "--security-opt", "no-new-privileges",
                    "--log-driver", "json-file", "--log-opt", "max-size=5m", "--log-opt", "max-file=2",
                    "--stop-timeout", "75",
                    "--health-cmd", "mc-health", "--health-interval", "5s",
                    "--health-timeout", "4s", "--health-retries", "3", "--health-start-period", "5m"));
            environment.forEach((key, value) -> {
                args.add("--env");
                args.add(key + "=" + value);
            });
            args.add(Minecraft.IMAGE);
            checked(Duration.ofMinutes(5), args.toArray(String[]::new));
            current = inspect(server);
        }

        if (current.infrastructureId() == null) {
            throw new InfrastructureException("Docker did not return the Minecraft container.");
        }
        checked(Duration.ofSeconds(35), "container", "start", current.infrastructureId());
        return inspect(server);
    }

    @Override
    public void stop(Server server) {
        Observation current = inspect(server);
        if (current.active()) {
            checked(Duration.ofSeconds(90), "container", "stop", "--timeout", "75", current.infrastructureId());
        }
    }

    @Override
    public void delete(Server server) {
        stop(server);
        Observation current = inspect(server);
        if (current.infrastructureId() != null) {
            checked(QUERY_TIMEOUT, "container", "rm", current.infrastructureId());
        }
        if (ownedVolumeExists(server)) {
            checked(QUERY_TIMEOUT, "volume", "rm", volumeName(server));
        }
    }

    @Override
    public Observation inspect(Server server) {
        JsonNode container = inspectResource("container", containerName(server));
        if (container == null) {
            return Observation.missing();
        }
        requireOwnership(container.path("Config").path("Labels"), server);
        JsonNode state = container.path("State");
        String status = state.path("Status").asText();
        boolean active = state.path("Running").asBoolean();
        String health = state.path("Health").path("Status").asText(null);
        JsonNode bindings = container.path("NetworkSettings").path("Ports").path(Minecraft.PORT + "/tcp");
        Integer port = null;
        for (JsonNode binding : bindings) {
            if ("127.0.0.1".equals(binding.path("HostIp").asText())) {
                int candidate = binding.path("HostPort").asInt();
                if (candidate > 0 && candidate <= 65535) {
                    port = candidate;
                    break;
                }
            }
        }
        boolean ready = "running".equals(status) && "healthy".equals(health) && port != null;
        return new Observation(container.path("Id").asText(), port, active, ready, status, health);
    }

    public record Usage(double cpuPercent,long memoryBytes,long memoryLimitBytes) {}

    public Usage resourceUsage(Server server) {
        try {
            var container=inspect(server);
            if(!container.active()||container.infrastructureId()==null) return null;
            var data=checked(Duration.ofSeconds(4),"stats","--no-stream","--format","{{json .}}",container.infrastructureId());
            var node=json.readTree(data);
            String[] memory=node.path("MemUsage").asText().split(" / ");
            if(memory.length!=2) return null;
            double cpu=Double.parseDouble(node.path("CPUPerc").asText().replace("%",""));
            if(!Double.isFinite(cpu)||cpu<0) return null;
            return new Usage(cpu,dockerBytes(memory[0]),dockerBytes(memory[1]));
        } catch(RuntimeException | JsonProcessingException ex) {
            return null;
        }
    }

    static long dockerBytes(String input) {
        var matcher=java.util.regex.Pattern.compile("([0-9]+(?:\\.[0-9]+)?)\\s*(B|KiB|MiB|GiB|TiB|kB|MB|GB|TB)").matcher(input);
        if(!matcher.matches()) throw new IllegalArgumentException("Invalid Docker memory reading.");
        String unit=matcher.group(2);
        int power=switch(unit.charAt(0)){ case 'K','k'->1; case 'M'->2; case 'G'->3; case 'T'->4; default->0; };
        return Math.round(Double.parseDouble(matcher.group(1))*Math.pow(unit.contains("i")?1024:1000,power));
    }

    @Override
    public java.util.Optional<dev.gamecloud.operations.PlayerSnapshot> players(Server server, Observation observation) {
        if (!observation.ready() || observation.infrastructureId() == null) return java.util.Optional.empty();
        var result = docker.run(Duration.ofSeconds(5), "exec", observation.infrastructureId(), "rcon-cli", "list");
        return result.exitCode() == 0 ? dev.gamecloud.operations.PlayerSnapshot.fromRcon(result.output())
                : java.util.Optional.empty();
    }

    @Override
    public String logs(Server server, int lines) {
        Observation current = inspect(server);
        return current.infrastructureId() == null ? "" : checked(QUERY_TIMEOUT,
                "container", "logs", "--tail", Integer.toString(lines), "--timestamps", current.infrastructureId());
    }

    void ensureWorldVolume(Server server) {
    if (!ownedVolumeExists(server)) {
        checked(QUERY_TIMEOUT, "volume", "create", "--label", MANAGED_LABEL + "=true",
                "--label", SERVER_LABEL + "=" + server.id(), volumeName(server));
        if (!ownedVolumeExists(server)) {
            throw new InfrastructureException("Docker did not create the requested world volume.");
        }
    }
    }

    boolean ownedVolumeExists(Server server) {
        JsonNode volume = inspectResource("volume", volumeName(server));
        if (volume == null) {
            return false;
        }
        requireOwnership(volume.path("Labels"), server);
        return true;
    }

    private JsonNode inspectResource(String type, String name) {
        var result = docker.run(QUERY_TIMEOUT, type, "inspect", "--format", "{{json .}}", name);
        if (result.exitCode() != 0) {
            if (result.output().contains("No such " + (type.equals("container") ? "container" : "volume") + ": " + name)
                    || result.output().contains("No such object: " + name)
                    || (type.equals("volume") && result.output().endsWith("get " + name + ": no such volume"))) {
                return null;
            }
            throw error(type + " inspect", result);
        }
        try {
            return json.readTree(result.output());
        } catch (JsonProcessingException ex) {
            throw new InfrastructureException("Invalid Docker " + type + " inspect response.", ex);
        }
    }

    private void requireOwnership(JsonNode labels, Server server) {
        if (!"true".equals(labels.path(MANAGED_LABEL).asText())
                || !server.id().toString().equals(labels.path(SERVER_LABEL).asText())) {
            throw new InfrastructureException("Docker resource ownership could not be verified.");
        }
    }

    private String checked(Duration timeout, String... args) {
        var result = docker.run(timeout, args);
        if (result.exitCode() != 0) {
            throw error(args[0] + " " + args[1], result);
        }
        return result.output();
    }

    private InfrastructureException error(String operation, DockerCommand.Result result) {
        var output = result.output();
        return new InfrastructureException("Docker " + operation + " failed: "
                + output.substring(0, Math.min(600, output.length())));
    }

    static String containerName(Server server) {
        return "gamecloud-" + server.id();
    }

    static String volumeName(Server server) {
        return containerName(server) + "-world";
    }
}
