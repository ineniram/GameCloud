package dev.gamecloud.reliability;

public class StaleClaim extends RuntimeException {
    public StaleClaim() {
        super("Worker ownership was lost.");
    }
}
