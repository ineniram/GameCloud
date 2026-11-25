package dev.gamecloud.auth;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

final class HttpProblems {
    private HttpProblems() {}

    static void write(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/problem+json");
        response.getWriter().write("{\"status\":" + status + ",\"detail\":\"" + message + "\"}");
    }
}
