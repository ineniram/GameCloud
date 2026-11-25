package dev.gamecloud.reliability;

import dev.gamecloud.domain.Server;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class ClaimStore {
    public record Claim(UUID server, UUID worker, UUID token, int attempts, boolean abandoned) {}
    public record Entry(UUID id, String kind, String status, Instant startedAt, Instant finishedAt,
                        int retries, int recoveries, String failureCategory, Instant retryAt) {}

    private final JdbcTemplate jdbc;

    public ClaimStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Work work(UUID server) {
        return jdbc.query("""
                SELECT id, kind FROM (
                  SELECT operation_id id, pending_operation kind, 0 priority FROM servers
                    WHERE id=? AND pending_operation IS NOT NULL AND operation_id IS NOT NULL
                  UNION ALL SELECT id,'BACKUP',1 FROM world_backups WHERE server_id=? AND state IN ('QUEUED','CREATING')
                  UNION ALL SELECT id,'RESTORE',2 FROM world_restores r WHERE server_id=? AND state IN ('QUEUED','APPLYING')
                    AND EXISTS (SELECT 1 FROM servers s WHERE s.id=r.server_id AND s.hosting='LOCAL')
                ) tasks ORDER BY priority LIMIT 1
                """, (rs, n) -> new Work(rs.getObject("id", UUID.class), rs.getString("kind")), server, server, server)
                .stream().findFirst().orElse(Work.POLL);
    }

    public Optional<Claim> claim(UUID server, UUID worker, Work work, int seconds, boolean urgent) {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH previous AS (
                    SELECT token, expires_at FROM worker_claims WHERE server_id=?
                )
                INSERT INTO worker_claims(server_id,worker_id,token,operation_id,expires_at)
                VALUES (?,?,?,?,clock_timestamp()+make_interval(secs=>?))
                ON CONFLICT(server_id) DO UPDATE SET worker_id=excluded.worker_id,token=excluded.token,
                    operation_id=excluded.operation_id,expires_at=excluded.expires_at,
                    attempts=CASE WHEN worker_claims.operation_id IS DISTINCT FROM excluded.operation_id
                                  THEN 0 ELSE worker_claims.attempts END
                WHERE (worker_claims.token IS NULL OR worker_claims.expires_at<=clock_timestamp())
                  AND (? OR worker_claims.operation_id IS DISTINCT FROM excluded.operation_id
                       OR worker_claims.next_at IS NULL OR worker_claims.next_at<=clock_timestamp())
                RETURNING attempts, EXISTS (SELECT 1 FROM previous WHERE token IS NOT NULL) AS abandoned
                """, (rs,n) -> new Claim(server, worker, token, rs.getInt(1), rs.getBoolean(2)),
                server, server, worker, token, work.id(), seconds, urgent).stream().findFirst();
    }

    public boolean renew(Claim claim, int seconds) {
        return jdbc.update("""
                UPDATE worker_claims SET expires_at=clock_timestamp()+make_interval(secs=>?)
                WHERE server_id=? AND token=? AND expires_at>clock_timestamp()
                """, seconds, claim.server(), claim.token()) == 1;
    }

    void guard(UUID server, UUID token, boolean lock) {
        boolean current = jdbc.query("SELECT token FROM worker_claims WHERE server_id=? AND token=? "
                + "AND expires_at>clock_timestamp()" + (lock ? " FOR UPDATE" : ""),
                (rs,n) -> rs.getObject(1, UUID.class), server, token).size() == 1;
        if (!current) throw new StaleClaim();
    }

    public boolean finish(Claim claim, int retries, int delay) {
        return jdbc.update("""
                UPDATE worker_claims SET token=NULL, expires_at=NULL, attempts=?,
                    next_at=clock_timestamp()+make_interval(secs=>?)
                WHERE server_id=? AND token=? AND expires_at>clock_timestamp()
                """, retries, delay, claim.server(), claim.token()) == 1;
    }

    public void open(Server server, Work work, Claim claim) {
        if (work.id() == null || server.ownerId() == null) return;
        jdbc.update("""
                INSERT INTO operation_history(id,server_id,owner_id,kind,status,worker_id,recoveries)
                VALUES (?,?,?,?,'RUNNING',?,?)
                ON CONFLICT(id) DO UPDATE SET worker_id=excluded.worker_id,status='RUNNING',
                    recoveries=operation_history.recoveries+excluded.recoveries,retry_at=NULL
                    WHERE operation_history.finished_at IS NULL
                """, work.id(), server.id(), server.ownerId(), work.kind(), claim.worker(), claim.abandoned() ? 1 : 0);
    }

    public void record(Work work, String status, int retries, String category, int delay) {
        if (work.id() == null) return;
        jdbc.update("""
                UPDATE operation_history SET status=?, retries=?,failure_category=?,
                    finished_at=CASE WHEN ? IN ('SUCCEEDED','FAILED','CANCELLED') THEN clock_timestamp() ELSE NULL END,
                    retry_at=CASE WHEN ?>0 THEN clock_timestamp()+make_interval(secs=>?) ELSE NULL END
                WHERE id=? AND finished_at IS NULL
                """, status,retries,category,status,delay,delay,work.id());
    }

    public String outcome(Work work, Server server) {
        if ("BACKUP".equals(work.kind()) || "RESTORE".equals(work.kind())) {
            String table = "BACKUP".equals(work.kind()) ? "world_backups" : "world_restores";
            return jdbc.query("SELECT state FROM " + table + " WHERE id=?", (rs,n) -> rs.getString(1), work.id())
                    .stream().findFirst().map(state -> switch (state) {
                        case "READY" -> "SUCCEEDED";
                        case "FAILED" -> "FAILED";
                        default -> "CANCELLED";
                    }).orElse("CANCELLED");
        }
        if (server.state() == Server.State.FAILED) return "FAILED";
        if (server.pendingOperation() != null) return "CANCELLED";
        if ("HIBERNATE".equals(work.kind()) && server.state() == Server.State.RUNNING) return "CANCELLED";
        return "SUCCEEDED";
    }

    public List<Entry> history(UUID owner, UUID server) {
        return jdbc.query("""
                SELECT * FROM operation_history WHERE owner_id=? AND server_id=? ORDER BY started_at DESC LIMIT 100
                """, (rs,n) -> new Entry(rs.getObject("id", UUID.class), rs.getString("kind"),rs.getString("status"),
                time(rs.getObject("started_at",OffsetDateTime.class)),time(rs.getObject("finished_at",OffsetDateTime.class)),
                rs.getInt("retries"),rs.getInt("recoveries"),rs.getString("failure_category"),
                time(rs.getObject("retry_at",OffsetDateTime.class))),owner,server);
    }

    public void heartbeat(UUID worker) {
        jdbc.update("""
                INSERT INTO worker_nodes VALUES (?,clock_timestamp())
                ON CONFLICT(id) DO UPDATE SET heartbeat_at=excluded.heartbeat_at
                """, worker);
        jdbc.update("DELETE FROM worker_nodes WHERE heartbeat_at < clock_timestamp()-interval '1 day'");
    }

    public long recentWorkers() { return count("SELECT count(*) FROM worker_nodes WHERE heartbeat_at > clock_timestamp()-interval '30 seconds'"); }
    public long active() { return count("SELECT count(*) FROM worker_claims WHERE expires_at>clock_timestamp() AND operation_id IS NOT NULL"); }
    public long pending() { return count("""
            SELECT (SELECT count(*) FROM servers WHERE pending_operation IS NOT NULL)
                +(SELECT count(*) FROM world_backups WHERE state IN ('QUEUED','CREATING'))
                +(SELECT count(*) FROM world_restores WHERE state IN ('QUEUED','APPLYING'))
            """); }
    public long running() { return count("SELECT count(*) FROM servers WHERE state='RUNNING'"); }

    private long count(String query) { return jdbc.queryForObject(query, Long.class); }
    private static Instant time(OffsetDateTime date) { return date == null ? null : date.toInstant(); }
}
