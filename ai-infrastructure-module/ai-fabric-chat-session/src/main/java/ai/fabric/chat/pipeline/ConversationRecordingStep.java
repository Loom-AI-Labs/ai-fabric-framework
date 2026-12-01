package ai.fabric.chat.pipeline;

import ai.fabric.chat.config.ChatSessionProperties;
import ai.fabric.chat.control.ConversationControlGateway;
import ai.fabric.chat.control.ConversationScope;
import ai.fabric.chat.service.ChatSessionService;
import ai.fabric.dto.PIIDetection;
import ai.fabric.dto.PIIDetectionResult;
import ai.fabric.dto.RAGResponse;
import ai.fabric.intent.action.ActionPayload;
import ai.fabric.intent.action.ActionResult;
import ai.fabric.intent.orchestration.OrchestrationContextMetadataKeys;
import ai.fabric.intent.orchestration.OrchestrationResult;
import ai.fabric.intent.orchestration.OrchestrationResultType;
import ai.fabric.intent.orchestration.pipeline.PipelineContext;
import ai.fabric.intent.orchestration.pipeline.PipelineStep;
import ai.fabric.intent.orchestration.conversation.ConversationStateScope;
import ai.fabric.intent.orchestration.conversation.ConversationStateScopeResolver;
import ai.fabric.intent.orchestration.request.ConversationPersistencePolicy;
import ai.fabric.intent.orchestration.targets.ResolvedTarget;
import ai.fabric.privacy.pii.PIIDetectionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Records a conversation turn after response sanitization.
 *
 * <p><strong>Order:</strong> 95 (after ResponseSanitizationStep (90), before HistoryPersistenceStep (100))</p>
 */
@Slf4j
public class ConversationRecordingStep implements PipelineStep {

    private static final String STEP_NAME = "ConversationRecording";
    private static final int STEP_ORDER = 95;
    private static final String QUERY_PERSISTENCE_MODE_NEVER_PERSIST = "NEVER_PERSIST";

    private static final String TURN_META_KEY_RESULT_TYPE = "_resultType";
    private static final String TURN_META_KEY_ACTION = "_action";
    private static final String TURN_META_KEY_ACTION_SUCCESS = "_actionSuccess";
    private static final String TURN_META_KEY_ACTION_REFS = "_actionRefs";
    private static final String TURN_META_KEY_WORKING_SET = "_workingSet";

    private static final String RESULT_DATA_KEY_ACTION_RESULT = "actionResult";
    private static final String TARGET_REF_KEY_ID = "id";
    private static final String TARGET_REF_KEY_VECTOR_SPACE = "vectorSpace";
    private static final String TARGET_REF_KEY_CONTENT_TEXT = "contentText";
    private static final String TARGET_REF_KEY_CONTENT_TEXT_TRUNCATED = "contentTextTruncated";
    private static final String TARGET_REF_KEY_METADATA = "metadata";
    private static final String TARGET_REF_KEY_ORIGIN_SOURCE = "originSource";
    private static final String TARGET_REF_KEY_STORED_AT_TURN_INDEX = "storedAtTurnIndex";

    private static final String SESSION_META_KEY_LAST_RESOLVED_TARGETS = "lastResolvedTargets";
    private static final String SESSION_META_KEY_LAST_RESOLVED_TARGETS_TURN_INDEX = "lastResolvedTargetsTurnIndex";
    private static final String STATE_META_KEY_LAST_WORKING_SET = "lastWorkingSet";
    private static final String RESULT_META_KEY_TERMINAL_ACTION = "terminalAction";

    private static final int ACTION_REFS_MAX_FIELDS = 12;
    private static final int ACTION_REFS_MAX_STRING_LENGTH = 120;
    private static final int WORKING_SET_MAX_DOCS = 8;
    private static final int RESOLVED_TARGETS_MAX = 8;

    private final ChatSessionService chatSessionService;
    private final ChatSessionProperties properties;
    private final ObjectProvider<PIIDetectionService> piiDetectionService;
    private final ConversationControlGateway conversationControlGateway;

    public ConversationRecordingStep(ChatSessionService chatSessionService,
                                     ChatSessionProperties properties,
                                     ObjectProvider<PIIDetectionService> piiDetectionService) {
        this(chatSessionService, properties, piiDetectionService, null);
    }

