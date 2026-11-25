package dev.gamecloud.operations;

import java.util.Optional;
import java.util.regex.Pattern;

public record PlayerSnapshot(int online, int capacity) {
    private static final Pattern RCON = Pattern.compile(
            "(?m)^There are (\\d{1,4}) of a max of (\\d{1,4}) players online:");

    public PlayerSnapshot {
        if (online < 0 || capacity < 1 || online > capacity) {
            throw new IllegalArgumentException("Invalid Minecraft player counts.");
        }
    }

    public static Optional<PlayerSnapshot> fromRcon(String output) {
        var match = RCON.matcher(output);
        if (!match.find()) return Optional.empty();
        try {
            return Optional.of(new PlayerSnapshot(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2))));
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
    }
}
