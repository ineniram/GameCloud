package dev.gamecloud.reliability;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

final class WorkerContext {
    static final ThreadLocal<WorkerContext> CURRENT = new ThreadLocal<>();
    final UUID server;
    final UUID token;
    final Connection connection;
    String retry;

    WorkerContext(UUID server, UUID token, Connection connection) {
        this.server = server;
        this.token = token;
        this.connection = connection;
    }

    void checkConnection() {
        try {
            if (!connection.isValid(2)) throw new StaleClaim();
        } catch (SQLException ex) {
            throw new StaleClaim();
        }
    }
}
