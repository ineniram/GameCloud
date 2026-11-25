package dev.gamecloud.world;

import dev.gamecloud.service.ServerService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class WorldController {
    private final WorldRequests requests;
    private final ServerService servers;

    public WorldController(WorldRequests requests, ServerService servers) {
        this.requests = requests;
        this.servers = servers;
    }

    public record RestoreSpec(@NotNull UUID backupId, boolean replaceWorld) {}
    public record AutomaticBackup(Integer minutes) {}

    @GetMapping("/backups")
    public WorldRequests.Inventory inventory(Principal principal) {
        return requests.list(owner(principal));
    }

    @DeleteMapping("/backups/{id}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public WorldBackup delete(@PathVariable UUID id, Principal principal) {
        return requests.delete(owner(principal), id);
    }

    @GetMapping("/servers/{id}/world")
    public WorldRequests.Overview world(@PathVariable UUID id, Principal principal) {
        return requests.overview(servers.get(owner(principal), id));
    }

    @PostMapping("/servers/{id}/backups")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public WorldBackup backup(@PathVariable UUID id, Principal principal) {
        return requests.manual(owner(principal), id);
    }

    @PutMapping("/servers/{id}/world/schedule")
    public WorldRequests.Overview schedule(@PathVariable UUID id, @RequestBody AutomaticBackup config,
                                           Principal principal) {
        var owner = owner(principal);
        requests.schedule(owner, id, config.minutes());
        return requests.overview(servers.get(owner, id));
    }

    @PostMapping("/servers/{id}/world/restore")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public WorldRestore restore(@PathVariable UUID id, @Valid @RequestBody RestoreSpec config,
                                Principal principal) {
        return requests.restore(owner(principal), id, config.backupId(), config.replaceWorld());
    }

    private UUID owner(Principal principal) {
        return UUID.fromString(principal.getName());
    }
}
