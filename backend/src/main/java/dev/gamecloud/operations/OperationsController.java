package dev.gamecloud.operations;

import dev.gamecloud.service.ServerService;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
public class OperationsController {
    private final ServerService servers;
    private final ActivityService activity;
    private final UsageService usage;
    private final OperationStore store;

    public OperationsController(ServerService servers, ActivityService activity, UsageService usage, OperationStore store) {
        this.servers = servers;
        this.activity = activity;
        this.usage = usage;
        this.store = store;
    }

    public record Policy(boolean enabled, int minutes, IdlePolicy.Action action) {}
    public record Suspend(Integer minutes) {}

    @GetMapping("/servers/{id}/activity")
    public ActivityService.Summary activity(@PathVariable UUID id, Principal principal) {
        return activity.summary(servers.get(owner(principal), id));
    }

    @PutMapping("/servers/{id}/activity/policy")
    public ActivityService.Summary policy(@PathVariable UUID id, @RequestBody Policy policy, Principal principal) {
        return activity.configure(owner(principal), id, policy.enabled(), policy.minutes(), policy.action());
    }

    @PostMapping("/servers/{id}/activity/suspend")
    public ActivityService.Summary suspend(@PathVariable UUID id, @RequestBody Suspend request, Principal principal) {
        return activity.cancel(owner(principal), id, request.minutes());
    }

    @GetMapping("/usage")
    public UsageService.Report usage(Principal principal) {
        return usage.report(owner(principal), null);
    }

    @GetMapping("/servers/{id}/usage")
    public UsageService.Report usage(@PathVariable UUID id, Principal principal) {
        UUID owner = owner(principal);
        servers.get(owner, id);
        return usage.report(owner, id);
    }

    @GetMapping("/servers/{id}/activity/timeline")
    public List<OperationStore.Event> timeline(@PathVariable UUID id, Principal principal) {
        var owner = owner(principal);
        servers.get(owner, id);
        return store.timeline(owner, id);
    }

    @GetMapping("/alerts")
    public List<OperationStore.Alert> alerts(Principal principal) {
        return store.alerts(owner(principal));
    }

    private UUID owner(Principal principal) {
        return UUID.fromString(principal.getName());
    }
}
