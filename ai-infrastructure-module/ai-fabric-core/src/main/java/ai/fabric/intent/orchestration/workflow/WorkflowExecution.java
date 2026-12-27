package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.action.AIActionMetaData;
import ai.fabric.intent.action.ActionContext;
import ai.fabric.intent.action.invocation.GovernedActionInvocationOutcome;
import ai.fabric.intent.orchestration.control.OrchestrationTurnGuard;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

/** Trusted host binding. Never deserialize this object from a public chat request. */
public record WorkflowExecution(BoundedWorkflowRunner.Request request, WorkflowPolicy policy,
                                WorkflowCheckpointStore checkpoints, Authority authority) {
    public WorkflowExecution {
        Objects.requireNonNull(request); Objects.requireNonNull(policy);
        Objects.requireNonNull(checkpoints); Objects.requireNonNull(authority);
    }

    /** Open around the whole host/gateway invocation, including final output binding. */
    public WorkflowModelCallScope openModelScope(Clock clock) {
        var inherited = WorkflowModelCallScope.current();
        if (inherited.isPresent()) return WorkflowModelCallScope.open(inherited.orElseThrow());
        verify(WorkflowBoundary.SCOPE_OPEN); checkpoints.verifyLease(request.workId());
        var checkpoint = new BoundedWorkflowRunner(checkpoints, clock).prepare(request, policy, authority.resumeGoal());
        if (!checkpoint.requestFingerprint().equals(request.requestFingerprint())
            || !checkpoint.authorityFingerprint().equals(request.authorityFingerprint())
            || !checkpoint.definitionFingerprint().equals(request.definitionFingerprint()))
            throw new IllegalArgumentException("WORKFLOW_REPLAY_CONFLICT");
        var allowance = new WorkflowAllowance(policy, checkpoint.deadline(), clock, checkpoint.usage(), checkpoint.goal(), (usage, kind) -> {
            verify(kind.boundary);
            checkpoints.verifyLease(request.workId());
            for (int attempt = 0; attempt < 3; attempt++) {
                var old = checkpoints.find(request.workId()).orElseThrow();
                var next = new WorkflowCheckpoint(old.workId(), old.requestFingerprint(), old.authorityFingerprint(),
                    old.definitionFingerprint(), old.deadline(), old.version() + 1, usage, old.steps(), old.state(),
                    old.message(), old.questions(), old.stopCode(), old.goal());
                if (checkpoints.compareAndSet(old, next)) return;
            }
            throw new IllegalStateException("WORKFLOW_ALLOWANCE_CHECKPOINT_CONFLICT");
        });
        return WorkflowModelCallScope.open(allowance);
    }
    @FunctionalInterface
    public interface BoundaryVerifier {
        OrchestrationTurnGuard verify(BoundedWorkflowRunner.Request request, WorkflowBoundary boundary);
    }

    public void verify(WorkflowBoundary boundary) {
        var verifier = authority.boundaryVerifier();
        if (verifier != null) verifier.verify(request, boundary);
        else if (boundary.checkpoint()) authority.verifyCheckpointAndGetGuard(request);
        else authority.verify(request);
    }

    public OrchestrationTurnGuard verifyAndGetGuard(WorkflowBoundary boundary) {
        var verifier = authority.boundaryVerifier();
        if (verifier != null) return verifier.verify(request, boundary);
        return boundary.checkpoint() ? authority.verifyCheckpointAndGetGuard(request) : authority.verifyAndGetGuard(request);
    }

    public interface Authority {
        /** Explicit active-request host; durable goal hosts keep scheduler-owned continuation. */
        default boolean continueWithinRequest() { return false; }
        /** Approved public result projection; never raw receiver output or execution credentials. */
        default Map<String, Object> responseData(WorkflowCheckpoint checkpoint) { return Map.of(); }
        /** Normal conversational confirmation remains in the existing pending-action lifecycle. */
        default boolean conversationalConfirmation() { return false; }
        /** Set only following an authenticated goal Resume control; never from model input. */
        default boolean resumeGoal() { return false; }
        /** True only while this durable goal has a verified, pending external delegation. */
        default ExternalAssignmentHost externalAssignments() { return null; }
        default ExternalReview review(WorkflowCheckpoint checkpoint) {
            var host = externalAssignments();
            return host == null ? null : host.review(checkpoint);
        }
        default boolean externalWaitingAllowed() { return false; }
        /** Current verified directive revision/references; never a new authority grant or replacement root input. */
        default Map<String, Object> directiveContext() { return Map.of(); }
        /** Published guidance for a directly invoked external profile, never a caller or observation field. */
        default String externalManagerGuidance() { return null; }
        /** A direct worker decision from authenticated host state, never from user text. */
        default ExternalSpecialistTurn directSpecialistTurn() { return null; }
        /** Set only after the normal pending-proposal lifecycle has accepted the caller's confirmation. */
        default boolean resumeConfirmedReceipt() { return false; }
        void verify(BoundedWorkflowRunner.Request request);
        /** Optional, explicit opt-in. Legacy hosts keep their exact synchronous callback. */
        default BoundaryVerifier boundaryVerifier() { return null; }
        /** Return only the exact turn guard synchronously checked by this verification, never a cached decision. */
        default OrchestrationTurnGuard verifyAndGetGuard(BoundedWorkflowRunner.Request request) {
            verify(request);
            return null;
        }
        /**
         * Only for internal workflow bookkeeping, never an admission to spend or execute.
         * A host may verify its current bounded lease, owner, budget and cancellation fence
         * locally. Return only the guard checked now; that guard must independently authorize
         * dispatch. Hosts without such a fence keep the ordinary live verification.
         */
        default OrchestrationTurnGuard verifyCheckpointAndGetGuard(BoundedWorkflowRunner.Request request) {
            return verifyAndGetGuard(request);
        }
        String fingerprint(Map<String, Object> parameters);
        BoundedWorkflowRunner.Outcome reconcile(WorkflowCheckpoint.Step step);
        /** Validate an explicitly declared execution outcome using trusted receipts only. */
        default BoundedWorkflowRunner.CompletionFinding validateCompletion(WorkflowCheckpoint checkpoint) { return null; }
        default List<WorkflowDelegationProfile> delegatedProfiles() { return List.of(); }
        default Optional<ConversationTeam> conversationTeam() { return Optional.empty(); }
        /** Optional trusted starting assignment. A hint is not an access grant. */
        default Optional<WorkflowContinuity> continuity() { return Optional.empty(); }
        default Optional<WorkflowDelegation> initialDelegation() { return Optional.empty(); }
        /** Called only after root completion, under the original conversation owner fence. */
        default void reviewed(WorkflowCheckpoint checkpoint) {}
        /** Manager receives only explicitly approved shared evidence; sibling observations stay isolated. */
        default Map<String, Object> managerEvidence(WorkflowCheckpoint.Step step) { return Map.of(); }
        /** This may further narrow but must never widen the prepared action evidence. */
        default Map<String, Object> memoryEvidence(WorkflowCheckpoint.Step step) { return step.observation(); }
        default String requestRevision() { return "0"; }
        default void verifyDelegation(WorkflowDelegation delegation) { throw new SecurityException("WORKFLOW_DELEGATION_DENIED"); }
        /** Enforce delegated task/path/source scope on the actual proposed action, not just the root grant. */
        default void verifyDelegatedAction(WorkflowDelegation delegation, String action, Map<String, Object> parameters) {
            throw new SecurityException("WORKFLOW_DELEGATED_ACTION_DENIED");
        }
        default BoundedWorkflowRunner.CompletionFinding validateDelegatedCompletion(WorkflowCheckpoint checkpoint,
            WorkflowDelegation delegation) { return null; }
        /** Apply the existing approved action evidence/secret projection, not raw transport output. */
        Map<String, Object> observation(AIActionMetaData metadata, ActionContext context, GovernedActionInvocationOutcome outcome);
        /** Typed application findings only; never classify error prose or user intent. */
        default boolean hasCorrectableValidationFindings(AIActionMetaData metadata, ActionContext context,
            GovernedActionInvocationOutcome outcome) { return false; }
        /** Receiver-proven noncommitted validation failure, not a transport or permission error. */
        default boolean isCorrectableNoncommittedFailure(AIActionMetaData metadata, ActionContext context,
            GovernedActionInvocationOutcome outcome) { return false; }
    }
}
