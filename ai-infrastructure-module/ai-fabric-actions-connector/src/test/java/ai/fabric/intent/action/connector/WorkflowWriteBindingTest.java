package ai.fabric.intent.action.connector;

import ai.fabric.http.OutboundHttpExecutionResponse;
import ai.fabric.intent.action.ActionAccessMode;
import ai.fabric.intent.action.ActionContext;
import ai.fabric.intent.orchestration.OrchestrationContext;
import ai.fabric.intent.orchestration.workflow.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowWriteBindingTest {
    private final Instant now = Instant.parse("2026-12-01T01:02:03Z");
    private final String url = "https://connector.example/actions/execute";
    private final WorkflowWriteBinding binding = mock(WorkflowWriteBinding.class);
    private final WorkflowCheckpointStore store = mock(WorkflowCheckpointStore.class);
    private final WorkflowCheckpoint job = mock(WorkflowCheckpoint.class);
    private final AtomicInteger sends = new AtomicInteger();
    private final ActionContext context;
    private final WorkflowExecution workflow;
    private final ActionConnectorExecutor executor;
    private String response;
    private boolean lookup;

    WorkflowWriteBindingTest() {
        var props = new AIActionConnectorProperties();
        props.setBaseUrl("https://connector.example");
        props.setMaxAttempts(5);
        workflow = new WorkflowExecution(new BoundedWorkflowRunner.Request("work","r","a","d",now.plusSeconds(60),false),
            mock(WorkflowPolicy.class), store, binding);
        context = new ActionContext(OrchestrationContext.builder().workflowExecution(workflow)
            .workflowOperationId("work:step:1").build(), null);
        when(binding.requiresWriteBinding()).thenReturn(true);
        when(job.workId()).thenReturn("work");
        when(job.deadline()).thenReturn(now.plusSeconds(60));
        when(job.steps()).thenReturn(List.of(new WorkflowCheckpoint.Step("work:step:1","save",true,Map.of(),"params",
            WorkflowCheckpoint.Effect.DISPATCHING,Map.of(),null)));
        when(store.find("work")).thenReturn(Optional.of(job));
        when(binding.authorizeWrite(eq("save"),eq("work:step:1"),eq(url),anyBoolean(),anyString()))
            .thenReturn(new WorkflowWriteBinding.Permit("logical","secret-reference",now.plusSeconds(20)));
        executor = new ActionConnectorExecutor(props, request -> {
            sends.incrementAndGet();
            try {
                var body = new ObjectMapper().readTree(request.body());
                assertThat(body.has("actionId") || body.has("params") || body.has("trace")).isFalse();
                assertThat(body.at("/workflowInvocation/reference").asText()).isEqualTo("secret-reference");
                assertThat(body.at("/workflowInvocation/lookup").asBoolean()).isEqualTo(lookup);
                assertThat(body.path("idempotencyKey").asText()).isEqualTo("logical");
            } catch (java.io.IOException e) { throw new AssertionError(e); }
            if (response == null) throw new IllegalStateException("secret-reference");
            return new OutboundHttpExecutionResponse(200, response, Map.of());
        }, null, Clock.fixed(now, ZoneOffset.UTC));
    }
    private ai.fabric.intent.action.ActionResult send() {
        return executor.execute("save",ActionAccessMode.WRITE_ONLY, Map.of("reference","forged","name","A"),context);
    }
    @Test void noRetryAndNoLeakedReferenceOnLostOrUnprovedReply() {
        for (var reply : Arrays.asList(null, "{", "{\"success\":true}",
            "{\"success\":false,\"data\":{\"committed\":false}}",
            "{\"success\":true,\"workflowDisposition\":{\"operation\":\"other\",\"state\":\"EXECUTED\",\"receipt\":\"R\"}}")) {
            response = reply;
            int before = sends.get();
            assertThatThrownBy(this::send).isInstanceOf(WorkflowWriteBinding.Indeterminate.class)
                .hasMessage("WORKFLOW_WRITE_OUTCOME_UNKNOWN").hasNoCause();
            assertThat(sends).hasValue(before+1);
        }
    }
    @Test void receiptAndLookupOnlyProjectTrustedFields() {
        response = """
            {"success":true,"data":{"private":"secret-reference"},
             "workflowDisposition":{"operation":"logical","state":"EXECUTED","receipt":"receipt-A"}}
            """;
        assertThat(send().getData().toMap()).containsOnlyKeys("receipt","operationId","status");
        lookup = true;
        assertThat(executor.lookupWrite("save","work:step:1",workflow).getData().toMap()).containsEntry("receipt","receipt-A");
    }
    @Test void onlyExplicitUncommittedReceiverRejectionsCarryFieldHints() {
        response = """
            {"success":false,"workflowDisposition":{"operation":"logical","state":"REJECTED","invalidField":"name"}}
            """;
        assertThat(send().getData().toMap()).containsExactlyInAnyOrderEntriesOf(Map.of("committed",false,"invalidField","name"));
    }
    @Test void denyBeforeSendWhenLeaseActionOrPermitInvalid() {
        assertThat(executor.execute("other",ActionAccessMode.WRITE_ONLY, Map.of(),context).isSuccess()).isFalse();
        when(binding.authorizeWrite(anyString(),anyString(),anyString(),anyBoolean(),anyString()))
            .thenReturn(null).thenReturn(new WorkflowWriteBinding.Permit("logical","secret-reference",now));
        assertThat(send().isSuccess()).isFalse();
        assertThat(send().isSuccess()).isFalse();
        doThrow(new SecurityException()).when(store).verifyLease("work");
        assertThat(send().isSuccess()).isFalse();
        assertThat(sends).hasValue(0);
    }
}
