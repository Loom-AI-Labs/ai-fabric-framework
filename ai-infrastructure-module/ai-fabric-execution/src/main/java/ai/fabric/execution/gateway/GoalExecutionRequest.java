package ai.fabric.execution.gateway;

import java.util.Objects;

/** Trusted host request referencing durable work authority, never a public principal/assertion. */
public record GoalExecutionRequest(AIExecutionRequest<?> request, String authorityReference, boolean externalGoal) {
    public GoalExecutionRequest(AIExecutionRequest<?> request, String authorityReference) {
        this(request, authorityReference, false);
    }

    // A distinct, host-approved conversation authority; never a machine grant.
    public static final String TEAM_PREFIX = "team-assignment-";
    public boolean assignmentParent() { return !externalGoal && authorityReference.startsWith(TEAM_PREFIX); }

    public GoalExecutionRequest {
        Objects.requireNonNull(request);
        if (authorityReference == null || authorityReference.isBlank() || authorityReference.length() > 512)
            throw new IllegalArgumentException("A durable goal authority reference is required");
    }
}