    public ConversationRecordingStep(ChatSessionService chatSessionService,
                                     ChatSessionProperties properties,
                                     ObjectProvider<PIIDetectionService> piiDetectionService,
                                     ConversationControlGateway conversationControlGateway) {
        this.chatSessionService = chatSessionService;
        this.properties = properties;
        this.piiDetectionService = piiDetectionService;
        this.conversationControlGateway = conversationControlGateway;
    }

    @Override
    public String getStepName() {
        return STEP_NAME;
    }

    @Override
    public int getOrder() {
        return STEP_ORDER;
    }

    @Override
    public boolean shouldSkip(PipelineContext context) {
        if (context == null) {
            return true;
        }
        if (!context.isShouldTerminate()) {
            return false;
        }
        return !shouldRecordAfterTermination(context);
    }

    @Override
    public PipelineContext process(PipelineContext context) {
        if (context == null) {
            return context;
        }
        if (context.isShouldTerminate() && !shouldRecordAfterTermination(context)) {
            return context;
        }
        if (isAllConversationPersistenceDisabled(context)) {
            return context;
        }
        if (properties == null || !properties.isEnabled()) {
            return context;
        }
        if (context.getOrchestrationContext() == null || !context.getOrchestrationContext().hasConversation()) {
            return context;
        }
        if (context.getIntentResult() == null) {
            return context;
        }

        String conversationId = context.getOrchestrationContext().getConversationId();
        String ownerId = context.getConversationOwnerIdentifier();
        if (!StringUtils.hasText(conversationId) || !StringUtils.hasText(ownerId)) {
            return context;
        }

        try {
            Map<String, Object> turnMetadata = buildTurnMetadata(context);
            var canonicalScope = ConversationStateScopeResolver.resolve(context);
            // A successful terminal action may intentionally transfer control and advance the epoch.
            if (canonicalScope.isPresent() && !isSuccessfulTerminalAction(context)) {
                persistCanonicalState(context, canonicalScope.get(), turnMetadata);
            }

            if (shouldPersistLegacyTranscript(context)) {
                String conversationInput =
                    context.getOrchestrationRequest() != null
                        && StringUtils.hasText(context.getOrchestrationRequest().conversationInput())
                        ? context.getOrchestrationRequest().conversationInput()
                        : context.getOriginalQuery();
                String userQuery = redactIfPossible(conversationInput);
                String assistantResponse = sanitizedMessage(context);
                if (StringUtils.hasText(userQuery) && StringUtils.hasText(assistantResponse)) {
                    chatSessionService.recordTurn(conversationId, ownerId, userQuery, assistantResponse, turnMetadata);
                    if (canonicalScope.isEmpty()) {
                        persistPinnedTargets(context, conversationId, ownerId);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to persist conversation state conversationId={}: {}", conversationId, ex.getMessage());
            if (isSuccessfulConversationalWorkflow(context)
                && context.getIntentResult().getType() == OrchestrationResultType.ACTION_EXECUTED) {
                // Recording failure cannot undo an executed write or discard its real receipt.
                OrchestrationResult result = context.getIntentResult();
                Map<String, Object> metadata = new LinkedHashMap<>();
                if (result.getMetadata() != null) {
                    metadata.putAll(result.getMetadata());
                }
                metadata.put("conversationStatePersistenceFailed", true);
                OrchestrationResult preserved = result.toBuilder().metadata(metadata).build();
                return context.toBuilder().intentResult(preserved).earlyTerminationResult(preserved).build();
            }
            if (context.getOrchestrationRequest() != null
                && context.getOrchestrationRequest().conversationStateBinding() != null) {
                return context.terminate(OrchestrationResult.builder()
                    .type(OrchestrationResultType.ERROR)
                    .success(false)
                    .errorCode("CONVERSATION_STATE_PERSISTENCE_FAILED")
                    .message("The conversation state could not be saved. Please retry.")
                    .build());
            }
        }
        return context;
    }

    private boolean isSuccessfulTerminalAction(PipelineContext context) {
        OrchestrationResult result = context != null ? context.getIntentResult() : null;
        return result != null
            && result.isSuccess()
            && result.getType() == OrchestrationResultType.ACTION_EXECUTED
            && result.getMetadata() != null
            && Boolean.TRUE.equals(result.getMetadata().get(RESULT_META_KEY_TERMINAL_ACTION));
    }

    private boolean isAllConversationPersistenceDisabled(PipelineContext context) {
        if (context != null
            && context.getOrchestrationRequest() != null
            && context.getOrchestrationRequest().conversationPersistencePolicy()
                == ConversationPersistencePolicy.NEVER) {
            return true;
        }
        Object mode = null;
        if (context != null && context.getOrchestrationContext() != null
            && context.getOrchestrationContext().getMetadata() != null) {
            mode = context.getOrchestrationContext().getMetadata()
                .get(OrchestrationContextMetadataKeys.QUERY_PERSISTENCE_MODE);
        }
        if (mode == null && context != null && context.getMetadata() != null) {
            mode = context.getMetadata().get(OrchestrationContextMetadataKeys.QUERY_PERSISTENCE_MODE);
        }
        return mode != null && QUERY_PERSISTENCE_MODE_NEVER_PERSIST.equalsIgnoreCase(mode.toString().trim());
    }

    private boolean shouldPersistLegacyTranscript(PipelineContext context) {
        return context != null
            && (context.getOrchestrationRequest() == null
                || context.getOrchestrationRequest().conversationPersistencePolicy()
                    == ConversationPersistencePolicy.CONVERSATION);
    }

    private void persistCanonicalState(PipelineContext context,
                                       ConversationStateScope stateScope,
                                       Map<String, Object> turnMetadata) {
        if (conversationControlGateway == null) {
            throw new IllegalStateException(
                "ConversationControlGateway is required for canonical conversation state"
            );
        }
        Map<String, Object> stateUpdates = new LinkedHashMap<>();
        Object workingSet = turnMetadata.get(TURN_META_KEY_WORKING_SET);
        if (workingSet instanceof Map<?, ?> workingSetMap && !workingSetMap.isEmpty()) {
            stateUpdates.put(STATE_META_KEY_LAST_WORKING_SET, workingSet);
        }
        collectPinnedTargetUpdates(context, canonicalTurnIndex(context), stateUpdates);
        if (stateUpdates.isEmpty()) {
            return;
        }
        conversationControlGateway.updateOrchestrationState(
            toControlScope(stateScope),
            stateScope.expectedControlEpoch(),
            current -> {
                Map<String, Object> merged = new LinkedHashMap<>(current);
                merged.putAll(stateUpdates);
                return Collections.unmodifiableMap(merged);
            }
        );
    }

    private void persistPinnedTargets(PipelineContext context, String conversationId, String ownerId) {
        if (context == null || !StringUtils.hasText(conversationId) || !StringUtils.hasText(ownerId)) {
            return;
        }
        Map<String, Object> updates = new LinkedHashMap<>();
        collectPinnedTargetUpdates(context, legacyTurnIndex(conversationId, ownerId), updates);
        if (updates.isEmpty()) {
            return;
        }
        try {
            chatSessionService.mergeSessionMetadata(conversationId, ownerId, updates);
        } catch (Exception ex) {
            log.debug("Failed to persist lastResolvedTargets for conversationId={}: {}", conversationId, ex.getMessage());
        }
    }

    private void collectPinnedTargetUpdates(PipelineContext context,
                                            long turnIndex,
                                            Map<String, Object> updates) {
        if (context == null
            || updates == null
            || properties == null
            || properties.getPinnedTargetPersistence() == null) {
            return;
        }
        ChatSessionProperties.PinnedTargetPersistence persistence = properties.getPinnedTargetPersistence();
        if (!persistence.isEnabled()) {
            return;
        }
        boolean requestHasAttachments = context.getOrchestrationContext() != null
            && context.getOrchestrationContext().getAttachmentsNormalized() != null
            && !context.getOrchestrationContext().getAttachmentsNormalized().isEmpty();
        List<ResolvedTarget> actionResultTargets = extractPinnedTargetsFromActionResult(context);
        boolean hasActionResultTargets = actionResultTargets != null && !actionResultTargets.isEmpty();

        // Only persist pinned targets when they are fresh (request attachments or explicit action result targets),
        // otherwise reuse-window TTL would be extended indefinitely.
        if (!requestHasAttachments && !hasActionResultTargets) {
            return;
        }

        List<ResolvedTarget> targets = mergePinnedTargetsForPersistence(
            hasActionResultTargets ? actionResultTargets : List.of(),
            requestHasAttachments ? context.getResolvedTargets() : List.of(),
            persistence.isStoreIdlessTargets()
        );
        if (targets == null || targets.isEmpty()) {
            return;
        }

        int maxTargets = persistence.getMaxTargets() > 0 ? persistence.getMaxTargets() : RESOLVED_TARGETS_MAX;
        int maxContentChars = Math.max(0, persistence.getMaxContentChars());
        int maxMetadataEntries = Math.max(0, persistence.getMaxMetadataEntries());
        int maxMetadataValueChars = Math.max(0, persistence.getMaxMetadataValueChars());
        boolean storeIdlessTargets = persistence.isStoreIdlessTargets();

        List<Map<String, Object>> stored = new ArrayList<>();
        for (ResolvedTarget target : targets) {
            if (stored.size() >= maxTargets) {
                break;
            }
            if (target == null) {
                continue;
            }

            boolean hasId = StringUtils.hasText(target.getId());
            if (!hasId && !storeIdlessTargets) {
                continue;
            }

            boolean hasContentText = StringUtils.hasText(target.getContentText());
            boolean hasMetadata = target.getMetadata() != null && !target.getMetadata().isEmpty();
            if (!hasId && !hasContentText && !hasMetadata) {
                continue;
            }

            Map<String, Object> entry = new LinkedHashMap<>();
            if (hasId) {
                entry.put(TARGET_REF_KEY_ID, target.getId().trim());
            }
            if (StringUtils.hasText(target.getVectorSpace())) {
                entry.put(TARGET_REF_KEY_VECTOR_SPACE, target.getVectorSpace().trim());
            }
            if (hasContentText) {
                String contentText = target.getContentText();
                boolean truncated = target.isContentTextTruncated();
                if (maxContentChars > 0 && contentText.length() > maxContentChars) {
                    contentText = contentText.substring(0, maxContentChars).trim();
                    truncated = true;
                }
                entry.put(TARGET_REF_KEY_CONTENT_TEXT, contentText);
                entry.put(TARGET_REF_KEY_CONTENT_TEXT_TRUNCATED, truncated);
            }
            if (hasMetadata) {
                Map<String, String> targetMetadata = target.getMetadata();
                LinkedHashMap<String, String> safe = new LinkedHashMap<>();
                for (Map.Entry<String, String> metaEntry : targetMetadata.entrySet()) {
                    if (safe.size() >= maxMetadataEntries) {
                        break;
                    }
                    if (metaEntry == null || !StringUtils.hasText(metaEntry.getKey()) || !StringUtils.hasText(metaEntry.getValue())) {
                        continue;
                    }
                    String key = metaEntry.getKey().trim();
                    String value = metaEntry.getValue().trim();
                    if (key.isEmpty() || value.isEmpty()) {
                        continue;
                    }
                    if (maxMetadataValueChars > 0 && value.length() > maxMetadataValueChars) {
                        value = value.substring(0, maxMetadataValueChars);
                    }
                    safe.put(key, value);
                }
                if (!safe.isEmpty()) {
                    entry.put(TARGET_REF_KEY_METADATA, Collections.unmodifiableMap(safe));
                }
            }
            if (target.getSource() != null) {
                entry.put(TARGET_REF_KEY_ORIGIN_SOURCE, target.getSource().name());
            }
            entry.put(TARGET_REF_KEY_STORED_AT_TURN_INDEX, turnIndex);
            stored.add(Collections.unmodifiableMap(entry));
        }

        if (stored.isEmpty()) {
            return;
        }

        updates.put(SESSION_META_KEY_LAST_RESOLVED_TARGETS, Collections.unmodifiableList(stored));
        updates.put(SESSION_META_KEY_LAST_RESOLVED_TARGETS_TURN_INDEX, turnIndex);
    }

    private long legacyTurnIndex(String conversationId, String ownerId) {
        try {
            var session = chatSessionService.getSession(conversationId, ownerId);
            return session != null && session.getTurns() != null ? session.getTurns().size() : 0L;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private long canonicalTurnIndex(PipelineContext context) {
        if (context != null
            && context.getOrchestrationContext() != null
            && context.getOrchestrationContext().getApprovedConversationSnapshot() != null) {
            return context.getOrchestrationContext().getApprovedConversationSnapshot().sourceTurnCount() + 1L;
        }
        return 1L;
    }

    private ConversationScope toControlScope(ConversationStateScope scope) {
        return new ConversationScope(
            scope.tenantId(),
            scope.deploymentId(),
            scope.conversationId(),
            scope.ownerId()
        );
    }

    private List<ResolvedTarget> mergePinnedTargetsForPersistence(List<ResolvedTarget> writeTargets,
                                                                 List<ResolvedTarget> attachmentTargets,
                                                                 boolean storeIdlessTargets) {
        if ((writeTargets == null || writeTargets.isEmpty()) && (attachmentTargets == null || attachmentTargets.isEmpty())) {
            return List.of();
        }

        List<ResolvedTarget> merged = new ArrayList<>();
        Set<String> seen = new java.util.LinkedHashSet<>();

        java.util.function.Consumer<ResolvedTarget> add = target -> {
            if (target == null) {
                return;
            }
            String key = identityKey(target, storeIdlessTargets);
            if (!StringUtils.hasText(key)) {
                return;
            }
            if (seen.add(key)) {
                merged.add(target);
            }
        };

        if (writeTargets != null) {
            for (ResolvedTarget target : writeTargets) {
                add.accept(target);
            }
        }
        if (attachmentTargets != null) {
            for (ResolvedTarget target : attachmentTargets) {
                add.accept(target);
            }
        }

        return merged.isEmpty() ? List.of() : Collections.unmodifiableList(merged);
    }

    private String identityKey(ResolvedTarget target, boolean storeIdlessTargets) {
        if (target == null) {
            return null;
        }

        String vectorSpace = StringUtils.hasText(target.getVectorSpace()) ? target.getVectorSpace().trim() : "";
        String id = StringUtils.hasText(target.getId()) ? target.getId().trim() : null;
        if (StringUtils.hasText(id)) {
            return vectorSpace + "|id|" + id;
        }

        if (!storeIdlessTargets) {
            return null;
        }

        String contentText = StringUtils.hasText(target.getContentText()) ? target.getContentText().trim() : null;
        if (!StringUtils.hasText(contentText)) {
            Map<String, String> metadata = target.getMetadata();
            if (metadata != null && !metadata.isEmpty()) {
                contentText = metadata.entrySet().stream()
                    .filter(Objects::nonNull)
                    .filter(e -> StringUtils.hasText(e.getKey()) && StringUtils.hasText(e.getValue()))
                    .sorted(Comparator.comparing(Map.Entry::getKey))
                    .map(e -> e.getKey().trim() + "=" + e.getValue().trim())
                    .reduce((a, b) -> a + "," + b)
                    .orElse(null);
            }
        }
        if (!StringUtils.hasText(contentText)) {
            return null;
        }

        return vectorSpace + "|content|" + contentText;
    }

    private List<ResolvedTarget> extractPinnedTargetsFromActionResult(PipelineContext context) {
        if (context == null || context.getIntentResult() == null || context.getIntentResult().getData() == null) {
            return List.of();
        }

        OrchestrationResult result = context.getIntentResult();
        Map<String, Object> data = result.getData();
        List<ActionResult> actionResults = new ArrayList<>();
        if (result.getType() == OrchestrationResultType.ACTION_EXECUTED) {
            ActionResult direct = coerceActionResult(data.get(RESULT_DATA_KEY_ACTION_RESULT));
            if (direct != null) {
                actionResults.add(direct);
            }
        }
        if ((result.getType() == OrchestrationResultType.INFORMATION_PROVIDED
                || result.getType() == OrchestrationResultType.ACTION_EXECUTED)
            && result.getInternalPinnedTargets() != null
            && !result.getInternalPinnedTargets().isEmpty()) {
            actionResults.add(ActionResult.builder()
                .success(true)
                .pinnedTargets(result.getInternalPinnedTargets())
                .build());
        }
        if (actionResults.isEmpty()) {
            return List.of();
        }

        List<ResolvedTarget> targets = new ArrayList<>();
        Set<String> seen = new java.util.LinkedHashSet<>();
        for (ActionResult actionResult : actionResults) {
            if (actionResult == null || !actionResult.isSuccess()
                || actionResult.getPinnedTargets() == null || actionResult.getPinnedTargets().isEmpty()) {
                continue;
            }
            for (ai.fabric.intent.action.ActionTargetRef ref : actionResult.getPinnedTargets()) {
                if (targets.size() >= RESOLVED_TARGETS_MAX) {
                    break;
                }
                if (ref == null || !StringUtils.hasText(ref.id())) {
                    continue;
                }
                String vectorSpace = StringUtils.hasText(ref.vectorSpace()) ? ref.vectorSpace().trim() : null;
                String key = (vectorSpace != null ? vectorSpace : "") + "\u0000" + ref.id().trim();
                if (!seen.add(key)) {
                    continue;
                }
                targets.add(ResolvedTarget.builder()
                    .id(ref.id().trim())
                    .vectorSpace(vectorSpace)
                    .contentText(StringUtils.hasText(ref.contentText()) ? ref.contentText().trim() : null)
                    .metadata(ref.metadata() != null ? ref.metadata() : Map.of())
                    .source(ai.fabric.intent.orchestration.targets.ResolvedTargetSource.ACTION_RESULT_ITEMS)
                    .build());
            }
            if (targets.size() >= RESOLVED_TARGETS_MAX) {
                break;
            }
        }

        return targets.isEmpty() ? List.of() : Collections.unmodifiableList(targets);
    }

    private String coerceToString(Object value) {
        if (value instanceof String str) {
            return str;
        }
        return value != null ? value.toString() : null;
    }

    private Map<String, String> coerceToStringMap(Object value) {
        if (!(value instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }

        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry == null || entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            String key = String.valueOf(entry.getKey());
            String val = String.valueOf(entry.getValue());
            if (!StringUtils.hasText(key) || !StringUtils.hasText(val)) {
                continue;
            }
            out.put(key, val);
        }

        return out.isEmpty() ? Map.of() : Collections.unmodifiableMap(out);
    }

    private boolean shouldRecordAfterTermination(PipelineContext context) {
        if (context == null) {
            return false;
        }
        if (!context.isShouldTerminate()) {
            return true;
        }
        if (context.getEarlyTerminationResult() == null || context.getEarlyTerminationResult().getType() == null) {
            return false;
        }
        OrchestrationResult result = context.getEarlyTerminationResult();
        return isSuccessfulConversationalWorkflow(context)
            || result.getType() == OrchestrationResultType.CLARIFICATION_REQUIRED
            || (result.getType() == OrchestrationResultType.INFORMATION_PROVIDED
                && result.isSuccess()
                && ((result.getData() != null && Boolean.TRUE.equals(result.getData().get("actionDraftCancelled")))
                    || (result.getMetadata() != null
                        && "AVAILABLE_CONTEXT_RECOVERY".equals(result.getMetadata().get("answerSource")))));
    }

    private boolean isSuccessfulConversationalWorkflow(PipelineContext context) {
        OrchestrationResult result = context.getIntentResult();
        var orchestration = context.getOrchestrationContext();
        var workflow = orchestration == null ? null : orchestration.getWorkflowExecution();
        return workflow != null && workflow.authority().continueWithinRequest()
            && workflow.authority().conversationalConfirmation()
            && result != null && result.isSuccess()
            && (result.getType() == OrchestrationResultType.INFORMATION_PROVIDED
                || result.getType() == OrchestrationResultType.ACTION_EXECUTED);
    }

    private String sanitizedMessage(PipelineContext context) {
        Map<String, Object> sanitizedPayload = context.getSanitizedPayload();
        if (sanitizedPayload != null) {
            Object message = sanitizedPayload.get("message");
            if (message instanceof String text && StringUtils.hasText(text)) {
                return text;
            }
        }
        return context.getIntentResult() != null ? context.getIntentResult().getMessage() : null;
    }

    private Map<String, Object> buildTurnMetadata(PipelineContext context) {
        if (context == null) {
            return Map.of();
        }

        OrchestrationResult result = context.getIntentResult();
        if (result == null || result.getType() == null) {
            return Map.of();
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(TURN_META_KEY_RESULT_TYPE, result.getType().name());

        if (result.getType() == OrchestrationResultType.ACTION_EXECUTED
            || result.getType() == OrchestrationResultType.ACTION_DENIED
            || result.getType() == OrchestrationResultType.ERROR) {
            Map<String, Object> data = result.getData();
            if (data != null && !data.isEmpty()) {
                Object action = data.get("action");
                if (action instanceof String actionName && StringUtils.hasText(actionName)) {
                    metadata.put(TURN_META_KEY_ACTION, actionName);
                }

                ActionResult actionResult = coerceActionResult(data.get("actionResult"));
                if (actionResult != null) {
                    metadata.put(TURN_META_KEY_ACTION_SUCCESS, actionResult.isSuccess());
                    Map<String, Object> actionRefs = extractActionRefs(actionResult.getData());
                    if (!actionRefs.isEmpty()) {
                        metadata.put(TURN_META_KEY_ACTION_REFS, actionRefs);
                    }
                }
            }
        }

        if (result.getType() == OrchestrationResultType.INFORMATION_PROVIDED) {
            Map<String, Object> workingSet = extractWorkingSet(result);
            if (!workingSet.isEmpty()) {
                metadata.put(TURN_META_KEY_WORKING_SET, workingSet);
            }
        }

        return Collections.unmodifiableMap(metadata);
    }

    private ActionResult coerceActionResult(Object value) {
        if (value instanceof ActionResult result) {
            return result;
        }
        return null;
    }

    private Map<String, Object> extractActionRefs(ActionPayload payload) {
        if (payload == null) {
            return Map.of();
        }

        Map<String, Object> map;
        try {
            map = payload.toMap();
        } catch (Exception ex) {
            return Map.of();
        }

        if (map == null || map.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> refs = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (refs.size() >= ACTION_REFS_MAX_FIELDS) {
                break;
            }

            if (entry == null || !StringUtils.hasText(entry.getKey())) {
                continue;
            }

            Object value = entry.getValue();
            if (value == null) {
                continue;
            }

            if (value instanceof Number || value instanceof Boolean) {
                refs.put(entry.getKey(), value);
                continue;
            }

            if (value instanceof String text) {
                String trimmed = text.trim();
                if (isSafeRefString(trimmed)) {
                    refs.put(entry.getKey(), trimmed);
                }
            }
        }

        return Collections.unmodifiableMap(refs);
    }

    private Map<String, Object> extractWorkingSet(OrchestrationResult result) {
        if (result == null || result.getData() == null || result.getData().isEmpty()) {
            return Map.of();
        }

        Object ragValue = result.getData().get("ragResponse");
        if (!(ragValue instanceof RAGResponse ragResponse)) {
            return Map.of();
        }

        List<RAGResponse.RAGDocument> documents = ragResponse.getDocuments();
        if (documents == null || documents.isEmpty()) {
            return Map.of();
        }

        String fallbackVectorSpace = normalizeVectorSpace(ragResponse.getEntityType());
        boolean fallbackSingle = StringUtils.hasText(fallbackVectorSpace) && fallbackVectorSpace.indexOf(',') < 0;

        List<Map<String, Object>> refs = new java.util.ArrayList<>();
        java.util.Set<String> vectorSpaces = new java.util.LinkedHashSet<>();

        for (RAGResponse.RAGDocument doc : documents) {
            if (refs.size() >= WORKING_SET_MAX_DOCS) {
                break;
            }
            if (doc == null || !StringUtils.hasText(doc.getId())) {
                continue;
            }
            String id = doc.getId().trim();
            if (!isSafeRefString(id)) {
                continue;
            }

            String vectorSpace = null;
            Map<String, Object> docMeta = doc.getMetadata();
            if (docMeta != null) {
                Object vs = docMeta.get("vectorSpace");
                if (vs instanceof String vsText) {
                    vectorSpace = normalizeVectorSpace(vsText);
                }
            }
            if (!StringUtils.hasText(vectorSpace) && fallbackSingle) {
                vectorSpace = fallbackVectorSpace;
            }

            if (StringUtils.hasText(vectorSpace) && isSafeRefString(vectorSpace)) {
                vectorSpaces.add(vectorSpace);
            } else {
                vectorSpace = null;
            }

            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("id", id);
            if (vectorSpace != null) {
                ref.put("vectorSpace", vectorSpace);
            }
            if (doc.getScore() != null) {
                ref.put("score", doc.getScore());
            }

            Map<String, Object> safeMeta = extractWorkingSetMetadata(docMeta);
            if (!safeMeta.isEmpty()) {
                ref.put("metadata", safeMeta);
            }
            refs.add(Collections.unmodifiableMap(ref));
        }

        if (refs.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> workingSet = new LinkedHashMap<>();
        workingSet.put("vectorSpacesUsed", List.copyOf(vectorSpaces));
        workingSet.put("topDocumentRefs", Collections.unmodifiableList(refs));
        workingSet.put("documentsCount", documents.size());
        return Collections.unmodifiableMap(workingSet);
    }

    private Map<String, Object> extractWorkingSetMetadata(Map<String, Object> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> safe = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : metadata.entrySet()) {
            if (safe.size() >= 8) {
                break;
            }
            if (entry == null || !StringUtils.hasText(entry.getKey())) {
                continue;
            }
            String key = entry.getKey().trim();
            if (key.isEmpty() || key.length() > 40) {
                continue;
            }
            if ("vectorSpace".equalsIgnoreCase(key)) {
                continue;
            }

            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof Number || value instanceof Boolean) {
                safe.put(key, value);
                continue;
            }
            if (value instanceof String text) {
                String trimmed = text.trim();
                if (isSafeRefString(trimmed)) {
                    safe.put(key, trimmed);
                }
            }
        }

        return safe.isEmpty() ? Map.of() : Collections.unmodifiableMap(safe);
    }

    private String normalizeVectorSpace(String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        trimmed = trimmed.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private boolean isSafeRefString(String value) {
        if (!StringUtils.hasText(value)) {
            return false;
        }
        if (value.length() > ACTION_REFS_MAX_STRING_LENGTH) {
            return false;
        }
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            return false;
        }
        // Avoid storing probable PII (emails) and free-form text in prompt context.
        if (value.indexOf('@') >= 0) {
            return false;
        }
        // Treat identifier-like strings as safe; free-form text with spaces is not.
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private String redactIfPossible(String originalQuery) {
        if (!StringUtils.hasText(originalQuery)) {
            return originalQuery;
        }
        PIIDetectionService service = piiDetectionService != null ? piiDetectionService.getIfAvailable() : null;
        if (service == null) {
            return originalQuery;
        }

        PIIDetectionResult analysis;
        try {
            analysis = service.analyze(originalQuery);
        } catch (Exception ex) {
            return originalQuery;
        }

        if (analysis == null || !analysis.isPiiDetected()) {
            return originalQuery;
        }

        String processed = analysis.getProcessedQuery();
        if (StringUtils.hasText(processed) && !processed.equals(originalQuery)) {
            return processed;
        }

        if (analysis.getDetections() == null || analysis.getDetections().isEmpty()) {
            return originalQuery;
        }

        return redact(originalQuery, analysis.getDetections());
    }

    private String redact(String original, List<PIIDetection> detections) {
        if (!StringUtils.hasText(original) || detections == null || detections.isEmpty()) {
            return original;
        }

        StringBuilder builder = new StringBuilder(original);
        detections.stream()
            .filter(d -> d != null && StringUtils.hasText(d.getMaskedValue()))
            .sorted(Comparator.comparingInt((PIIDetection d) -> d.getStartIndex()).reversed())
            .forEach(detection -> {
                int start = Math.max(0, Math.min(detection.getStartIndex(), builder.length()));
                int end = Math.max(start, Math.min(detection.getEndIndex(), builder.length()));
                builder.replace(start, end, detection.getMaskedValue());
            });
        return builder.toString();
    }
}
