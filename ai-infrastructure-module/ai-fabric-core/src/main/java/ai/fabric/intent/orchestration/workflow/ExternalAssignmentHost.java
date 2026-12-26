package ai.fabric.intent.orchestration.workflow;

import java.util.List;
import java.util.Objects;

/** Trusted execution port. The host owns approval, durable command intent, routing and remote receipts. */
public interface ExternalAssignmentHost {
    enum State { PENDING, DECISION, COMPLETED, FAILED, CANCELLED, INPUT_REQUIRED }

    record Receipt(String assignmentId, long revision, State state, String evidence, List<String> evidenceRefs,
                   ExternalDecision.Offer offer) {
        public Receipt(String assignmentId, long revision, State state, String evidence, List<String> evidenceRefs) {
            this(assignmentId, revision, state, evidence, evidenceRefs, null);
        }
        public Receipt {
            Objects.requireNonNull(state);
            evidenceRefs = List.copyOf(evidenceRefs);
            if (assignmentId == null || assignmentId.isBlank() || revision < 0 || evidence == null
                || evidence.length() > 16000 || evidenceRefs.size() > 128
                || offer != null && (state != State.DECISION || evidenceRefs.isEmpty())
                || evidenceRefs.stream().anyMatch(r -> r == null || r.isBlank() || r.length() > 256))
                throw new IllegalArgumentException("Invalid external assignment receipt");
        }
    }

    boolean eligible(WorkflowDelegationProfile profile);

    /** Null is a fixed review. Empty candidates require an explicit, confirmed empty review. */
    default ExternalReview review(WorkflowCheckpoint checkpoint) { return null; }

    /** Idempotent per assignment: start once or return the latest verified observation. */
    Receipt advance(WorkflowGoalProgress.Delegation assignment);

    /** Compare the observed revision atomically before sending a follow-up. Never restart a job here. */
    Receipt steer(WorkflowGoalProgress.Delegation assignment, Receipt observed, String instruction, List<String> evidenceRefs);

    /** Do not translate a typed command into the legacy free-text protocol. */
    default Receipt steer(WorkflowGoalProgress.Delegation assignment, Receipt observed, ExternalDecision choice) {
        throw new SecurityException("WORKFLOW_EXTERNAL_DECISION_UNAVAILABLE");
    }
}
