package ai.fabric.intent.orchestration.workflow;

import java.util.Objects;

/** Execution options from a verified team definition, never planner input. */
public record WorkflowTeamPolicy(boolean managed, int continuityMinutes, Discovery discovery, boolean workingMemory) {
    public enum Discovery { AUTOMATIC, FULL }

    public WorkflowTeamPolicy {
        Objects.requireNonNull(discovery);
        if (continuityMinutes < 0 || continuityMinutes > 60)
            throw new IllegalArgumentException("Invalid specialist continuity window");
    }

    public static WorkflowTeamPolicy disabled() {
        return new WorkflowTeamPolicy(false, 0, Discovery.FULL, false);
    }
}
