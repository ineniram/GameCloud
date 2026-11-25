package dev.gamecloud.infrastructure;

public class RetryableInfrastructureException extends InfrastructureException {
    public RetryableInfrastructureException(String message, Throwable cause) {
        super(message, cause);
    }
}
