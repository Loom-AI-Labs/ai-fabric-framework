package ai.fabric.execution.state;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Optimistic durable-state boundary for asynchronous specialist jobs.
 */
public interface DurableExecutionRepository {
    default boolean supportsExternalGoals() { return false; }

    /**
     * Lock the execution first and commit the transition and host writes together.
     * A null transition result aborts the transaction. Never hold this lock over inference.
     */
    default Optional<DurableExecutionRecord> commitExternal(String invocationId,
        UnaryOperator<DurableExecutionRecord> transition) {
        throw new UnsupportedOperationException("DURABLE_EXTERNAL_TRANSACTION_UNAVAILABLE");
    }

    /** Pending post-commit host notifications, including terminal records. */
    default java.util.List<DurableExecutionRecord> findGoalNotifications(java.time.Instant now, int limit) { return java.util.List.of(); }

    DurableExecutionRecord create(DurableExecutionRecord record);

    Optional<DurableExecutionRecord> findById(String invocationId);

    Optional<DurableExecutionRecord> findByIdempotencyFingerprint(
        String idempotencyFingerprint
    );

    boolean compareAndSet(
        DurableExecutionRecord expected,
        DurableExecutionRecord updated
    );

    List<DurableExecutionRecord> findRecoverable(Instant now, int limit);

    List<DurableExecutionRecord> findTerminalCompletedBefore(
        Instant cutoff,
        int limit
    );

    boolean delete(DurableExecutionRecord expected);

    final class DuplicateExecutionException extends RuntimeException {
        public DuplicateExecutionException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
