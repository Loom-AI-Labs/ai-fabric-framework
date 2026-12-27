package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.action.AIActionMetaData;
import ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.Step;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Per-call projection of authorized metadata and prepared evidence. Nothing here authorizes dispatch. */
public final class WorkflowTeamView {
    private final ObjectMapper mapper;
    private final WorkflowTeamPolicy policy;

    public WorkflowTeamView(ObjectMapper mapper, WorkflowTeamPolicy policy) {
        this.mapper = mapper;
        this.policy = policy;
    }

    public void populate(Map<String, Object> input, WorkflowCheckpoint work, WorkflowExecution.Authority authority,
                         List<AIActionMetaData> visible) {
        projectHistory(input, work, authority.requestRevision());
        boolean manager = work.activeDelegation() == null;
        WorkflowCheckpoint view;
        if (manager) {
            var approved = new ArrayList<Step>();
            boolean current = false;
            for (var step : work.steps()) {
                if (step.assignment()) {
                    current = authority.requestRevision().equals(step.parameters().get("revision"));
                    if (current) approved.add(step);
                } else if (current && !step.discovery()) {
                    var evidence = step.effect() == WorkflowCheckpoint.Effect.EXECUTED
                        ? authority.managerEvidence(step) : Map.<String, Object>of();
                    if (step.write() || !evidence.isEmpty())
                        approved.add(step.observed(step.effect(), evidence, step.code()));
                }
            }
            view = work.withSteps(approved);
            // Keep verified delivery facts outside the potentially truncated evidence window.
            var outcomes = approved.stream().filter(step -> step.assignment() && step.observation().containsKey("workerFollowUp"))
                .map(step -> Map.of("specialist", step.action().substring("profile:".length()),
                    "assignmentState",step.observation().get("state"),"workerFollowUp",step.observation().get("workerFollowUp"))).toList();
            if (!outcomes.isEmpty()) input.put("externalOutcomes", outcomes);
            input.put("actions", List.of());
            input.put("committedOperationIds", WorkflowAssignments.effects(work, authority.requestRevision()));
        } else {
            view = WorkflowAssignments.child(work);
            input.put("assignment", work.activeDelegation().task());
            catalogue(input, visible, view);
        }
        if (policy.workingMemory()) input.put("workingMemory", memory(view, manager, authority));
        input.put("observations", WorkflowObservationWindow.project(view, mapper, 119000 - size(input)));
    }

    static Map<String, Object> historyScope(WorkflowCheckpoint work, String revision) {
        var assignment = work.activeDelegation();
        return Map.of("revision", revision, "participant", assignment == null ? "manager" : assignment.operationId());
    }

    private void projectHistory(Map<String, Object> input, WorkflowCheckpoint work, String revision) {
        if (!policy.managed() || !policy.workingMemory() || policy.discovery() != WorkflowTeamPolicy.Discovery.AUTOMATIC
            || !(input.get("history") instanceof List<?> messages) || messages.isEmpty()) return;
        var scope = historyScope(work, revision);
        // Only expose the current authorized projection, including on resume. A marker is never access.
        boolean requested = work.steps().stream().anyMatch(step -> step.discovery()
            && step.action().equals("metadata:history") && step.effect() == WorkflowCheckpoint.Effect.EXECUTED
            && scope.equals(step.parameters()));
        if (!requested) {
            input.remove("history");
            input.put("historyAvailable", true);
        }
    }

