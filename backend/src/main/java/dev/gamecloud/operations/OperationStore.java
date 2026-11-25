package dev.gamecloud.operations;

import dev.gamecloud.domain.Server;
import dev.gamecloud.operations.IdlePolicy.Action;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

@Repository
public class OperationStore {
    public record Activity(boolean enabled, int minutes, Action action, Instant suspendedUntil, Instant observedAt,
                           Instant lastActiveAt, Instant zeroSince, Instant readySince, Integer online,
                           Integer capacity, int failures, boolean gatePending, boolean committed) {}

    public record Session(UUID id, UUID serverId, String hosting, String instanceType, int memoryMib, int generation,
                          Instant provisionedAt, Instant computeAt, Instant lastComputeAt, Instant endedAt,
                          long activeMs, long idleMs, String reason) {}

    public record Alert(UUID id, UUID serverId, String kind, String severity, String description,
                        Instant openedAt, Instant resolvedAt) {}

    public record Event(UUID serverId, String kind, String description, Instant at) {}

    private final JdbcTemplate jdbc;

    public OperationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void initialize(UUID server) {
        jdbc.update("INSERT INTO server_activity(server_id) VALUES (?) ON CONFLICT DO NOTHING", server);
    }

    public Activity activity(UUID server) {
        return jdbc.query("SELECT * FROM server_activity WHERE server_id = ?", (rs, row) -> new Activity(
                rs.getBoolean("idle_enabled"), rs.getInt("idle_minutes"), Action.valueOf(rs.getString("idle_action")),
                time(rs, "suspended_until"), time(rs, "observed_at"), time(rs, "last_active_at"),
                time(rs, "zero_since"), time(rs, "ready_since"), rs.getObject("online", Integer.class),
                rs.getObject("capacity", Integer.class), rs.getInt("failures"), rs.getBoolean("gate_pending"),
                rs.getBoolean("shutdown_committed")), server).stream().findFirst().orElse(
                new Activity(false, 15, Action.STOP, null, null, null, null, null, null, null, 0, false, false));
    }

    public void policy(UUID id, boolean enabled, int minutes, Action action) {
        initialize(id);
        jdbc.update("""
                UPDATE server_activity SET idle_enabled=?, idle_minutes=?, idle_action=?, zero_since=NULL WHERE server_id=?
                """, enabled, minutes, action.name(), id);
    }

    public void suspend(UUID id, Instant until) {
        initialize(id);
        jdbc.update("UPDATE server_activity SET suspended_until=?, zero_since=NULL WHERE server_id=?", date(until), id);
    }

    public void reset(UUID id) {
        initialize(id);
        jdbc.update("""
                UPDATE server_activity SET observed_at=NULL, online=NULL, capacity=NULL, zero_since=NULL,
                    ready_since=NULL, failures=0, gate_pending=false, shutdown_committed=false WHERE server_id=?
                """, id);
    }

    public void ready(UUID id, Instant now) {
        initialize(id);
        jdbc.update("UPDATE server_activity SET ready_since=COALESCE(ready_since, ?) WHERE server_id=?", date(now), id);
    }

    public void record(UUID id, PlayerSnapshot players, Instant now, Instant zeroSince) {
        jdbc.update("""
                UPDATE server_activity SET observed_at=?, online=?, capacity=?, zero_since=?, failures=0,
                    last_active_at=CASE WHEN ? > 0 THEN ? ELSE last_active_at END WHERE server_id=?
                """, date(now), players.online(), players.capacity(), date(zeroSince), players.online(), date(now), id);
    }

    public void failed(UUID id) {
        initialize(id);
        jdbc.update("UPDATE server_activity SET failures=failures+1, zero_since=NULL WHERE server_id=?", id);
    }

    public void gate(UUID id, boolean pending, boolean committed) {
        jdbc.update("UPDATE server_activity SET gate_pending=?, shutdown_committed=? WHERE server_id=?",
                pending, committed, id);
    }

