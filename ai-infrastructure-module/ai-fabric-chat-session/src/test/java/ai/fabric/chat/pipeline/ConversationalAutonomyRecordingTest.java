package ai.fabric.chat.pipeline;

import ai.fabric.chat.config.ChatSessionProperties;
import ai.fabric.chat.control.*;
import ai.fabric.chat.domain.ChatSession;
import ai.fabric.chat.service.ChatSessionService;
import ai.fabric.execution.context.*;
import ai.fabric.intent.action.ActionTargetRef;
import ai.fabric.intent.orchestration.*;
import ai.fabric.intent.orchestration.conversation.*;
import ai.fabric.intent.orchestration.pipeline.PipelineContext;
import ai.fabric.intent.orchestration.request.*;
import ai.fabric.intent.orchestration.workflow.WorkflowExecution;
import ai.fabric.privacy.pii.PIIDetectionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ConversationalAutonomyRecordingTest {
    private final ChatSessionService sessions = mock(ChatSessionService.class);
    private final ChatSessionProperties properties = new ChatSessionProperties();
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PIIDetectionService> pii = mock(ObjectProvider.class);

    ConversationalAutonomyRecordingTest() {
        properties.setEnabled(true);
    }

    private WorkflowExecution conversationExecution() {
        var execution = mock(WorkflowExecution.class);
        var authority = mock(WorkflowExecution.Authority.class);
        when(execution.authority()).thenReturn(authority);
        when(authority.continueWithinRequest()).thenReturn(true);
        when(authority.conversationalConfirmation()).thenReturn(true);
        return execution;
    }

    private OrchestrationResult answer(OrchestrationResultType type) {
        var data = new LinkedHashMap<String, Object>();
        data.put("workflow", Map.of("state", "COMPLETE", "steps", List.of(Map.of(
            "operationId", "operation-1", "effect", "EXECUTED", "write", type == OrchestrationResultType.ACTION_EXECUTED))));
        data.put("unapprovedRawReference", "not-a-target");
        if (type == OrchestrationResultType.ACTION_EXECUTED) {
            data.put("actions", List.of(Map.of("action", "submit_request", "actionExecutionId", "operation-1",
                "actionResult", Map.of("success", true, "data", Map.of("requestReference", "request-1")))));
        }
        return OrchestrationResult.builder().type(type).success(true).message("Approved result")
            .data(data)
            .internalPinnedTargets(List.of(new ActionTargetRef(
                "record-1", "catalogue", "Approved item", Map.of("label", "Approved item"))))
            .build();
    }

    private PipelineContext legacy(OrchestrationResult result) {
        when(sessions.getSession("conversation-1", "owner-1")).thenReturn(ChatSession.builder()
            .id("conversation-1").ownerId("owner-1").turns(List.of()).build());
        return PipelineContext.from("Show that item", OrchestrationContext.builder()
            .userId("owner-1").conversationId("conversation-1").workflowExecution(conversationExecution()).build())
            .terminate(result);
    }

    @Test
    void recordsSuccessfulReadAndRetainsOnlyApprovedReferences() {
        var context = legacy(answer(OrchestrationResultType.INFORMATION_PROVIDED));
        var recorder = new ConversationRecordingStep(sessions, properties, pii);
        assertThat(recorder.shouldSkip(context)).isFalse();
        recorder.process(context);
        verify(sessions).recordTurn(eq("conversation-1"), eq("owner-1"), eq("Show that item"), eq("Approved result"), anyMap());
        verify(sessions).mergeSessionMetadata(eq("conversation-1"), eq("owner-1"), argThat(this::hasOnlyApprovedReference));
    }

    @Test
    void recordsExecutedWriteWithoutNeedingItsRawActionResultEnvelope() {
        var context = legacy(answer(OrchestrationResultType.ACTION_EXECUTED));
        var recorder = new ConversationRecordingStep(sessions, properties, pii);
        assertThat(recorder.shouldSkip(context)).isFalse();
        var result = recorder.process(context);
        assertThat(result.getIntentResult()).isSameAs(context.getIntentResult());
        verify(sessions).mergeSessionMetadata(eq("conversation-1"), eq("owner-1"), argThat(this::hasOnlyApprovedReference));
    }

    @Test
    void publicMetadataCannotAdmitAnUnboundOrPrivateWorkflowResult() {
        var actor = OrchestrationContext.builder().userId("owner-1").conversationId("conversation-1").build();
        var context = PipelineContext.from("Show that item", actor)
            .withMetadata("conversationalAutonomy", Map.of("enabled", true))
            .terminate(answer(OrchestrationResultType.INFORMATION_PROVIDED));
        var recorder = new ConversationRecordingStep(sessions, properties, pii);
        assertThat(recorder.shouldSkip(context)).isTrue();
        var privateExecution = conversationExecution();
        when(privateExecution.authority().conversationalConfirmation()).thenReturn(false);
        actor.setWorkflowExecution(privateExecution);
        assertThat(recorder.shouldSkip(context)).isTrue();
        recorder.process(context);
        verifyNoInteractions(sessions);
    }

    @Test
    void neverPersistsErrorsOrFailedAnswersFromAnAdmittedWorkflow() {
        var recorder = new ConversationRecordingStep(sessions, properties, pii);
        for (var type : List.of(OrchestrationResultType.ERROR, OrchestrationResultType.ACTION_DENIED)) {
            var context = legacy(answer(type));
            assertThat(recorder.shouldSkip(context)).isTrue();
            recorder.process(context);
        }
        var failed = answer(OrchestrationResultType.INFORMATION_PROVIDED);
        failed.setSuccess(false);
        var context = legacy(failed);
        assertThat(recorder.shouldSkip(context)).isTrue();
        recorder.process(context);
        verify(sessions, never()).recordTurn(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sessions, never()).mergeSessionMetadata(anyString(), anyString(), anyMap());
    }

    @Test
    void canonicalStateRetainsApprovedReferenceWithoutWritingLegacyHistory() {
        var fixture = canonical("owner-1", 0L);
        var result = new ConversationRecordingStep(sessions, properties, pii, fixture.gateway()).process(fixture.context());
        assertThat(result.getIntentResult().isSuccess()).isTrue();
        assertThat(fixture.gateway().orchestrationState(fixture.scope(), 0L)).get().satisfies(state ->
            assertThat(hasOnlyApprovedReference(state.metadata())).isTrue());
        var previous = fixture.context().getOrchestrationRequest();
        var followupActor = previous.orchestrationContext().toBuilder()
            .approvedConversationSnapshot(new ApprovedConversationSnapshot("turn-2", "owner-1", "conversation-1",
                "public-chat", "b".repeat(64), 1L, List.of(), Instant.now())).build();
        var followup = PipelineContext.from(new OrchestrationRequest("Show its details", followupActor,
            previous.trustedExecutionContext(), ConversationPersistencePolicy.READ_ONLY, null, null, null,
            OrchestrationRequestPurpose.GENERAL, OrchestrationIntentPolicy.MODEL_DIRECTED, previous.conversationStateBinding()));
        var seeded = new WorkingSetTargetSeedingStep(sessions, properties, fixture.gateway()).seedForWorkflow(followup);
        assertThat(seeded.getResolvedTargets()).singleElement().satisfies(target -> {
            assertThat(target.getId()).isEqualTo("record-1");
            assertThat(target.getVectorSpace()).isEqualTo("catalogue");
        });
        verifyNoInteractions(sessions);
    }

    @Test
    void foreignOwnerBindingCannotPersistApprovedReferences() {
        var fixture = canonical("other-owner", 0L);
        var result = new ConversationRecordingStep(sessions, properties, pii, fixture.gateway()).process(fixture.context());
        assertThat(result.getIntentResult().isSuccess()).isFalse();
        assertThat(result.getIntentResult().getErrorCode()).isEqualTo("CONVERSATION_STATE_PERSISTENCE_FAILED");
        assertThat(fixture.gateway().orchestrationState(fixture.scope(), 0L)).isEmpty();
        verifyNoInteractions(sessions);
    }

    @Test
    void staleControlEpochCannotPersistOrFallBackToLegacyHistory() {
        var fixture = canonical("owner-1", 0L);
        fixture.gateway().transition(new ConversationControlCommand(fixture.scope(), ConversationControlCommandType.REQUEST_HUMAN,
            0L, "handover-1", "owner-1", "USER_REQUESTED_HUMAN", "handover-1", "inbox-1"));
        var result = new ConversationRecordingStep(sessions, properties, pii, fixture.gateway()).process(fixture.context());
        assertThat(result.getIntentResult().isSuccess()).isFalse();
        assertThat(result.getIntentResult().getErrorCode()).isEqualTo("CONVERSATION_STATE_PERSISTENCE_FAILED");
        assertThatThrownBy(() -> fixture.gateway().orchestrationState(fixture.scope(), 1L))
            .isInstanceOf(ConversationControlViolationException.class);
        verifyNoInteractions(sessions);
    }

    @Test
    void completedWriteKeepsItsReceiptWhenTheControlEpochChanged() {
        var fixture = canonical("owner-1", 0L);
        var executed = answer(OrchestrationResultType.ACTION_EXECUTED);
        var input = fixture.context().terminate(executed);
        fixture.gateway().transition(new ConversationControlCommand(fixture.scope(), ConversationControlCommandType.REQUEST_HUMAN,
            0L, "handover-write", "owner-1", "USER_REQUESTED_HUMAN", "handover-write", "inbox-1"));
        var result = new ConversationRecordingStep(sessions, properties, pii, fixture.gateway()).process(input);
        assertThat(result.getIntentResult().getType()).isEqualTo(OrchestrationResultType.ACTION_EXECUTED);
        assertThat(result.getIntentResult().isSuccess()).isTrue();
        assertThat(result.getIntentResult().getData()).isEqualTo(executed.getData());
        assertThat(result.getIntentResult().getMetadata()).containsEntry("conversationStatePersistenceFailed", true);
        assertThat(result.getEarlyTerminationResult()).isSameAs(result.getIntentResult());
        assertThatThrownBy(() -> fixture.gateway().orchestrationState(fixture.scope(), 1L))
            .isInstanceOf(ConversationControlViolationException.class);
        verifyNoInteractions(sessions);
    }

    @Test
    void explicitNeverPersistStillOverridesAnAdmittedWorkflow() {
        var context = legacy(answer(OrchestrationResultType.INFORMATION_PROVIDED));
        var request = new OrchestrationRequest("Show that item", context.getOrchestrationContext(), null, ConversationPersistencePolicy.NEVER);
        var input = PipelineContext.from(request).terminate(context.getIntentResult());
        new ConversationRecordingStep(sessions, properties, pii).process(input);
        verify(sessions, never()).recordTurn(anyString(), anyString(), anyString(), anyString(), anyMap());
        verify(sessions, never()).mergeSessionMetadata(anyString(), anyString(), anyMap());
    }

    private boolean hasOnlyApprovedReference(Map<String, Object> metadata) {
        Object value = metadata.get("lastResolvedTargets");
        return value instanceof List<?> refs && refs.size() == 1 && refs.getFirst() instanceof Map<?, ?> ref
            && "record-1".equals(ref.get("id")) && "catalogue".equals(ref.get("vectorSpace"));
    }

    private Fixture canonical(String boundOwner, long epoch) {
        var datasource = new JdbcDataSource();
        datasource.setURL("jdbc:h2:mem:autonomy-recording-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var gateway = new DefaultConversationControlGateway(new JdbcConversationControlStore(datasource, new ObjectMapper(), true),
            Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC));
        var scope = new ConversationScope("tenant-1", "brain-1", "conversation-1", "owner-1");
        gateway.status(scope);
        var actor = OrchestrationContext.builder().userId("owner-1").conversationId("conversation-1")
            .workflowExecution(conversationExecution()).approvedConversationSnapshot(new ApprovedConversationSnapshot(
                "turn-1", "owner-1", "conversation-1", "public-chat", "a".repeat(64), 0L, List.of(), Instant.now())).build();
        var request = new OrchestrationRequest("Show that item", actor,
            new TrustedExecutionContext(new ExecutionPrincipal("runtime", ExecutionPrincipalType.SERVICE), null, ExecutionSource.APPLICATION,
                "tenant-1", "brain-1", Set.of(), "correlation-1", Instant.now()),
            ConversationPersistencePolicy.READ_ONLY, null, null, null, OrchestrationRequestPurpose.GENERAL,
            OrchestrationIntentPolicy.MODEL_DIRECTED, new ConversationStateBinding("tenant-1", "brain-1", "conversation-1", boundOwner, epoch));
        return new Fixture(gateway, scope, PipelineContext.from(request).terminate(answer(OrchestrationResultType.INFORMATION_PROVIDED)));
    }

    private record Fixture(DefaultConversationControlGateway gateway, ConversationScope scope, PipelineContext context) { }
}
