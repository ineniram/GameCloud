package dev.gamecloud.reliability;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class DiscordDeliveryTest {
    private static final String DUMMY="https://discord.com/api/webhooks/123456789/abcdefghijklmnopqrstuvwxyz";

    @Test void usesSanitizedEventAndMockTransportWithBoundedRetryClassification() {
        var sent=new AtomicReference<String>();
        var delivery=new DiscordDelivery(mock(JdbcTemplate.class),mock(WorkerCoordinator.class),
                new ObjectMapper(),new SimpleMeterRegistry(),DUMMY,(target,body)->{
            assertThat(target).isEqualTo(URI.create(DUMMY));
            sent.set(body);
            return 429;
        });
        assertThat(delivery.send("RECOVERY_FAILED")).isEqualTo(429);
        assertThat(sent.get()).contains("RECOVERY_FAILED","allowed_mentions").doesNotContain(DUMMY);
        assertThat(DiscordDelivery.outcome(429,1)).isEqualTo("PENDING");
        assertThat(DiscordDelivery.outcome(503,4)).isEqualTo("FAILED");
        assertThat(DiscordDelivery.outcome(302,1)).isEqualTo("FAILED");
        assertThat(DiscordDelivery.outcome(204,2)).isEqualTo("SENT");
    }

    @Test void rejectsAlternativeHostsAndEmbeddedCredentials() {
        for(String bad:new String[]{
                "http://discord.com/api/webhooks/123456789/abcdefghijklmnopqrstuvwxyz",
                "https://discord.com@127.0.0.1/api/webhooks/123456789/abcdefghijklmnopqrstuvwxyz",
                "https://discord.com.evil.example/api/webhooks/123456789/abcdefghijklmnopqrstuvwxyz",
                DUMMY+"?url=http://localhost"}) {
            assertThatThrownBy(()->DiscordDelivery.validated(bad))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid Discord webhook configuration.");
        }
    }
}
