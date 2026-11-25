package dev.gamecloud.auth;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

@Component
@Order(-110)
class RequestRateFilter extends OncePerRequestFilter {
    private final Clock clock;
    private final Map<String, Integer> counts = new HashMap<>();
    private long minute = -1;

    RequestRateFilter() {
        this(Clock.systemUTC());
    }

    RequestRateFilter(Clock clock) {
        this.clock = clock;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getServletPath();
        if (path.isEmpty()) path = request.getRequestURI();
        boolean mutation = !request.getMethod().equals("GET") && !request.getMethod().equals("HEAD");
        int limit = path.equals("/api/auth/register") ? 10
                : path.equals("/api/auth/login") ? 20
                : (path.startsWith("/api/servers") || path.startsWith("/api/backups") || path.equals("/api/usage") || path.equals("/api/alerts")) ? (mutation ? 60 : 300) : 0;
        String bucket = path.startsWith("/api/auth/") ? path : mutation ? "mutations" : "reads";
        if (limit > 0 && !allow(bucket, limit)) {
            response.setHeader("Retry-After", "60");
            HttpProblems.write(response, 429, "Too many requests. Retry in a minute.");
            return;
        }
        chain.doFilter(request, response);
    }

    private synchronized boolean allow(String bucket, int limit) {
        long now = clock.instant().getEpochSecond() / 60;
        if (now != minute) {
            counts.clear();
            minute = now;
        }
        if (counts.getOrDefault(bucket, 0) >= limit) return false;
        counts.merge(bucket, 1, Integer::sum);
        return true;
    }
}
