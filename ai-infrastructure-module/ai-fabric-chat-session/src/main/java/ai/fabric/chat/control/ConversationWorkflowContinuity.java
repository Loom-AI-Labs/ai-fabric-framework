package ai.fabric.chat.control;

import ai.fabric.intent.orchestration.workflow.ConversationTeam;
import ai.fabric.intent.orchestration.workflow.WorkflowContinuity;
import java.time.Clock;
import java.time.Instant;
import java.util.*;

/** A preference scoped to the conversation writer. The caller still resolves a fresh authorized profile. */
public final class ConversationWorkflowContinuity implements WorkflowContinuity {
    private static final String KEY = "workflowSpecialistPreference";
    private final ConversationControlGateway gateway;
    private final ConversationTurnLease lease;
    private final Clock clock;
    private final Instant started;
    private final String scopeDigest;
    private final String turn;

    public ConversationWorkflowContinuity(ConversationControlGateway gateway, ConversationTurnLease lease, Clock clock,
                                          Instant started, String scopeDigest, String turn) {
        this.gateway = Objects.requireNonNull(gateway);
        this.lease = Objects.requireNonNull(lease);
        this.clock = Objects.requireNonNull(clock);
        this.started = Objects.requireNonNull(started);
        this.scopeDigest = Objects.requireNonNull(scopeDigest);
        this.turn = Objects.requireNonNull(turn);
    }

    @Override public Optional<String> preferred(ConversationTeam team) {
        if (!team.policy().managed() || team.policy().continuityMinutes() == 0) return Optional.empty();
        try {
            gateway.verifyAiTurnLease(lease);
            var state = gateway.orchestrationState(lease.scope(), lease.controlEpoch());
            if (state.isEmpty() || !(state.get().metadata().get(KEY) instanceof Map<?, ?> value)
                || !scopeDigest.equals(value.get("scope")) || !team.definitionHash().equals(value.get("team"))
                || !String.valueOf(lease.controlEpoch()).equals(value.get("epoch"))
                || turn.equals(value.get("turn")) || !started.isAfter(Instant.parse((String) value.get("started")))
                || !clock.instant().isBefore(Instant.parse((String) value.get("expires")))) return Optional.empty();
            return team.members().stream().map(ConversationTeam.Member::profile)
                .filter(p -> p.profileId().equals(value.get("profile")) && p.definitionFingerprint().equals(value.get("definition")))
                .map(p -> p.profileId()).findFirst();
        } catch (RuntimeException unavailable) {
            // Optional metadata is not authority. All planning and dispatch guards run independently.
            return Optional.empty();
        }
    }

    @Override public void reviewed(ConversationTeam team, Optional<String> successfulProfile) {
        if (!team.policy().managed() || team.policy().continuityMinutes() == 0) return;
        var profile = team.members().stream().map(ConversationTeam.Member::profile)
            .filter(p -> successfulProfile.filter(p.profileId()::equals).isPresent()).findFirst();
        try {
            gateway.updateOrchestrationState(lease.scope(), lease.controlEpoch(), metadata -> {
                gateway.verifyAiTurnLease(lease);
                if (metadata.get(KEY) instanceof Map<?, ?> old && old.get("started") instanceof String previous
                    && !started.isAfter(Instant.parse(previous))) return metadata;
                // A tombstone also fences a late writer after escalation or ambiguous multi-specialist work.
                metadata.put(KEY, Map.of("scope", scopeDigest, "team", team.definitionHash(),
                    "epoch", String.valueOf(lease.controlEpoch()), "turn", turn, "started", started.toString(),
                    "expires", clock.instant().plusSeconds(60L * team.policy().continuityMinutes()).toString(),
                    "profile", profile.map(p -> p.profileId()).orElse(""),
                    "definition", profile.map(p -> p.definitionFingerprint()).orElse("")));
                return metadata;
            });
        } catch (RuntimeException unavailable) {
            // A failed optional preference write must not retry or erase an already committed effect.
        }
    }
}
