package ai.fabric.execution.gateway;

import java.util.function.Function;

/** Restores fresh application authority and canonical conversation state on each durable claim. */
public interface DurableGoalExecutionHost {
    /** Opt in only for an authenticated conversation with a protected, message-bound assignment grant. */
    default boolean acceptsAssignments(GoalExecutionRequest request) { return false; }
    /** Validate authority and return persistable input without credentials or a process-local snapshot. */
    AIExecutionRequest<?> prepareSubmission(GoalExecutionRequest request);
    /** Bind verified current authority around execute.apply(restoredRequest), then release host resources. */
    AIExecutionResult<?> executeSegment(GoalExecutionClaim claim, AIExecutionRequest<?> persistedRequest,
        Function<AIExecutionRequest<?>, AIExecutionResult<?>> execute);
    /**
     * External goals only, in the fenced JDBC transaction with the execution row locked.
     * Recheck current grant and job state, persist consumed cursor and intents using the same
     * DataSource. No remote calls. Return true ONLY for a WAITING_EXTERNAL result with a due
     * wake. Throw SecurityException to veto a revoked grant. Do not depend on segment locals.
     */
    default boolean beforeExternalCommit(GoalExecutionClaim claim, AIExecutionResult<?> result) {
        throw new SecurityException("DURABLE_EXTERNAL_COMMIT_UNAVAILABLE");
    }
    /** Post-commit, at-least-once notification. Canonical finalization must be idempotent by invocation ID. */
    default void executionUpdated(ExecutionSnapshot snapshot, String authorityReference) {}
}
