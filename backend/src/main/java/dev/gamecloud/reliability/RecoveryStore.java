package dev.gamecloud.reliability;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

@Repository
public class RecoveryStore {
    public record Policy(boolean enabled, int maxAttempts, int attempts, boolean candidate, int failures,
                         Instant nextAt, Instant lastAttemptAt, UUID lastBackupId) {}

    private final JdbcTemplate jdbc;

    RecoveryStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Policy get(UUID server) {
        return jdbc.query("SELECT * FROM recovery_policy WHERE server_id=?", (rs,n) ->
                new Policy(rs.getBoolean("enabled"),rs.getInt("max_attempts"),rs.getInt("attempts"),
                        rs.getBoolean("candidate"),rs.getInt("consecutive_failures"), date(rs.getObject("next_at",OffsetDateTime.class)),
                        date(rs.getObject("last_attempt_at",OffsetDateTime.class)),rs.getObject("last_backup_id",UUID.class)),
                server).stream().findFirst().orElse(new Policy(false,2,0,false,0,null,null,null));
    }

    public void configure(UUID server, boolean enabled, int max) {
        jdbc.update("""
                INSERT INTO recovery_policy(server_id,enabled,max_attempts) VALUES (?,?,?)
                ON CONFLICT(server_id) DO UPDATE SET enabled=excluded.enabled,max_attempts=excluded.max_attempts
                """,server,enabled,max);
    }

    public void unhealthy(UUID server) {
        jdbc.update("""
                INSERT INTO recovery_policy(server_id,consecutive_failures) VALUES (?,1)
                ON CONFLICT(server_id) DO UPDATE SET consecutive_failures=recovery_policy.consecutive_failures+1
                """,server);
    }

    public void healthy(UUID server) {
        jdbc.update("UPDATE recovery_policy SET consecutive_failures=0 WHERE server_id=? AND consecutive_failures<>0",server);
    }

    public void candidate(UUID server) {
        jdbc.update("""
                INSERT INTO recovery_policy(server_id,candidate,next_at) VALUES (?,true,clock_timestamp())
                ON CONFLICT(server_id) DO UPDATE SET candidate=true,next_at=clock_timestamp()
                """,server);
    }

    public void started(UUID server, UUID backup) {
        jdbc.update("""
                UPDATE recovery_policy SET attempts=attempts+1,candidate=false,last_attempt_at=clock_timestamp(),
                    last_backup_id=?, next_at=NULL,consecutive_failures=0 WHERE server_id=?
                """,backup,server);
    }

    public void failed(UUID server, int delay) {
        jdbc.update("""
                UPDATE recovery_policy SET candidate=true,next_at=clock_timestamp()+make_interval(secs=>?) WHERE server_id=?
                """,delay,server);
    }

    public void resolved(UUID server) {
        jdbc.update("""
                UPDATE recovery_policy SET candidate=false,next_at=NULL,
                 consecutive_failures=0 WHERE server_id=?
                """,server);
    }

    public void stable(UUID server) {
        jdbc.update("""
                UPDATE recovery_policy r SET attempts=0 WHERE server_id=? AND attempts>0 AND NOT candidate
                  AND EXISTS(SELECT 1 FROM server_activity a WHERE a.server_id=r.server_id
                  AND a.ready_since<clock_timestamp()-interval '10 minutes')
                """,server);
    }

    private static Instant date(OffsetDateTime date) { return date==null?null:date.toInstant(); }
}
