package dev.gamecloud.operations;

import java.time.Duration;
import java.time.Instant;

public final class IdlePolicy {
    public static final Duration FRESH_FOR = Duration.ofSeconds(15);
    public static final int MIN_MINUTES = 1;
    public static final int MAX_MINUTES = 120;
    public static final int MAX_SUSPEND_MINUTES = 1440;

    public enum Action { STOP, TERMINATE }
    public enum Health { OFFLINE, STARTING, SHUTTING_DOWN, EMPTY, ACTIVE, UNREACHABLE, STALE, UNKNOWN }

    private IdlePolicy() {}

    public static boolean fresh(Instant observed, Instant now) {
        return observed != null && !observed.isAfter(now) && Duration.between(observed, now).compareTo(FRESH_FOR) <= 0;
    }

    public static Instant zeroSince(Integer previous, Instant lastSuccess, Instant previousZero, int failures,
                                    int online, Instant now) {
        if (online != 0) return null;
        return failures == 0 && Integer.valueOf(0).equals(previous) && previousZero != null && fresh(lastSuccess, now)
                ? previousZero : now;
    }

    public static boolean eligible(boolean enabled, Integer online, Instant lastSuccess, Instant zeroSince,
                                   int failures, Instant suspendedUntil, int minutes, Instant now) {
        return enabled && Integer.valueOf(0).equals(online) && failures == 0 && fresh(lastSuccess, now)
                && zeroSince != null && !now.isBefore(zeroSince.plus(Duration.ofMinutes(minutes)))
                && (suspendedUntil == null || !now.isBefore(suspendedUntil));
    }
}
