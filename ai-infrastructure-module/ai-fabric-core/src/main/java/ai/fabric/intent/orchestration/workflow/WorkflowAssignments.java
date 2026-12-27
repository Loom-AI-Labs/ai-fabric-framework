package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.CompletionFinding;
import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.Decision;
import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.DecisionType;
import ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.Effect;
import ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.Step;
import java.util.*;

/** Views on the existing protected journal. A child never inherits a sibling's tool results. */
public final class WorkflowAssignments {
    private WorkflowAssignments() {}

    public static WorkflowCheckpoint child(WorkflowCheckpoint work) {
        var active = Objects.requireNonNull(work.activeDelegation());
        var steps = work.steps();
        for (int i = steps.size() - 1; i >= 0; --i)
            if (steps.get(i).operationId().equals(active.operationId()))
                return work.withSteps(steps.subList(i + 1, steps.size()));
        throw new SecurityException("WORKFLOW_ASSIGNMENT_NOT_FOUND");
    }

    static boolean current(WorkflowCheckpoint work, String revision) {
        for (var entry : work.steps().reversed()) if (entry.assignment())
            return revision.equals(entry.parameters().get("revision"));
        return false;
    }

    static void finish(List<Step> steps, WorkflowGoalProgress.Delegation assignment,
                       DecisionType type, String message, List<String> questions) {
        finish(steps, assignment, type, message, questions, null);
    }

    static void finish(List<Step> steps, WorkflowGoalProgress.Delegation assignment,
                       DecisionType type, String message, List<String> questions, ExternalAssignmentHost.FollowUp followUp) {
        for (int i = steps.size() - 1; i >= 0; --i) {
            Step step = steps.get(i);
            if (!step.operationId().equals(assignment.operationId())) continue;
            if (step.effect() != Effect.DISPATCHING || !step.action().equals("profile:" + assignment.task().profileId()))
                throw new SecurityException("WORKFLOW_ASSIGNMENT_MISMATCH");
            var evidence = new LinkedHashMap<String,Object>();
            evidence.put("state", type.name());
            evidence.put("message", message == null ? "" : message);
            evidence.put("questions", questions);
            if (followUp != null) evidence.put("workerFollowUp", followUp.view());
            steps.set(i, step.observed(Effect.EXECUTED, evidence, "WORKFLOW_ASSIGNMENT"));
            return;
        }
        throw new SecurityException("WORKFLOW_ASSIGNMENT_NOT_FOUND");
    }

    static boolean stalled(WorkflowCheckpoint work, String revision) {
        int returns = 0;
        for (var step : work.steps().reversed()) {
            if (!step.assignment()) {
                if (step.write() && step.effect() == Effect.EXECUTED) break;
            } else {
                if (!revision.equals(step.parameters().get("revision")) ||
                    !"HAND_BACK".equals(step.observation().get("state"))) break;
                if (++returns >= 2) return true;
            }
        }
        return false;
    }

    public static Optional<String> preferred(WorkflowCheckpoint work, String revision) {
        if (work.state() != WorkflowCheckpoint.State.COMPLETE) return Optional.empty();
        var successful = new LinkedHashSet<String>();
        for (var entry : work.steps()) {
            if (!entry.assignment() || !revision.equals(entry.parameters().get("revision"))) continue;
            if ("COMPLETE".equals(entry.observation().get("state"))) {
                String id = entry.action().substring("profile:".length());
                if (Boolean.TRUE.equals(entry.observation().get("followUp"))) return Optional.of(id);
                successful.add(id);
            }
            else successful.clear();
        }
        return successful.size() == 1 ? Optional.of(successful.iterator().next()) : Optional.empty();
    }

    static void nominate(List<Step> steps, Decision answer, String revision) {
        if (!(answer.parameters().get("followUpProfile") instanceof String id)) return;
        for (int i = steps.size() - 1; i >= 0; i--) {
            var step = steps.get(i);
            if (!step.assignment() || !revision.equals(step.parameters().get("revision"))) continue;
            if (!"COMPLETE".equals(step.observation().get("state"))) return;
            if (!step.action().equals("profile:" + id)) continue;
            var reviewed = new LinkedHashMap<>(step.observation());
            reviewed.put("followUp", true);
            steps.set(i, step.observed(step.effect(), reviewed, step.code()));
            return;
        }
    }

    static List<String> describe(Map<String, Object> parameters, WorkflowDelegationProfile profile) {
        if (!(parameters.get("names") instanceof List<?> values) || values.isEmpty() || values.size() > 8
            || values.stream().anyMatch(v -> !(v instanceof String name) || !profile.allowedActions().contains(name)))
            throw new SecurityException("WORKFLOW_DISCOVERY_DENIED");
        return values.stream().map(String.class::cast).distinct().toList();
    }

    public static List<String> effects(WorkflowCheckpoint work, String revision) {
        var receipts = new ArrayList<String>();
        boolean include = false;
        for (var step : work.steps()) {
            if (step.assignment()) include = revision.equals(step.parameters().get("revision"));
            else if (include && step.write() && step.effect() == Effect.EXECUTED) receipts.add(step.operationId());
        }
        return receipts;
    }

    static CompletionFinding review(WorkflowCheckpoint work, Decision decision, String revision) {
        var expected = effects(work, revision);
        if (!new HashSet<>(expected).equals(new HashSet<>(decision.effectReferences())))
            return new CompletionFinding("WORKFLOW_EFFECT_REFERENCE_MISMATCH",
                "Review the actual saved effects. Use the current completion template for effectReferences. A check is not a write.");
        if (decision.message() == null || decision.message().isBlank())
            return new CompletionFinding("WORKFLOW_MANAGER_ANSWER_REQUIRED", "Return the final reviewed customer response in message.");
        return null;
    }
}
