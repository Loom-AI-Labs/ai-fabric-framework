package ai.fabric.intent.orchestration.pipeline.steps;

import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.Decision;
import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.DecisionType;
import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.PlanningFinding;
import java.util.*;

/** A manager call's local vocabulary. The journal remains the only receipt authority. */
final class WorkflowReviewReferences {
    private final Map<String, String> operations = new LinkedHashMap<>();

    WorkflowReviewReferences(List<String> committed) {
        if (committed.isEmpty()) return;
        String scope = UUID.randomUUID().toString().substring(0, 8);
        for (String id : committed) operations.put("r" + (operations.size() + 1) + "-" + scope, id);
    }

    List<String> handles() { return List.copyOf(operations.keySet()); }

    Decision resolve(Decision decision) {
        if (decision.type() != DecisionType.COMPLETE) return decision;
        List<String> supplied = decision.effectReferences();
        if (decision.parameters().containsKey("effectReferences")) {
            Object nested = decision.parameters().get("effectReferences");
            if (!(nested instanceof List<?> values) || !values.stream().allMatch(String.class::isInstance))
                throw malformed();
            List<String> other = values.stream().map(String.class::cast).toList();
            if (!supplied.isEmpty() && !canonical(supplied).equals(canonical(other))) throw malformed();
            supplied = other;
        }
        // Never complete a missing list from the checkpoint. WorkflowAssignments.review
        // checks the model's resolved set against the current revision independently.
        var parameters = new LinkedHashMap<>(decision.parameters());
        parameters.remove("effectReferences");
        return new Decision(decision.type(), decision.action(), parameters, decision.message(), decision.questions(),
            decision.delegation(), decision.returnAfterSuccess(), canonical(supplied));
    }

    private List<String> canonical(List<String> supplied) {
        return supplied.stream().map(ref -> operations.getOrDefault(ref, ref)).toList();
    }

    private static PlanningFinding malformed() {
        return new PlanningFinding("Use one top-level effectReferences array for the current reviewed writes.");
    }
}
