package dev.gamecloud.controller;

import dev.gamecloud.domain.Server;
import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.ServerSpec;
import dev.gamecloud.game.Minecraft;
import dev.gamecloud.infrastructure.InfrastructureProvider;
import dev.gamecloud.infrastructure.InfrastructureProvider.Observation;
import dev.gamecloud.service.ServerService;
import dev.gamecloud.infrastructure.aws.AwsSettings;
import java.security.Principal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class ServerController {
    private final ServerService servers;
    private final InfrastructureProvider infrastructure;

    private final AwsSettings aws;
    private final dev.gamecloud.operations.UsageService usage;

    public ServerController(ServerService servers, InfrastructureProvider infrastructure, AwsSettings aws, dev.gamecloud.operations.UsageService usage) {
        this.servers = servers;
        this.infrastructure = infrastructure;
        this.aws = aws;
        this.usage = usage;
    }

    public record Options(List<String> versions, List<Integer> memoryMib, int maxPlayers, int capacity, CloudOptions cloud) {}
    public record CloudOptions(String region, List<AwsSettings.Hardware> hardware, int lifetimeMinutes) {}
    public record Status(Server server, Observation runtime, String connectionAddress) {}
    public record Logs(String text) {}

    @GetMapping("/options")
    public Options options() {
        return new Options(Minecraft.VERSIONS, Minecraft.MEMORY, 20, ServerService.CAPACITY,
                aws.enabled() ? new CloudOptions(aws.region(), AwsSettings.HARDWARE.stream().map(hw ->
                        new AwsSettings.Hardware(hw.instanceType(), hw.maxHeapMib(), usage.hourly(hw.instanceType()))).toList(), aws.lifetimeMinutes()) : null);
    }

    @PostMapping("/servers")
    public ResponseEntity<Server> create(@Valid @RequestBody ServerSpec spec,
                                         @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        var server = servers.create(owner(principal), spec);
        return ResponseEntity.created(URI.create("/api/servers/" + server.id())).body(server);
    }

    @GetMapping("/servers")
    public List<Server> list(Principal principal) {
        return servers.list(owner(principal));
    }

    @GetMapping("/servers/{id}")
    public Server details(@PathVariable UUID id, Principal principal) {
        return servers.get(owner(principal), id);
    }

    @PostMapping("/servers/{id}/start")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Server start(@PathVariable UUID id, @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        return servers.request(owner(principal), id, Operation.START);
    }

    @PostMapping("/servers/{id}/resume")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Server resume(@PathVariable UUID id, @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        return servers.request(owner(principal), id, Operation.START);
    }

    @PostMapping("/servers/{id}/stop")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Server stop(@PathVariable UUID id, @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        return servers.request(owner(principal), id, Operation.STOP);
    }

    @PostMapping("/servers/{id}/restart")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Server restart(@PathVariable UUID id, @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        return servers.request(owner(principal), id, Operation.RESTART);
    }

    @DeleteMapping("/servers/{id}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Server delete(@PathVariable UUID id, @RequestHeader("X-GameCloud-Request") String localRequest, Principal principal) {
        return servers.request(owner(principal), id, Operation.DELETE);
    }

    @GetMapping("/servers/{id}/status")
    public Status status(@PathVariable UUID id, Principal principal) {
        var server = servers.get(owner(principal), id);
        var runtime = server.state() == Server.State.DELETED ? Observation.missing() : infrastructure.inspect(server);
        String address = server.pendingOperation() == Operation.HIBERNATE ? null : runtime.connectionAddress();
        return new Status(server, runtime, address);
    }

    @GetMapping("/servers/{id}/logs")
    public Logs logs(@PathVariable UUID id, @RequestParam(defaultValue = "100") @Min(1) @Max(200) int lines, Principal principal) {
        var server = servers.get(owner(principal), id);
        return new Logs(server.state() == Server.State.DELETED ? "" : infrastructure.logs(server, lines));
    }
    private UUID owner(Principal principal) {
        return UUID.fromString(principal.getName());
    }
}