    private void catalogue(Map<String, Object> input, List<AIActionMetaData> visible, WorkflowCheckpoint view) {
        // Keep active tools inline only while leaving space for evidence and the request.
        var definitions = visible.stream().sorted(Comparator.comparing(AIActionMetaData::getName)).toList();
        int room = Math.min(48000, Math.max(0, 100000 - size(input)));
        boolean full = policy.discovery() == WorkflowTeamPolicy.Discovery.FULL;
        if (full || definitions.size() <= 12) {
            int limit = full ? room : Math.min(8192, room);
            int bytes = size(definitions);
            if (bytes <= limit) {
                input.put("actions", definitions);
                return;
            }
            // Omit only empty, default metadata in the prompt, never business data or native schemas.
            if (bytes <= 48000) {
                JsonNode compact = mapper.valueToTree(definitions);
                compact.forEach(action -> action.path("parameterSchemas").forEach(WorkflowTeamView::omitEmptyMetadata));
                if (size(compact) <= limit) {
                    input.put("actions", compact);
                    return;
                }
            }
        }
        var summaries = definitions.stream().map(action -> {
            var purpose = Objects.toString(action.getDescription(), "");
            return Map.of("name", action.getName(), "description", purpose.substring(0, Math.min(purpose.length(), 240)),
                "accessMode", action.getAccessMode().isReadOnly() ? "READ" : "WRITE",
                "effect", Objects.toString(action.getSideEffectLevel(), "UNKNOWN"),
                "requiresConfirmation", action.isConfirmationRequired());
        }).toList();
        input.put("actions", summaries);
        input.put("schemaDiscovery", "For input details only: DESCRIBE_ACTIONS with parameters.names (1-8 listed names). No action is executed.");
        var names = new LinkedHashSet<String>();
        for (var entry : view.steps().reversed()) {
            if (entry.discovery() && entry.parameters().get("names") instanceof List<?> selected)
                selected.forEach(name -> names.add((String) name));
        }
        var details = new ArrayList<AIActionMetaData>();
        var omitted = new ArrayList<String>();
        int remaining = room - size(summaries);
        for (String name : names) {
            var action = definitions.stream().filter(item -> name.equals(item.getName())).findFirst().orElse(null);
            if (action == null) continue;
            int bytes = size(action) + 1;
            if (bytes > remaining) omitted.add(name);
            else { details.add(action); remaining -= bytes; }
        }
        input.put("definitions", details);
        if (!omitted.isEmpty()) input.put("definitionsNotLoaded", omitted);
    }

    private static void omitEmptyMetadata(JsonNode node) {
        if (!(node instanceof ObjectNode schema)) return;
        for (String field : List.of("properties", "requiredProperties", "allowedValues", "evidenceKeys", "resolveFrom")) {
            JsonNode value = schema.get(field);
            if (value != null && value.isContainerNode() && value.isEmpty()) schema.remove(field);
        }
        schema.path("properties").forEach(WorkflowTeamView::omitEmptyMetadata);
        omitEmptyMetadata(schema.get("items"));
    }

    private Map<String, Object> memory(WorkflowCheckpoint view, boolean manager, WorkflowExecution.Authority authority) {
        var facts = new ArrayList<Map<String, Object>>();
        boolean omitted = false;
        int available = 8100;
        for (var step : view.steps().reversed()) {
            if (step.assignment() || step.discovery() || step.effect() != WorkflowCheckpoint.Effect.EXECUTED) continue;
            var data = manager ? step.observation() : authority.memoryEvidence(step);
            if (data.isEmpty()) continue;
            var fact = new LinkedHashMap<String, Object>();
            fact.put("operationId", step.operationId());
            fact.put("action", step.action());
            fact.put("kind", step.write() ? "COMMITTED" : "OBSERVED");
            int space = available - size(fact) - 32;
            if (space < 256 || facts.size() == 32) { omitted = true; break; }
            if (size(data) <= Math.min(space, 3200)) fact.put("evidence", data);
            else {
                var compact = new LinkedHashMap<String, Object>();
                data.forEach((key, value) -> {
                    if (size(compact) + size(key) + size(value) + 4 <= Math.min(1600, space))
                        compact.put(key, value);
                });
                fact.put("evidence", compact);
                fact.put("truncated", true);
            }
            int cost = size(fact) + 1;
            if (cost > available) { omitted = true; break; }
            facts.add(fact);
            available -= cost;
        }
        return Map.of("newestFirst", facts, "truncated", omitted);
    }

    private int size(Object value) {
        try { return mapper.writeValueAsBytes(value).length; }
        catch (Exception unencodable) { throw new WorkflowAllowance.Stop("WORKFLOW_CONTEXT_UNENCODABLE"); }
    }
}
