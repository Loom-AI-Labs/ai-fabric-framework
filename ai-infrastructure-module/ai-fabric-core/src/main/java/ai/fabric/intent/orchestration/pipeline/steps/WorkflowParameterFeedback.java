package ai.fabric.intent.orchestration.pipeline.steps;

import ai.fabric.intent.action.AIActionMetaData;
import ai.fabric.intent.action.AIActionParamSchema;
import ai.fabric.intent.action.AIActionParamType;
import ai.fabric.intent.action.ActionParameterContractValidator;
import ai.fabric.intent.action.invocation.GovernedActionInvocationOutcome;
import ai.fabric.intent.action.invocation.GovernedActionInvocationStatus;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Project the first actionable structural finding. No receiver text, supplied values or resolved context. */
final class WorkflowParameterFeedback {
    private static final Set<String> STRUCTURE = Set.of("ACTION_PARAMETER_INVALID",
        "ACTION_REQUIRED_PARAMETERS_MISSING", "ACTION_UNKNOWN_PARAMETERS");

    private WorkflowParameterFeedback() {}

    static Map<String, Object> observe(AIActionMetaData action, Map<String, Object> proposed,
            GovernedActionInvocationOutcome outcome, Map<String, Object> observation) {
        if (outcome.status() != GovernedActionInvocationStatus.INVALID || outcome.publicFailure() == null
            || outcome.publicFailure().reason() == null || !STRUCTURE.contains(outcome.publicFailure().reason())
            || action.getInputSchema() != null || action.getParameterSchemas() == null
            || action.getParameterSchemas().isEmpty()) return observation;

        var root = AIActionParamSchema.builder().type(AIActionParamType.OBJECT)
            .properties(action.getParameterSchemas())
            .requiredProperties(action.getRequiredParameters() == null ? List.of() : List.copyOf(action.getRequiredParameters()))
            .build();
        var finding = inspect(root, proposed, "parameters", 0);
        if (finding.isEmpty()) return observation;
        finding.put("code", "INVALID_ACTION_PARAMETERS");
        finding.put("guidance", "Correct the reported structure using the declared contract. Preserve unrelated fields and values. Examples are not defaults.");
        var result = new LinkedHashMap<String, Object>();
        result.put("parameterFeedback", finding);
        if (observation != null) observation.forEach(result::putIfAbsent);
        return Map.copyOf(result);
    }

    private static boolean visible(String key, AIActionParamSchema schema) {
        return schema != null && !ActionParameterSupport.isSystemContextParameter(key)
            && !ActionParameterSupport.isHiddenActionParameter(schema)
            && !Boolean.TRUE.equals(schema.getEvidenceBound())
            && (schema.getResolveFrom() == null || schema.getResolveFrom().isEmpty());
    }

    private static Map<String, Object> inspect(AIActionParamSchema schema, Object value, String path, int depth) {
        if (depth > 9 || path.length() > 256) return Map.of();
        if (schema.getType() == AIActionParamType.ARRAY && value instanceof List<?> items
            && visible("", schema.getItems())) {
            for (int i = 0; i < Math.min(items.size(), 100); i++) {
                var detail = inspect(schema.getItems(), items.get(i), path + "[" + i + "]", depth + 1);
                if (!detail.isEmpty()) return detail;
            }
        }
        var properties = schema.getProperties();
        if (schema.getType() != AIActionParamType.OBJECT || !(value instanceof Map<?, ?> object)
            || properties == null || properties.isEmpty()) return Map.of();
        var missing = ActionParameterContractValidator.missingProperties(schema, object).stream()
            .filter(key -> visible(key, properties.get(key))).limit(8).toList();
        var unexpected = object.keySet().stream().filter(String.class::isInstance).map(String.class::cast)
            .filter(key -> !properties.containsKey(key) && !ActionParameterSupport.isSystemContextParameter(key))
            .filter(key -> key.matches("[a-zA-Z_][a-zA-Z0-9_-]{0,47}")).limit(8).toList();
        var allowed = new LinkedHashMap<String, List<String>>();
        for (var entry : properties.entrySet()) {
            String name = entry.getKey();
            var child = entry.getValue();
            if (!visible(name, child)) continue;
            var choices = child.getAllowedValues();
            if (choices != null && !choices.isEmpty() && allowed.size() < 8
                && (missing.contains(name) || object.get(name) instanceof String supplied
                    && choices.stream().noneMatch(option -> option.equalsIgnoreCase(supplied)))) {
                allowed.put(name, choices.stream().filter(option -> option.length() <= 64).limit(12).toList());
            }
        }
        if (!missing.isEmpty() || !unexpected.isEmpty() || !allowed.isEmpty()) {
            var finding = new LinkedHashMap<String, Object>();
            finding.put("location", path);
            if (!missing.isEmpty()) finding.put("missingRequiredFields", missing);
            if (!unexpected.isEmpty()) finding.put("unexpectedFields", unexpected);
            if (!allowed.isEmpty()) finding.put("allowedValues", allowed);
            return finding;
        }
        for (var entry : properties.entrySet()) {
            if (!object.containsKey(entry.getKey()) || !visible(entry.getKey(), entry.getValue())) continue;
            var detail = inspect(entry.getValue(), object.get(entry.getKey()), path + "." + entry.getKey(), depth + 1);
            if (!detail.isEmpty()) return detail;
        }
        return Map.of();
    }
}
