package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static ai.fabric.intent.orchestration.workflow.ExternalDecision.Option.*;
import static org.assertj.core.api.Assertions.*;

class ExternalSpecialistTurnTest {
    final Instant now = BoundedWorkflowRunnerTest.NOW;
    final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    final WorkflowPolicy policy = new WorkflowPolicy(true,8,3,16,3,Duration.ofMinutes(2),
        new WorkflowGoalPolicy(true,Duration.ofMinutes(10),Duration.ZERO,8,4,List.of()));
    final Request request = new Request("work","request","authority","definition",now.plusSeconds(600),false);
    final ExternalDecision.ResultRef latest = new ExternalDecision.ResultRef("item",2);
    final List<String> refs = List.of("observed");
    final ExternalDecision.Offer offer = new ExternalDecision.Offer(List.of(FOLLOW_UP,FINISH),List.of(latest),11);
    final Map<String,Object> discovery = Map.of("option","FOLLOW_UP","instruction","Independent path",
        "resultRefs",List.of(),"evidenceRefs",refs);
    final BoundedWorkflowRunnerTest.Store store = new BoundedWorkflowRunnerTest.Store() {
        public boolean externalGoal() { return true; }
    };
    ExternalSpecialistTurn turn(ExternalDecision.Offer options) {
        return new ExternalSpecialistTurn("review","Specialist policy","Approved guidance","Approved task",
            "Untrusted text",refs,options,now.plusSeconds(30),"write");
    }
    class Direct extends BoundedWorkflowRunnerTest.Fixture {
        final List<Map<String,Object>> commands = new ArrayList<>();
        public ExternalSpecialistTurn directSpecialistTurn() { return commands.isEmpty() ? turn(offer) : null; }
        public Map<String,Object> planSpecialist(ExternalSpecialistTurn actual, WorkflowCheckpoint state,
                                                 WorkflowAllowance allowance) {
            assertThat(actual).isEqualTo(turn(offer));
            allowance.modelCall();
            return discovery;
        }
        public Outcome invoke(WorkflowCheckpoint.Step step, WorkflowAllowance allowance) {
            assertThat(step.action()).isEqualTo("write");
            commands.add(step.parameters());
            return new Outcome(WorkflowCheckpoint.Effect.EXECUTED,Map.of("receipt","verified"),null,false);
        }
    }
    @Test void directKeepsOneGovernedActionAndReturnsItsOwnReportWithoutDelegation() {
        var host = new Direct();
        var result = new BoundedWorkflowRunner(store,clock).run(request,policy,(checkpoint,allowance) -> {
            assertThat(host.commands).containsExactly(discovery);
            allowance.modelCall();
            return new Decision(DecisionType.COMPLETE,null,null,"Direct report",null);
        },host);
        assertThat(result.message()).isEqualTo("Direct report");
        assertThat(result.state()).isEqualTo(WorkflowCheckpoint.State.COMPLETE);
        assertThat(result.usage()).isEqualTo(new WorkflowAllowance.Usage(1,1,2,0));
        assertThat(result.steps()).singleElement().satisfies(s -> assertThat(s.assignment()).isFalse());
    }
    @Test void decisionArrivingAtTheDeadlineCannotDispatch() {
        var moving = new Clock() {
            Instant time = now;
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
            public Instant instant() { return time; }
        };
        var host = new Direct() {
            public Map<String,Object> planSpecialist(ExternalSpecialistTurn t, WorkflowCheckpoint c, WorkflowAllowance a) {
                var result = super.planSpecialist(t,c,a);
                moving.time = t.deadline();
                return result;
            }
        };
        var result = new BoundedWorkflowRunner(store,moving).run(request,policy,(c,a) -> {
            throw new AssertionError("Must not ask the caller to steer");
        },host);
        assertThat(host.commands).isEmpty();
        assertThat(result.stopCode()).isEqualTo("WORKFLOW_DEADLINE_EXCEEDED");
        assertThat(result.usage()).isEqualTo(new WorkflowAllowance.Usage(0,0,1,0));
    }
    @Test void onlyOfferSpecificShapesAndSafeErrorsReachTheSpecialist() {
        var orientation = turn(new ExternalDecision.Offer(List.of(ADVANCE),List.of(),12));
        assertThat(orientation.systemPrompt()).contains("ADVANCE").doesNotContain("FOLLOW_UP","FINISH","Untrusted text");
        var recheck = turn(new ExternalDecision.Offer(List.of(FOLLOW_UP,FINISH),List.of(latest),0));
        assertThat(recheck.systemPrompt()).contains("FOLLOW_UP","FINISH").doesNotContain("ADVANCE","\"resultRefs\":[]");
        assertThatThrownBy(() -> recheck.validate(discovery)).hasMessageContaining("current resultRefs");
        var bad = new LinkedHashMap<>(discovery);
        bad.put("resultRefs",List.of(Map.of("ref","private-value","revision",1)));
        assertThatThrownBy(() -> turn(offer).validate(bad)).hasMessageNotContaining("private-value")
            .hasMessageContaining("current ref/revision");
        bad.remove("resultRefs");
        assertThatThrownBy(() -> turn(offer).validate(bad)).hasMessageContaining("explicit empty array");
        assertThatThrownBy(() -> turn(offer).validate(Map.of("option","FINISH","evidenceRefs",refs,"instruction","x")))
            .hasMessageContaining("only").hasMessageNotContaining("instruction");
        assertThatThrownBy(() -> turn(offer).validate(Map.of("option","FINISH","evidenceRefs",List.of("foreign"))))
            .hasMessageContaining("current evidenceRefs").hasMessageNotContaining("foreign");
    }
}
