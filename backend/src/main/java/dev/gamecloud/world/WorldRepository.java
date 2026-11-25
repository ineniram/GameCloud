package dev.gamecloud.world;

import dev.gamecloud.domain.Server;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class WorldRepository {
    private static final RowMapper<WorldBackup> BACKUP = (rs, row) -> new WorldBackup(
            rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class), rs.getObject("server_id", UUID.class),
            rs.getString("minecraft_version"), Server.Hosting.valueOf(rs.getString("hosting")),
            rs.getString("object_key"), WorldBackup.Kind.valueOf(rs.getString("kind")),
            WorldBackup.State.valueOf(rs.getString("state")), rs.getObject("trigger_revision", Long.class),
            instant(rs, "created_at"), instant(rs, "updated_at"), rs.getLong("size_bytes"), rs.getLong("raw_bytes"),
            rs.getString("checksum"), rs.getString("failure"));
    private static final RowMapper<WorldRestore> RESTORE = (rs, row) -> new WorldRestore(
            rs.getObject("id", UUID.class), rs.getObject("server_id", UUID.class), rs.getObject("backup_id", UUID.class),
            rs.getBoolean("replace_world"), WorldRestore.State.valueOf(rs.getString("state")),
            rs.getString("failure"), instant(rs, "updated_at"));

    public record Usage(long bytes, int count) {}
    public record Schedule(Integer minutes, Instant next, Instant prepared) {}

    private final JdbcTemplate jdbc;

    public WorldRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<WorldBackup> list(UUID owner) {
        return jdbc.query("""
                SELECT * FROM world_backups WHERE owner_id = ? AND state <> 'DELETED'
                ORDER BY created_at DESC, id
                """, BACKUP, owner);
    }

    Optional<WorldBackup> find(UUID id, UUID owner, boolean lock) {
        return jdbc.query("SELECT * FROM world_backups WHERE id = ? AND owner_id = ?" + (lock ? " FOR UPDATE" : ""),
                BACKUP, id, owner).stream().findFirst();
    }

    Optional<WorldBackup> pending(UUID server) {
        return jdbc.query("""
                SELECT * FROM world_backups WHERE server_id = ? AND state IN ('QUEUED','CREATING')
                """, BACKUP, server).stream().findFirst();
    }

    Optional<WorldBackup> shutdown(UUID server, long trigger) {
        return jdbc.query("""
                SELECT * FROM world_backups WHERE server_id = ? AND trigger_revision = ? AND kind = 'SHUTDOWN'
                """, BACKUP, server, trigger).stream().findFirst();
    }

    Optional<WorldBackup> latestShutdown(UUID server) {
        return jdbc.query("""
                SELECT * FROM world_backups WHERE server_id = ? AND kind = 'SHUTDOWN' AND state = 'READY'
                ORDER BY created_at DESC LIMIT 1
                """, BACKUP, server).stream().findFirst();
    }

    Optional<WorldBackup> latestReady(UUID server) {
        return jdbc.query("""
                SELECT * FROM world_backups WHERE server_id = ? AND state = 'READY'
                ORDER BY created_at DESC LIMIT 1
                """, BACKUP, server).stream().findFirst();
    }

    Usage usage(UUID owner, long pendingReservation) {
        return jdbc.queryForObject("""
                SELECT COALESCE(sum(CASE WHEN state IN ('QUEUED','CREATING') THEN ? ELSE size_bytes END), 0), count(*)
                FROM world_backups WHERE owner_id = ? AND state IN ('QUEUED','CREATING','READY','DELETING')
                """, (rs, row) -> new Usage(rs.getLong(1), rs.getInt(2)), pendingReservation, owner);
    }

    WorldBackup insert(Server server, WorldBackup.Kind kind, Long trigger) {
        var id = UUID.randomUUID();
        return jdbc.queryForObject("""
                INSERT INTO world_backups
                  (id, owner_id, server_id, minecraft_version, hosting, object_key, kind, state, trigger_revision)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?) RETURNING *
                """, BACKUP, id, server.ownerId(), server.id(), server.version(), server.hosting().name(),
                "worlds/" + server.ownerId() + "/" + id + ".tar.gz", kind.name(), trigger);
    }

    WorldBackup change(WorldBackup backup, WorldBackup.State state, WorldArchive.Integrity integrity, String failure) {
        return jdbc.queryForObject("""
                UPDATE world_backups SET state = ?, size_bytes = ?, raw_bytes = ?, checksum = ?, failure = ?, updated_at = now()
                WHERE id = ? RETURNING *
                """, BACKUP, state.name(), integrity == null ? backup.sizeBytes() : integrity.sizeBytes(),
                integrity == null ? backup.rawBytes() : integrity.rawBytes(),
                integrity == null ? backup.checksum() : integrity.sha256(), failure, backup.id());
    }

    List<WorldBackup> cleanup(Instant threshold) {
        return jdbc.query("""
                SELECT * FROM world_backups b WHERE (b.state = 'DELETING'
                    OR (b.state IN ('READY','FAILED') AND b.created_at < ?))
                  AND NOT EXISTS (SELECT 1 FROM world_restores r WHERE r.backup_id = b.id AND r.state IN ('QUEUED','APPLYING'))
                ORDER BY b.created_at LIMIT 40
                """, BACKUP, offset(threshold));
    }

    boolean ownsObject(String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM world_backups WHERE object_key = ? AND state NOT IN ('FAILED','DELETED'))
                """, Boolean.class, key));
    }

    boolean referenced(UUID backup) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM world_restores WHERE backup_id = ? AND state IN ('QUEUED','APPLYING'))
                """, Boolean.class, backup));
    }

    Optional<WorldRestore> restore(UUID server) {
        return jdbc.query("SELECT * FROM world_restores WHERE server_id = ?", RESTORE, server).stream().findFirst();
    }

    WorldRestore queueRestore(UUID server, UUID backup, boolean replace) {
        return jdbc.queryForObject("""
                INSERT INTO world_restores (id, server_id, backup_id, replace_world, state)
                VALUES (?, ?, ?, ?, 'QUEUED') ON CONFLICT (server_id) DO UPDATE
                SET id = excluded.id, backup_id = excluded.backup_id, replace_world = excluded.replace_world,
                    state = 'QUEUED', failure = NULL, updated_at = now() RETURNING *
                """, RESTORE, UUID.randomUUID(), server, backup, replace);
    }

    void changeRestore(WorldRestore restore, WorldRestore.State state, String failure) {
        jdbc.update("UPDATE world_restores SET state = ?, failure = ?, updated_at = now() WHERE id = ?",
                state.name(), failure, restore.id());
    }

    Schedule schedule(UUID server) {
        return jdbc.query("SELECT * FROM world_settings WHERE server_id = ?", (rs, row) -> new Schedule(
                rs.getObject("interval_minutes", Integer.class), instant(rs, "next_backup_at"), instant(rs, "prepared_at")),
                server).stream().findFirst().orElse(new Schedule(10, null, null));
    }

    void schedule(UUID server, Integer interval, Instant next) {
        jdbc.update("""
                INSERT INTO world_settings (server_id, interval_minutes, next_backup_at) VALUES (?, ?, ?)
                ON CONFLICT (server_id) DO UPDATE SET interval_minutes = excluded.interval_minutes,
                                                      next_backup_at = excluded.next_backup_at
                """, server, interval, offset(next));
    }

    void prepared(UUID server, Instant starting) {
        jdbc.update("""
                INSERT INTO world_settings (server_id, interval_minutes, prepared_at) VALUES (?, 10, ?)
                ON CONFLICT (server_id) DO UPDATE SET prepared_at = excluded.prepared_at
                """, server, offset(starting));
    }

    private static OffsetDateTime offset(Instant value) {
        return value == null ? null : value.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
