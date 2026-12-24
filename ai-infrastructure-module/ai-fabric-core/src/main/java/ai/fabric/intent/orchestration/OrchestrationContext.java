package ai.fabric.intent.orchestration;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import ai.fabric.dto.AIGenerationInputPart;
import ai.fabric.intent.orchestration.conversation.ApprovedConversationSnapshot;
import ai.fabric.intent.orchestration.attachment.NormalizedAttachment;
import ai.fabric.intent.orchestration.attachment.OrchestrationAttachment;
import ai.fabric.intent.actiondraft.ActionDraftSubmission;
import ai.fabric.intent.orchestration.control.OrchestrationTurnGuard;
import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Context for orchestration requests.
 * Supports authenticated (userId) and anonymous (sessionId) flows.
 * At least one identifier (userId or sessionId) must be present.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class OrchestrationContext {

    /**
     * User ID for authenticated users.
     */
    private String userId;

    /**
     * Session ID for tracking anonymous usage.
     */
    private String sessionId;

    /**
     * Conversation identifier for multi-turn chat sessions (optional).
     *
     * <p>When present, conversation-aware pipeline steps can enrich the request with history and record turns.</p>
     */
    private String conversationId;

    /**
     * Request ID for tracing; generated if not provided.
     */
    private String requestId;

    /**
     * Client IP address.
     */
    private String ipAddress;

    /**
     * User agent string.
     */
    private String userAgent;

    /**
     * User locale for i18n handling.
     */
    private Locale locale;

    /**
     * Additional metadata (e.g., tier, device, referrer).
     */
    @Builder.Default
    private Map<String, Object> metadata = new HashMap<>();

    /**
     * Optional UI/system position hint (application-defined string).
     *
     * <p>This is treated as an input hint only; the server resolves the effective policy.</p>
     */
    private String position;

    /**
     * Optional requested orchestration mode (application-defined string).
     *
     * <p>This is treated as an input hint only; the server resolves the effective policy.</p>
     */
    private String mode;

    /**
     * Optional attachments provided by the client (e.g., UI cards/search results).
     *
     * <p>This is input-only; use {@link #attachmentsNormalized} after pipeline normalization.</p>
     */
    @Builder.Default
    private List<OrchestrationAttachment> attachments = new ArrayList<>();

    /**
     * Normalized attachment list (server-validated, bounded, scalar metadata only).
     *
     * <p>Populated by {@code AttachmentNormalizationStep}.</p>
     */
    @Builder.Default
    private List<NormalizedAttachment> attachmentsNormalized = new ArrayList<>();

    /**
     * Provider-native transient inputs for the current request.
     *
     * <p>These values may contain short-lived URLs. They are intentionally excluded from JSON
     * serialization and must not be copied into metadata, chat history, debug payloads, or logs.</p>
     */
    @JsonIgnore
    @Builder.Default
    private List<AIGenerationInputPart> transientInputParts = new ArrayList<>();

    /**
     * Server-resolved orchestration policy for this request.
     */
    private ai.fabric.intent.orchestration.policy.OrchestrationPolicy orchestrationPolicy;

    /**
     * Server-resolved capability intersection. Request bodies must not populate this field.
     */
    @JsonIgnore
    private ai.fabric.intent.orchestration.capability.EffectiveCapabilityProfile effectiveCapabilityProfile;

    /**
     * Application-owned specialist instructions bound by the execution gateway.
     *
     * <p>This value is never accepted from a public request body. Prompting
     * components may add it to system instructions, while retrieval and
     * conversation persistence continue to use only the application input.</p>
     */
    @JsonIgnore
    private String specialistInstructions;

    /**
     * Server-owned opt-in to governed specialist writes under the action's own policy.
     * The execution gateway overwrites adapter values from the registered definition.
     */
    @JsonIgnore
    private boolean specialistActionPolicyWrites;

    /** Explicit host-owned workflow binding; absent by default and never a browser grant. */
    @JsonIgnore
    private ai.fabric.intent.orchestration.workflow.WorkflowExecution workflowExecution;

    @JsonIgnore
    private ai.fabric.intent.orchestration.workflow.WorkflowContinuity workflowContinuity;

    /** Trusted current dispatch identity for receiver-side atomic idempotency. */
    @JsonIgnore
    private String workflowOperationId;

    /** Verified journal entry for this dispatch only, not accepted from model parameters or a caller. */
    @JsonIgnore
    private ai.fabric.intent.orchestration.workflow.WorkflowGoalProgress.Delegation workflowAssignment;

    /**
     * Backend-frozen history projection for one explicitly owned interactive turn.
     *
     * <p>This cannot be populated from public request JSON. Conversation-aware
     * pipeline steps use it instead of re-reading mutable live history.</p>
     */
    @JsonIgnore
    private ApprovedConversationSnapshot approvedConversationSnapshot;

    /**
     * Bounded user-supplied form values for continuing one open action draft.
     *
     * <p>The runtime maps this field explicitly from its public request DTO.
     * It is not trusted application context and remains subject to all action
     * schema, provenance, policy, confirmation, and execution checks.</p>
     */
    @JsonIgnore
    private ActionDraftSubmission actionDraftSubmission;

    /**
     * Host-owned control/lease guard for the current orchestration turn.
     *
     * <p>This value is trusted runtime state. It is never accepted from request JSON
     * or copied into metadata, history, diagnostics, or provider prompts.</p>
     */
    @JsonIgnore
    private OrchestrationTurnGuard orchestrationTurnGuard;

    /**
     * True if an authenticated userId was provided.
     */
    public boolean isAuthenticated() {
        return userId != null && !userId.isBlank();
    }

    /**
     * True when no authenticated user is present.
     */
    public boolean isAnonymous() {
        return !isAuthenticated();
    }

    /**
     * Primary identifier (userId for authenticated, sessionId otherwise).
     */
    public String getIdentifier() {
        return isAuthenticated() ? userId : sessionId;
    }

    /**
     * True if a conversation identifier was provided.
     */
    public boolean hasConversation() {
        return conversationId != null && !conversationId.isBlank();
    }

    /**
     * Generate requestId if missing; stable prefix aids tracing.
     */
    public String getOrGenerateRequestId() {
        if (requestId == null || requestId.isBlank()) {
            requestId = "rag-" + UUID.randomUUID();
        }
        return requestId;
    }

    /**
     * Validate presence of at least one identifier.
     */
    public void validate() {
        if (!isAuthenticated() && (sessionId == null || sessionId.isBlank())) {
            throw new IllegalArgumentException(
                "OrchestrationContext must include userId (authenticated) or sessionId (anonymous)"
            );
        }
    }

    // Factory helpers

    public static OrchestrationContext forUser(String userId) {
        return OrchestrationContext.builder().userId(userId).build();
    }

    public static OrchestrationContext forSession(String sessionId) {
        return OrchestrationContext.builder().sessionId(sessionId).build();
    }

    public static OrchestrationContext anonymous() {
        return OrchestrationContext.builder()
            .sessionId("anon-" + UUID.randomUUID())
            .build();
    }

    public static OrchestrationContext forTest() {
        return OrchestrationContext.builder()
            .userId("test-user-" + UUID.randomUUID())
            .sessionId("test-session-" + UUID.randomUUID())
            .build();
    }
}
