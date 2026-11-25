package dev.gamecloud.repository;

import dev.gamecloud.domain.Server;
import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.Server.State;
import dev.gamecloud.domain.ServerSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ServerRepository {
    private static final RowMapper<Server> MAP = (rs, row) -> {
        String operation = rs.getString("pending_operation");
        var expiresAt = rs.getObject("expires_at", OffsetDateTime.class);
        return new Server(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("game"),
                rs.getString("version"), rs.getInt("memory_mib"), rs.getInt("max_players"),
                rs.getBoolean("eula_accepted"), State.valueOf(rs.getString("state")),
                operation == null ? null : Operation.valueOf(operation), rs.getString("infrastructure_id"),
                rs.getObject("port", Integer.class), rs.getString("failure"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(), rs.getLong("revision"),
                rs.getObject("owner_id", UUID.class), Server.Hosting.valueOf(rs.getString("hosting")),
                rs.getString("region"), rs.getString("instance_type"), rs.getString("players"),
                expiresAt == null ? null : expiresAt.toInstant(), rs.getInt("hosting_generation"));
    };

    private final JdbcTemplate jdbc;

    public ServerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void lockInventory() {
        jdbc.queryForObject("SELECT id FROM server_inventory_lock WHERE id = 1 FOR UPDATE", Integer.class);
    }

    public int countActive(Server.Hosting hosting) {
        return jdbc.queryForObject("SELECT count(*) FROM servers WHERE state <> 'DELETED' AND hosting = ?",
                Integer.class, hosting.name());
    }

    public int countOwned(UUID owner, Server.Hosting hosting) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM servers WHERE owner_id = ? AND hosting = ? AND state <> 'DELETED'
                """, Integer.class, owner, hosting.name());
    }

    public Server insert(UUID id, UUID owner, ServerSpec spec, String game, Server.Hosting hosting, String players) {
        return jdbc.queryForObject("""
                INSERT INTO servers (id, name, game, version, memory_mib, max_players, eula_accepted,
                                     owner_id, hosting, region, instance_type, players, state)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CREATED') RETURNING *
                """, MAP, id, spec.name(), game, spec.version(), spec.memoryMib(), spec.maxPlayers(),
                spec.eulaAccepted(), owner, hosting.name(), spec.region(), spec.instanceType(), players);
    }

    public List<Server> listOwned(UUID owner) {
        return jdbc.query("""
                SELECT * FROM servers WHERE owner_id = ? AND state <> 'DELETED' ORDER BY created_at DESC, id
                """, MAP, owner);
    }

    public Optional<Server> findOwned(UUID owner, UUID id, boolean lock) {
        return jdbc.query("SELECT * FROM servers WHERE id = ? AND owner_id = ?" + (lock ? " FOR UPDATE" : ""),
                MAP, id, owner).stream().findFirst();
    }

    public List<Server> list() {
        return jdbc.query("SELECT * FROM servers WHERE state <> 'DELETED' ORDER BY created_at DESC, id", MAP);
    }

    public Optional<Server> find(UUID id, boolean lock) {
        String suffix = lock ? " FOR UPDATE" : "";
        return jdbc.query("SELECT * FROM servers WHERE id = ?" + suffix, MAP, id).stream().findFirst();
    }

    public boolean recoverGeneration(Server server, boolean replace) {
        return jdbc.update("""
                UPDATE servers SET state='PROVISIONING', pending_operation='RECOVER', operation_id=gen_random_uuid(),
                    infrastructure_id=CASE WHEN ? THEN NULL ELSE infrastructure_id END,
                    hosting_generation=hosting_generation+CASE WHEN ? THEN 1 ELSE 0 END,
                    port=NULL,failure=NULL,updated_at=now(),revision=revision+1
                WHERE id=? AND revision=? AND state='FAILED'
                """, replace,replace,server.id(),server.revision())==1;
    }

    public boolean completeReplacement(Server server) {
        return jdbc.update("""
                UPDATE servers SET state='STOPPED', pending_operation=NULL, infrastructure_id=NULL, port=NULL,
                    expires_at=NULL, failure=NULL, hosting_generation=hosting_generation+1,
                    updated_at=now(), revision=revision+1 WHERE id=? AND revision=?
                """, server.id(), server.revision()) == 1;
    }

    public List<Server> allOwned(UUID owner) {
        return jdbc.query("SELECT * FROM servers WHERE owner_id=?", MAP, owner);
    }

    public void recordRetry(Server server, String failure) {
        jdbc.update("""
                UPDATE servers SET failure = ?, revision = revision + 1
                WHERE id = ? AND revision = ? AND failure IS DISTINCT FROM ?
                """, failure, server.id(), server.revision(), failure);
    }

    public Optional<Server> update(Server current, State state, Operation operation, String infrastructureId,
                                   Integer port, String failure) {
        return update(current, state, operation, infrastructureId, port, failure, null);
    }

    public Optional<Server> update(Server current, State state, Operation operation, String infrastructureId,
                                   Integer port, String failure, Instant lease) {
        return jdbc.query("""
                UPDATE servers SET state = ?, operation_id=CASE WHEN pending_operation IS DISTINCT FROM ?::varchar
                    AND ?::varchar IS NOT NULL THEN gen_random_uuid() ELSE operation_id END,
                    pending_operation = ?, infrastructure_id = ?, port = ?, failure = ?,
                                   expires_at = COALESCE(expires_at, ?), updated_at = now(), revision = revision + 1
                WHERE id = ? AND revision = ? RETURNING *
                """, MAP, state.name(), operation == null ? null : operation.name(),
                operation == null ? null : operation.name(), operation == null ? null : operation.name(),
                infrastructureId, port, failure, lease == null ? null : lease.atOffset(ZoneOffset.UTC), current.id(), current.revision()).stream().findFirst();
    }
}
