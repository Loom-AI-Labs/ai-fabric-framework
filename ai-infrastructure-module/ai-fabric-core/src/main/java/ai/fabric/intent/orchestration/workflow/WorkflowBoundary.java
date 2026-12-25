package ai.fabric.intent.orchestration.workflow;

/**
 * Server-selected reason for a synchronous check, never a permit or a wire value.
 * Only existing bookkeeping hooks default to checkpoint verification. A host
 * must explicitly opt into any additional local checks and retain dispatch,
 * provider and delivery guards independently.
 */
public enum WorkflowBoundary {
    SCOPE_OPEN, START, RESUME, CONFIRMATION, RECONCILE, PLANNING_FAILURE,
    MODEL, WRITE, DELEGATE, HISTORY, DESCRIBE, HAND_BACK, COMPLETION, DECISION,
    DISPATCH, RESULT_COMMIT, ORCHESTRATION, COVERAGE, WRITE_PROOF,
    ASSIGNMENT_PENDING, ASSIGNMENT_PROFILE, ASSIGNMENT_ACTION, ASSIGNMENT_RESULT,
    LOOP, READ_ACCOUNTING, CORRECTION, ACTION_PLAN, DISPATCH_PREPARATION;

    public boolean checkpoint() {
        return switch (this) {
            case LOOP, READ_ACCOUNTING, CORRECTION, ACTION_PLAN, DISPATCH_PREPARATION -> true;
            default -> false;
        };
    }
}
