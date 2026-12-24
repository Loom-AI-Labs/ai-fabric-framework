package ai.fabric.intent.orchestration.workflow;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Protected application state; never a public result or authorization grant. */
public record WorkflowCheckpoint(String workId, String requestFingerprint, String authorityFingerprint,
                                 String definitionFingerprint, Instant deadline, long version,
                                 WorkflowAllowance.Usage usage, List<Step> steps, State state,
                                 String message, List<String> questions, String stopCode, WorkflowGoalProgress goal) {
    public WorkflowCheckpoint(String workId, String requestFingerprint, String authorityFingerprint,
        String definitionFingerprint, Instant deadline, long version, WorkflowAllowance.Usage usage,
        List<Step> steps, State state, String message, List<String> questions, String stopCode) {
        this(workId, requestFingerprint, authorityFingerprint, definitionFingerprint, deadline, version, usage,
            steps, state, message, questions, stopCode, null);
    }
    /** Assignment entries are journalled before any child action. Quick edit needs no goal scheduler. */
    public WorkflowGoalProgress.Delegation activeDelegation() {
        if (goal != null && goal.activeDelegation() != null) return goal.activeDelegation();
        for (var step : steps.reversed()) {
            if (step.assignment()) {
                if (step.effect() != Effect.DISPATCHING) return null;
                var p = step.parameters();
                var task = new WorkflowDelegation(step.action().substring("profile:".length()),
                    (String) p.get("task"), references(p.get("workReferences")), references(p.get("sourceReferences")));
                return new WorkflowGoalProgress.Delegation(step.operationId(), task, step.parameterFingerprint());
            }
        }
        return null;
    }

    private static List<String> references(Object refs) {
        return ((List<?>) refs).stream().map(String.class::cast).toList();
    }

    public WorkflowCheckpoint withSteps(List<Step> visible) {
        return new WorkflowCheckpoint(workId, requestFingerprint, authorityFingerprint, definitionFingerprint,
            deadline, version, usage, visible, state, message, questions, stopCode, goal);
    }

    public enum State { RUNNING, YIELDED, WAITING_EXTERNAL, PAUSED, COMPLETE, NEEDS_INPUT, UNSUPPORTED, CONFIRMATION_REQUIRED, STOPPED }
    public enum Effect { DISPATCHING, EXECUTED, REJECTED, CONFIRMATION_REQUIRED, OUTCOME_UNKNOWN }
    private static final String EXTERNAL_WAKE = "WORKFLOW_EXTERNAL_WAKE_REQUESTED";

    /** The durable gateway writes this one-use marker atomically with the queued transition. */
    public WorkflowCheckpoint requestExternalWake() {
        if (goal == null || state != State.WAITING_EXTERNAL || externalWakeRequested())
            throw new IllegalStateException("WORKFLOW_NOT_WAITING_EXTERNAL");
        return new WorkflowCheckpoint(workId, requestFingerprint, authorityFingerprint, definitionFingerprint,
            deadline, version + 1, usage, steps, state, null, List.of(), EXTERNAL_WAKE, goal);
    }

    public boolean externalWakeRequested() {
        return state == State.WAITING_EXTERNAL && EXTERNAL_WAKE.equals(stopCode);
    }
    public record Step(String operationId, String action, boolean write, Map<String, Object> parameters,
                       String parameterFingerprint, Effect effect, Map<String, Object> observation, String code) {
        public Step {
            Objects.requireNonNull(operationId); Objects.requireNonNull(action);
            parameters = WorkflowValues.snapshot(parameters); observation = WorkflowValues.snapshot(observation);
            Objects.requireNonNull(parameterFingerprint); Objects.requireNonNull(effect);
        }
        public boolean assignment() {
            return "WORKFLOW_ASSIGNMENT".equals(code) && action.startsWith("profile:");
        }
        public boolean discovery() {
            return "WORKFLOW_DISCOVERY".equals(code)
                && (action.equals("metadata:describe") || action.equals("metadata:history"));
        }
        @Override public String toString() { return "WorkflowStep[operationId=" + operationId + ",effect=" + effect + "]"; }
        public Step observed(Effect result, Map<String, Object> data, String reason) {
            return new Step(operationId, action, write, parameters, parameterFingerprint, result, data, reason);
        }
    }
    public WorkflowCheckpoint {
        Objects.requireNonNull(workId); Objects.requireNonNull(requestFingerprint);
        Objects.requireNonNull(authorityFingerprint); Objects.requireNonNull(definitionFingerprint);
        Objects.requireNonNull(deadline); Objects.requireNonNull(usage); Objects.requireNonNull(state);
        steps = List.copyOf(steps); questions = List.copyOf(questions);
        if (version < 0) throw new IllegalArgumentException("Invalid checkpoint version");
    }
    @Override public String toString() { return "WorkflowCheckpoint[workId=" + workId + ",state=" + state + ",version=" + version + "]"; }
}
