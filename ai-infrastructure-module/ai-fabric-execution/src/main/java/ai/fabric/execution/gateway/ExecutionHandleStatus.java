package ai.fabric.execution.gateway;

public enum ExecutionHandleStatus {
    QUEUED,
    RUNNING,
    YIELDED,
    WAITING_EXTERNAL,
    PAUSED,
    WAITING_FOR_INPUT,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    REJECTED,
    EXPIRED
}
