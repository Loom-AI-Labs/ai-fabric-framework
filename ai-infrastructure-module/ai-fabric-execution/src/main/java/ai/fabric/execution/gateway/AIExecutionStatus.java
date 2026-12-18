package ai.fabric.execution.gateway;

public enum AIExecutionStatus {
    SUCCEEDED,
    YIELDED,
    WAITING_EXTERNAL,
    PAUSED,
    CONFIRMATION_REQUIRED,
    WAITING_FOR_INPUT,
    FAILED,
    DENIED,
    INVALID,
    DEADLINE_EXCEEDED,
    CANCELLED
}
