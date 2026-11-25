package dev.gamecloud.reliability;

import java.util.UUID;

public record Work(UUID id, String kind) {
    public static final Work POLL = new Work(null, "POLL");
}
