package dev.gamecloud.auth;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class RequestRateFilterTest {
    @Test
    void limitsLoginAndKeepsAnIndependentInfrastructureBucket() throws Exception {
        var filter = new RequestRateFilter(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        var admitted = new AtomicInteger();
        for (int attempt = 0; attempt < 21; attempt++) {
            var response = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("POST", "/api/auth/login"), response,
                    (request, result) -> admitted.incrementAndGet());
            assertThat(response.getStatus()).isEqualTo(attempt < 20 ? 200 : 429);
        }
        assertThat(admitted.get()).isEqualTo(20);
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("POST", "/api/servers"), response,
                (request, result) -> admitted.incrementAndGet());
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(admitted.get()).isEqualTo(21);
    }
}
