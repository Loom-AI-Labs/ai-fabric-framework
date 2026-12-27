package ai.fabric.intent.orchestration.workflow;

import java.util.List;
import java.util.Objects;

/** Trusted execution port. The host owns approval, durable command intent, routing and remote receipts. */
public interface ExternalAssignmentHost {
    enum State { PENDING, DECISION, COMPLETED, FAILED, CANCELLED, INPUT_REQUIRED }

    /** Only a correlated observation can distinguish "ran with zero results" from "did not run". */
    record FollowUp(Status status, int newResults, int revisions) {
        public enum Status { NOT_REQUESTED, NOT_RUN, UNCONFIRMED, EXECUTED }
        public FollowUp {
            Objects.requireNonNull(status);
            if (newResults < 0 || revisions < 0 || status != Status.EXECUTED && (newResults != 0 || revisions != 0))
                throw new IllegalArgumentException("Invalid follow-up counts");
        }
        public java.util.Map<String,Object> view() {
            return status == Status.EXECUTED
                ? java.util.Map.of("status",status.name(),"newResults",newResults,"revisions",revisions)
                : java.util.Map.of("status",status.name());
        }
    }

    record Receipt(String assignmentId, long revision, State state, String evidence, List<String> evidenceRefs,
                   ExternalSpecialistTurn turn, FollowUp followUp) {
        public ExternalDecision.Offer offer() { return turn == null ? null : turn.offer(); }
        public Receipt(String assignmentId, long revision, State state, String evidence, List<String> evidenceRefs,
                       ExternalSpecialistTurn turn) {
            this(assignmentId,revision,state,evidence,evidenceRefs,turn,null);
        }
        public Receipt(String assignmentId, long revision, State state, String evidence, List<String> evidenceRefs) {
            this(assignmentId, revision, state, evidence, evidenceRefs, null);
        }
        public Receipt {
            Objects.requireNonNull(state);
            evidenceRefs = List.copyOf(evidenceRefs);
            if (assignmentId == null || assignmentId.isBlank() || revision < 0 || evidence == null
                || evidence.length() > 16000 || evidenceRefs.size() > 128
                || (state == State.DECISION) != (turn != null)
                || followUp != null && (state == State.DECISION || state == State.PENDING || state == State.INPUT_REQUIRED)
                || turn != null && (!turn.evidenceRefs().equals(evidenceRefs) || !turn.evidence().equals(evidence))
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
