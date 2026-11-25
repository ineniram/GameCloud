package dev.gamecloud.domain;

import dev.gamecloud.domain.Server.Operation;
import dev.gamecloud.domain.Server.State;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ServerStateTest {
    @Test
    void startAndRestartFollowDifferentPaths() {
        assertThat(State.CREATED.begin(Operation.START)).isEqualTo(State.PROVISIONING);
        assertThat(State.PROVISIONING.canAdvanceTo(State.STARTING)).isTrue();
        assertThat(State.PROVISIONING.canAdvanceTo(State.RUNNING)).isFalse();
        assertThat(State.STARTING.canAdvanceTo(State.RUNNING)).isTrue();
        assertThat(State.RUNNING.begin(Operation.RESTART)).isEqualTo(State.STOPPING);
        assertThat(State.STOPPING.canAdvanceTo(State.PROVISIONING)).isTrue();
    }

    @Test
    void transitionalAndDeletedStatesRejectNewOperations() {
        for (State state : new State[]{State.PROVISIONING, State.STARTING, State.STOPPING, State.DELETING, State.DELETED}) {
            for (Operation operation : Operation.values()) {
                assertThat(state.begin(operation)).isNull();
            }
        }
        assertThat(State.CREATED.begin(Operation.STOP)).isNull();
        assertThat(State.STOPPED.begin(Operation.DELETE)).isEqualTo(State.DELETING);
    }
}
