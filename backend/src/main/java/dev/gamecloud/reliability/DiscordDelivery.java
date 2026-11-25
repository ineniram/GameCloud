package dev.gamecloud.reliability;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

@Component
public class DiscordDelivery {
    @FunctionalInterface public interface Transport { int send(URI target,String body) throws Exception; }
    record Delivery(UUID id,UUID token,String kind,int attempts) {}
    static final int LIMIT=4;
    private final JdbcTemplate jdbc;
    private final WorkerCoordinator workers;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final URI destination;
    private final Transport transport;

    @org.springframework.beans.factory.annotation.Autowired
    public DiscordDelivery(JdbcTemplate jdbc, WorkerCoordinator workers, ObjectMapper json, MeterRegistry metrics,
                           @Value("${gamecloud.alert-webhook:}") String raw) {
        this(jdbc,workers,json,metrics,raw,createTransport());
    }

    DiscordDelivery(JdbcTemplate jdbc, WorkerCoordinator workers,ObjectMapper json,MeterRegistry metrics,String raw,Transport transport) {
        this.jdbc=jdbc;
        this.workers=workers;
        this.json=json;
        this.metrics=metrics;
        this.destination=raw.isBlank()?null:validated(raw);
        this.transport=transport;
    }

    static URI validated(String raw) {
        // Exact HTTPS origin and endpoint shape; never include the supplied URL in errors.
        if(!raw.matches("https://discord\\.com/api/webhooks/[0-9]{8,24}/[A-Za-z0-9_-]{20,160}"))
            throw new IllegalArgumentException("Invalid Discord webhook configuration.");
        return URI.create(raw);
    }

    private static Transport createTransport() {
        var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return (target,body)->client.send(HttpRequest.newBuilder(target).header("Content-Type","application/json")
                .timeout(Duration.ofSeconds(6)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    public boolean enabled() { return destination!=null; }

    @Scheduled(fixedDelay=12000)
    public void deliver() {
        if(!enabled()) return;
        workers.maintenance(-98713400L,this::sendOne);
    }

    private void sendOne() {
        if(jdbc.update("""
                UPDATE alert_delivery_pace SET next_at=clock_timestamp()+interval '12 seconds'
                WHERE id=1 AND next_at<=clock_timestamp()
                """)==0) return;
        jdbc.update("""
                UPDATE alert_deliveries SET state='FAILED' WHERE state='SENDING' AND attempts>=4 AND next_at<=clock_timestamp()
                """);
        jdbc.update("""
                UPDATE alert_deliveries d SET state='FAILED' FROM operational_alerts a
                WHERE a.id=d.alert_id AND d.state IN ('PENDING','SENDING')
                  AND a.opened_at<clock_timestamp()-interval '24 hours'
                """);
        UUID token=UUID.randomUUID();
        var delivery=jdbc.query("""
                WITH next AS (
                    SELECT d.alert_id,a.kind FROM alert_deliveries d JOIN operational_alerts a ON a.id=d.alert_id
                    WHERE d.state IN ('PENDING','SENDING') AND d.attempts<4 AND d.next_at<=clock_timestamp()
                    ORDER BY d.next_at LIMIT 1 FOR UPDATE OF d SKIP LOCKED
                )
                UPDATE alert_deliveries d SET state='SENDING',token=?,attempts=d.attempts+1,
                       next_at=clock_timestamp()+interval '30 seconds'
                FROM next WHERE d.alert_id=next.alert_id RETURNING d.alert_id,next.kind,d.attempts
                """,(rs,n)->new Delivery(rs.getObject(1,UUID.class),token,rs.getString(2),rs.getInt(3)),token)
                .stream().findFirst().orElse(null);
        if(delivery==null) return;
        int status=send(delivery.kind());
        String outcome=outcome(status,delivery.attempts());
        int delay=15*(1 << (delivery.attempts()-1));
        jdbc.update("""
                UPDATE alert_deliveries SET state=?,token=NULL,next_at=clock_timestamp()+make_interval(secs=>?)
                WHERE alert_id=? AND token=?
                """,outcome,delay,delivery.id(),delivery.token());
        metrics.counter("gamecloud.alert.delivery","outcome",outcome).increment();
    }

    static String outcome(int status,int attempt) {
        if(status>=200&&status<300) return "SENT";
        return attempt<LIMIT && (status==0||status==429||status>=500)?"PENDING":"FAILED";
    }

    int send(String kind) {
        try {
            String body=json.writeValueAsString(Map.of("content","GameCloud operational alert: "+kind,
                    "allowed_mentions",Map.of("parse",java.util.List.of())));
            return transport.send(destination,body);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception ex) {
            return 0;
        }
    }
}
