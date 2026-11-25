package dev.gamecloud.infrastructure;

import dev.gamecloud.domain.Server;

public interface InfrastructureProvider {
    record Observation(String infrastructureId, Integer port, boolean active, boolean ready,
                       String containerState, String health, String host) {
        public Observation(String id, Integer port, boolean active, boolean ready, String state, String health) {
            this(id, port, active, ready, state, health, port == null ? null : "127.0.0.1");
        }

        public String connectionAddress() {
            return ready && host != null && port != null ? host + ":" + port : null;
        }

        public static Observation missing() {
            return new Observation(null, null, false, false, "missing", null);
        }
    }

    default java.util.Optional<dev.gamecloud.operations.PlayerSnapshot> players(Server server, Observation observation) {
        return java.util.Optional.empty();
    }

    Observation start(Server server);
    void stop(Server server);
    void delete(Server server);
    default boolean deletionComplete(Server server) { return true; }
    Observation inspect(Server server);
    String logs(Server server, int lines);
}
