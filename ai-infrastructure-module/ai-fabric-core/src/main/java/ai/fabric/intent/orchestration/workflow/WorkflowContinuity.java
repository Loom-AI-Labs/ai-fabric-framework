package ai.fabric.intent.orchestration.workflow;

import java.util.Optional;

/** Bound by the conversation owner for a single authenticated turn. Never a grant. */
public interface WorkflowContinuity {
    Optional<String> preferred(ConversationTeam team);
    void reviewed(ConversationTeam team, Optional<String> successfulProfile);
}
