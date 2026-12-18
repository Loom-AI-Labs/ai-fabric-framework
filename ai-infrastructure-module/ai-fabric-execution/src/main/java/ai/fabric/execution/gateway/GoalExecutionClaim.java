package ai.fabric.execution.gateway;

import java.time.Instant;

public record GoalExecutionClaim(String invocationId, String authorityReference, String leaseOwner,
                                 Instant deadline, int attemptCount, boolean resumeRequested, boolean externalGoal) {
    public GoalExecutionClaim(String invocationId, String authorityReference, String leaseOwner,
                              Instant deadline, int attemptCount, boolean resumeRequested) {
        this(invocationId, authorityReference, leaseOwner, deadline, attemptCount, resumeRequested, false);
    }
}