    public void open(Server server, Instant now) {
        jdbc.update("""
                INSERT INTO compute_sessions (id, server_id, owner_id, hosting, instance_type, memory_mib,
                                              generation, provisioned_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, UUID.randomUUID(), server.id(), server.ownerId(), server.hosting().name(), server.instanceType(),
                server.memoryMib(), server.hostingGeneration(), date(now));
    }

    public void compute(UUID server, Instant now) {
        jdbc.update("""
                UPDATE compute_sessions SET compute_at=COALESCE(compute_at,?), last_compute_at=?
                WHERE server_id=? AND ended_at IS NULL
                """, date(now), date(now), server);
    }

    public void time(UUID server, long activeMs, long idleMs) {
        jdbc.update("""
                UPDATE compute_sessions SET active_ms=active_ms+?, idle_ms=idle_ms+?
                WHERE server_id=? AND ended_at IS NULL
                """, activeMs, idleMs, server);
    }

    public void close(UUID server, Instant now, String reason, boolean observedStop) {
        jdbc.update("""
                UPDATE compute_sessions SET ended_at=?, reason=?,
                    last_compute_at=CASE WHEN compute_at IS NOT NULL AND ? THEN ? ELSE last_compute_at END
                WHERE server_id=? AND ended_at IS NULL
                """, date(now), reason, observedStop, date(now), server);
    }

    @org.springframework.scheduling.annotation.Scheduled(initialDelay = 12000, fixedDelay = 12000)
    public void recoverClosed() {
        jdbc.update("""
                UPDATE compute_sessions c SET ended_at=s.updated_at, reason='RECOVERED'
                FROM servers s WHERE c.server_id=s.id AND c.ended_at IS NULL
                    AND s.state IN ('STOPPED','DELETED') AND c.provisioned_at <= s.updated_at
                """);
    }

    public List<Session> sessions(UUID owner, UUID server) {
        String base = "SELECT * FROM compute_sessions WHERE owner_id=?";
        String order = " ORDER BY provisioned_at DESC";
        var mapper = (org.springframework.jdbc.core.RowMapper<Session>) (rs, row) -> new Session(
                rs.getObject("id", UUID.class), rs.getObject("server_id", UUID.class), rs.getString("hosting"),
                rs.getString("instance_type"), rs.getInt("memory_mib"), rs.getInt("generation"),
                time(rs, "provisioned_at"), time(rs, "compute_at"), time(rs, "last_compute_at"),
                time(rs, "ended_at"), rs.getLong("active_ms"), rs.getLong("idle_ms"), rs.getString("reason"));
        return server == null ? jdbc.query(base + order, mapper, owner)
                : jdbc.query(base + " AND server_id=?" + order, mapper, owner, server);
    }

    public void event(Server server, String kind, String description, Instant now) {
        jdbc.update("""
                INSERT INTO server_activity_events(id,owner_id,server_id,occurred_at,kind,description)
                VALUES (?,?,?,?,?,?)
                """, UUID.randomUUID(), server.ownerId(), server.id(), date(now), kind, description);
    }

    public List<Event> timeline(UUID owner, UUID server) {
        return jdbc.query("""
                SELECT * FROM server_activity_events WHERE owner_id=? AND server_id=?
                ORDER BY occurred_at DESC LIMIT 100
                """, (rs, row) -> new Event(rs.getObject("server_id", UUID.class), rs.getString("kind"),
                rs.getString("description"), time(rs,"occurred_at")), owner, server);
    }

    public void alert(UUID owner, UUID server, String kind, String severity, String description, Instant now) {
        jdbc.update("""
                INSERT INTO operational_alerts (id, owner_id, scope_id, server_id, kind, severity, description, opened_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (scope_id,kind) WHERE resolved_at IS NULL
                DO UPDATE SET severity=excluded.severity, description=excluded.description
                """, UUID.randomUUID(), owner, server == null ? owner : server, server, kind, severity, description, date(now));
    }

    public void resolve(UUID scope, String kind, Instant now) {
        jdbc.update("UPDATE operational_alerts SET resolved_at=? WHERE scope_id=? AND kind=? AND resolved_at IS NULL",
                date(now), scope, kind);
    }

    public void resolveServer(UUID server, Instant now) {
        jdbc.update("UPDATE operational_alerts SET resolved_at=? WHERE scope_id=? AND resolved_at IS NULL",
                date(now), server);
    }

    public List<Alert> alerts(UUID owner) {
        return jdbc.query("""
                SELECT * FROM operational_alerts WHERE owner_id=?
                ORDER BY (resolved_at IS NULL) DESC, opened_at DESC LIMIT 200
                """, (rs, row) -> new Alert(rs.getObject("id", UUID.class), rs.getObject("server_id", UUID.class),
                rs.getString("kind"), rs.getString("severity"), rs.getString("description"),
                time(rs, "opened_at"), time(rs, "resolved_at")), owner);
    }

    private static OffsetDateTime date(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant time(ResultSet rs, String column) throws SQLException {
        var date = rs.getObject(column, OffsetDateTime.class);
        return date == null ? null : date.toInstant();
    }
}
