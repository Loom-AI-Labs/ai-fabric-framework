package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.orchestration.capability.EffectiveCapabilityProfile;
import java.util.*;

/** Trusted application binding for an active chat. Not an input or a new principal. */
public record ConversationTeam(String definitionHash, String managerInstructions, List<Member> members,
                               WorkflowTeamPolicy policy) {
    public ConversationTeam(String definitionHash, String managerInstructions, List<Member> members) {
        this(definitionHash, managerInstructions, members, WorkflowTeamPolicy.disabled());
    }
    public static final int MAX_MANAGER_GUIDANCE = 4000;

    public record Member(WorkflowDelegationProfile profile, String purpose, String managerGuidance) {
        public Member(WorkflowDelegationProfile profile, String purpose) {
            this(profile, purpose, null);
        }
        public Member {
            Objects.requireNonNull(profile);
            if (managerGuidance != null && (!profile.external() || managerGuidance.isBlank()
                || managerGuidance.length() > MAX_MANAGER_GUIDANCE))
                throw new IllegalArgumentException("Invalid external specialist manager guidance");
            if (purpose == null || purpose.isBlank() || purpose.length() > 500)
                throw new IllegalArgumentException("Invalid conversation specialist purpose");
        }
    }

    public ConversationTeam {
        Objects.requireNonNull(policy);
        members = List.copyOf(members);
        if (definitionHash == null || definitionHash.isBlank() || managerInstructions == null
            || managerInstructions.isBlank() || managerInstructions.length() > 32000 || members.isEmpty()
            || members.stream().map(m -> m.profile().profileId()).distinct().count() != members.size())
            throw new IllegalArgumentException("Invalid published conversation team");
    }

    public List<WorkflowDelegationProfile> authorizedProfiles(EffectiveCapabilityProfile caller) {
        return authorizedProfiles(caller, null);
    }

    public List<WorkflowDelegationProfile> authorizedProfiles(EffectiveCapabilityProfile caller, ExternalAssignmentHost host) {
        return members.stream().map(Member::profile)
            .filter(p -> !p.external() || host != null && host.eligible(p))
            .map(p -> p.external() ? p : new WorkflowDelegationProfile(
            p.profileId(), p.definitionFingerprint(), p.instructions(), p.allowedActions().stream()
                .filter(caller::isActionVisible)
                .filter(name -> caller.canExecuteReadAction(name) || caller.canProposeWriteAction(name))
                .toList())).filter(p -> p.external() || !p.allowedActions().isEmpty()).toList();
    }
}
