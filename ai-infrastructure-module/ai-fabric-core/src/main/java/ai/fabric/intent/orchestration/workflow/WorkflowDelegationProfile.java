package ai.fabric.intent.orchestration.workflow;

import java.util.List;

/** A pinned published profile supplied by the trusted host, not by the model. */
public record WorkflowDelegationProfile(String profileId, String definitionFingerprint, String instructions,
                                        List<String> allowedActions, Execution execution) {
    public enum Execution { INTERNAL, EXTERNAL }

    public WorkflowDelegationProfile(String id, String fingerprint, String instructions, List<String> actions) {
        this(id, fingerprint, instructions, actions, Execution.INTERNAL);
    }

    public static WorkflowDelegationProfile external(String id, String fingerprint, String instructions) {
        return new WorkflowDelegationProfile(id, fingerprint, instructions, List.of(), Execution.EXTERNAL);
    }

    public boolean external() { return execution == Execution.EXTERNAL; }

    public WorkflowDelegationProfile {
        allowedActions = List.copyOf(allowedActions);
        if (execution == null || execution == Execution.EXTERNAL && !allowedActions.isEmpty())
            throw new IllegalArgumentException("External assignments cannot receive local tools");
        if (profileId == null || profileId.isBlank() || definitionFingerprint == null || definitionFingerprint.isBlank()
            || instructions == null || instructions.isBlank() || instructions.length() > 32000
            || allowedActions.size() > 256 || allowedActions.stream().anyMatch(s -> s == null || s.isBlank()))
            throw new IllegalArgumentException("Invalid published delegation profile");
    }
}
