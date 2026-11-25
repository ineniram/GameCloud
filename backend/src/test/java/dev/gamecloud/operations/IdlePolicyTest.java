package dev.gamecloud.operations;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class IdlePolicyTest {
    private final Instant now = Instant.parse("2026-11-24T00:02:00Z");
    private final Instant idle = now.minusSeconds(60);

    @Test
    void initialEmptySampleStartsCountdownAndReturningPlayerResetsIt() {
        assertThat(IdlePolicy.zeroSince(null, null, null, 0, 0, now)).isEqualTo(now);
        assertThat(IdlePolicy.zeroSince(0, now.minusSeconds(3), idle, 0, 0, now)).isEqualTo(idle);
        assertThat(IdlePolicy.zeroSince(0, now.minusSeconds(3), idle, 0, 1, now)).isNull();
        assertThat(IdlePolicy.zeroSince(1, now.minusSeconds(3), null, 0, 0, now)).isEqualTo(now);
    }

    @Test
    void staleOrFailedObservationsCannotCarryIdleTimeAcrossARestartOrOutage() {
        assertThat(IdlePolicy.zeroSince(0, now.minusSeconds(16), idle, 0, 0, now)).isEqualTo(now);
        assertThat(IdlePolicy.zeroSince(0, now.minusSeconds(1), idle, 1, 0, now)).isEqualTo(now);
        assertThat(IdlePolicy.zeroSince(0, now.minusSeconds(10), idle, 0, 0, now)).isEqualTo(idle);
        assertThat(IdlePolicy.eligible(true, 0, now.minusSeconds(16), idle, 0, null, 1, now)).isFalse();
        assertThat(IdlePolicy.eligible(true, 0, now, idle, 1, null, 1, now)).isFalse();
    }

    @Test
    void requiresFreshZeroCountElapsedDeadlineAndUnsuspendedPolicy() {
        assertThat(IdlePolicy.eligible(true, 0, now, idle, 0, null, 1, now)).isTrue();
        assertThat(IdlePolicy.eligible(true, 0, now, idle.plusMillis(1), 0, null, 1, now)).isFalse();
        assertThat(IdlePolicy.eligible(true, 0, now, idle, 0, now.plusSeconds(10), 1, now)).isFalse();
        assertThat(IdlePolicy.eligible(false, 0, now, idle, 0, null, 1, now)).isFalse();
    }

    @Test
    void parsesOnlyValidMinecraftRconCounts() {
        assertThat(PlayerSnapshot.fromRcon("There are 0 of a max of 4 players online:")).contains(new PlayerSnapshot(0, 4));
        assertThat(PlayerSnapshot.fromRcon("There are 1 of a max of 4 players online: player")).contains(new PlayerSnapshot(1, 4));
        assertThat(PlayerSnapshot.fromRcon("There are 5 of a max of 4 players online:")).isEmpty();
        assertThat(PlayerSnapshot.fromRcon("Connection refused")).isEmpty();
    }
}
