package ai.fabric.intent.orchestration.workflow;

import ai.fabric.intent.action.AIActionMetaData;
import ai.fabric.intent.action.AIActionParamSchema;
import ai.fabric.intent.action.AIActionParamType;
import ai.fabric.intent.action.ActionAccessMode;
import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.*;
import ai.fabric.intent.orchestration.workflow.WorkflowCheckpoint.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedTeamWorkflowTest {
    final Instant now = BoundedWorkflowRunnerTest.NOW;
    final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    final Request request = new Request("work", "request", "authority", "definition", now.plusSeconds(3600), false);
    final BoundedWorkflowRunnerTest.Store store = new BoundedWorkflowRunnerTest.Store();
    final BoundedWorkflowRunner runner = new BoundedWorkflowRunner(store, clock);
    final WorkflowDelegation initial = new WorkflowDelegation("orders", "Update order", null, null);
    final WorkflowPolicy quick = new WorkflowPolicy(true, 8, 3, 16, 3, Duration.ofSeconds(120));
    final WorkflowPolicy goal = new WorkflowPolicy(true, 8, 3, 16, 3, Duration.ofSeconds(120),
        new WorkflowGoalPolicy(true, Duration.ofHours(1), Duration.ZERO, 4, 3, List.of("orders", "policy")));
    final WorkflowTeamPolicy settings = new WorkflowTeamPolicy(true, 30, WorkflowTeamPolicy.Discovery.AUTOMATIC, true);
    final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    final WorkflowTeamView view = new WorkflowTeamView(mapper, settings);

    @Test void smallCataloguePreservesNestedExamplesAndRulesWhenEmptyMetadataCrossesInlineLimit() throws Exception {
        var properties = new LinkedHashMap<String,AIActionParamSchema>();
        for (int i = 0; i < 60; i++) properties.put("field" + i, AIActionParamSchema.builder()
            .name("field" + i).type(AIActionParamType.STRING).build());
        var schema = AIActionParamSchema.builder().type(AIActionParamType.OBJECT)
            .properties(properties).requiredProperties(List.of("field1"))
            .example(Map.of("field1", "sample")).build();
        var visible = List.of(AIActionMetaData.builder().name("write").accessMode(ActionAccessMode.WRITE_ONLY)
            .parameterSchemas(Map.of("item", schema)).build());
        assertThat(mapper.writeValueAsBytes(visible).length).isGreaterThan(8192);
        var authority = mock(WorkflowExecution.Authority.class);
        when(authority.requestRevision()).thenReturn("0");
        runner.run(request, quick, (work, allowance) -> {
            if (work.activeDelegation() == null) return done("review");
            var input = new LinkedHashMap<String,Object>();
            view.populate(input, work, authority, visible);
            assertThat(input).doesNotContainKey("schemaDiscovery");
            var projected = mapper.valueToTree(input).at("/actions/0/parameterSchemas/item");
            assertThat(projected.at("/example/field1").asText()).isEqualTo("sample");
            assertThat(projected.at("/requiredProperties/0").asText()).isEqualTo("field1");
            assertThat(projected.path("properties").size()).isEqualTo(60);
            return done("child");
        }, new Host());
        assertThat(schema.getProperties()).hasSize(60);
    }

    class Host extends BoundedWorkflowRunnerTest.Fixture {
        public boolean managed() { return true; }
        public boolean delegationOnly() { return true; }
        public Optional<WorkflowDelegation> initialDelegation() { return Optional.of(initial); }
        public List<WorkflowDelegationProfile> delegatedProfiles() {
            return List.of(new WorkflowDelegationProfile("orders", "hash", "Orders", List.of("read","write")),
                new WorkflowDelegationProfile("policy", "rules", "Policies", List.of("read")));
        }
        public void verifyDelegation(WorkflowDelegation task) {}
        public void verifyDelegatedAction(WorkflowDelegation task, String name, Map<String,Object> args) {}
    }
    final Host host = new Host();
    private class RemoteTeam extends Host {
        final ExternalAssignmentHost port = mock(ExternalAssignmentHost.class);
        final WorkflowDelegationProfile remote = WorkflowDelegationProfile.external("policy", "rules", "Policies");
        public ExternalAssignmentHost externalAssignments() { return port; }
        public Map<String,Object> planSpecialist(ExternalSpecialistTurn turn, WorkflowCheckpoint checkpoint, WorkflowAllowance allowance) {
            allowance.modelCall();
            return turn.offer() == null ? Map.of("instruction", "check", "evidenceRefs", turn.evidenceRefs())
                : Map.of("option","FINISH","evidenceRefs",turn.evidenceRefs());
        }
        public List<WorkflowDelegationProfile> delegatedProfiles() {
            return List.of(super.delegatedProfiles().getFirst(), remote);
        }
    }

    @Test void synchronousStoreCannotRunRemoteSpecialists() {
        var team = new RemoteTeam();
        when(team.port.eligible(team.remote)).thenReturn(true);
        assertThat(runner.run(request, goal, script(done("internal"), policy()), team).state())
            .isEqualTo(State.STOPPED);
        verify(team.port, never()).advance(any());
    }

    @Test void internalThenRemoteParkSteerAndHandBackToSameManager() {
        var team = new RemoteTeam();
        var durable = new BoundedWorkflowRunnerTest.Store() {
            public boolean acceptsExternalAssignments() { return true; }
        };
        var manager = new BoundedWorkflowRunner(durable, clock);
        var assigned = "work:step:2";
        var pending = new ExternalAssignmentHost.Receipt(assigned, 1, ExternalAssignmentHost.State.PENDING, "", List.of());
        var evidence = new ExternalAssignmentHost.Receipt(assigned, 2, ExternalAssignmentHost.State.DECISION, "trace?", List.of("trace"),
            new ExternalSpecialistTurn("policy","Policies",null,"Check","trace?",List.of("trace"),null,request.deadline(),"steer"));
        var sent = new ExternalAssignmentHost.Receipt(assigned, 3, ExternalAssignmentHost.State.PENDING, "", List.of());
        var finished = new ExternalAssignmentHost.Receipt(assigned, 4, ExternalAssignmentHost.State.COMPLETED, "ready", List.of("trace"));
        when(team.port.eligible(team.remote)).thenReturn(true);
        when(team.port.advance(any())).thenReturn(pending, evidence, finished);
        when(team.port.steer(any(), eq(evidence), eq("check"), eq(List.of("trace")))).thenReturn(sent);
        var first = manager.run(request, goal, script(done("internal result"), policy()), team);
        assertThat(first.state()).isEqualTo(State.WAITING_EXTERNAL);
        assertThat(manager.run(request, goal, script(), team)).isSameAs(first);
        verify(team.port).advance(any());
        durable.checkpoint = first.requestExternalWake();
        assertThatThrownBy(durable.checkpoint::requestExternalWake).isInstanceOf(IllegalStateException.class);
        var second = manager.run(request, goal, script(), team);
        assertThat(second.state()).isEqualTo(State.WAITING_EXTERNAL);
        verify(team.port).steer(any(), eq(evidence), eq("check"), eq(List.of("trace")));
        durable.checkpoint = second.requestExternalWake();
        team.authorized = false;
        assertThatThrownBy(() -> manager.run(request, goal, script(), team)).hasMessage("DENIED");
        team.authorized = true;
        var last = manager.run(request, goal, script(done("manager reviewed both")), team);
        assertThat(last.state()).isEqualTo(State.COMPLETE);
        assertThat(last.message()).isEqualTo("manager reviewed both");
        assertThat(last.steps().getLast().observation()).containsEntry("message", "COMPLETED: ready");
        assertThat(last.usage().writes()).isEqualTo(2);
        assertThat(last.deadline()).isEqualTo(first.deadline());
        assertThat(team.dispatched).isEmpty();
        verify(team.port, times(3)).advance(any());
    }


    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void specialistRepairsUnavailableAdvanceBeforeOneDiscoveryAndOneManagerAnswer(int added) {
        var refs = List.of("source");
        var options = new ExternalDecision.Offer(List.of(ExternalDecision.Option.FOLLOW_UP,
            ExternalDecision.Option.FINISH), List.of(new ExternalDecision.ResultRef("existing", 1)), 11);
        var turn = new ExternalSpecialistTurn("policy", "Policies", "Check independent paths", "Check",
            "Continue", refs, options, now.plusSeconds(30), "steer");
        var team = new RemoteTeam() {
            int attempts;
            public Map<String,Object> planSpecialist(ExternalSpecialistTurn current, WorkflowCheckpoint checkpoint,
                                                      WorkflowAllowance allowance) {
                allowance.modelCall();
                assertThat(current).isEqualTo(turn);
                if (++attempts == 1) return Map.of("option","ADVANCE","instruction","rejected text","evidenceRefs",refs);
                assertThat(checkpoint.stopCode()).isEqualTo("WORKFLOW_CHOICE_OPTION");
                assertThat(current.input(checkpoint).get("correction").toString()).doesNotContain("rejected text");
                return Map.of("option","FOLLOW_UP","instruction","Independent path","resultRefs",List.of(),"evidenceRefs",refs);
            }
        };
        var durable = new BoundedWorkflowRunnerTest.Store() {
            public boolean acceptsExternalAssignments() { return true; }
        };
        var manager = new BoundedWorkflowRunner(durable, clock);
        String id = "work:step:2";
        var offered = new ExternalAssignmentHost.Receipt(id, 2, ExternalAssignmentHost.State.DECISION, "Continue", refs, turn);
        var pending = new ExternalAssignmentHost.Receipt(id, 2, ExternalAssignmentHost.State.PENDING, "", List.of());
        var followUp = new ExternalAssignmentHost.FollowUp(ExternalAssignmentHost.FollowUp.Status.EXECUTED, added, 0);
        var completed = new ExternalAssignmentHost.Receipt(id, 3, ExternalAssignmentHost.State.COMPLETED, "Done", refs, null, followUp);
        when(team.port.eligible(team.remote)).thenReturn(true);
        when(team.port.advance(any())).thenReturn(offered, offered, completed);
        var choice = new ExternalDecision(ExternalDecision.Option.FOLLOW_UP, refs, "Independent path", List.of(), true);
        when(team.port.steer(any(), eq(offered), eq(choice))).thenReturn(pending);
        var waiting = manager.run(request, goal, script(done("internal"), policy()), team);
        assertThat(waiting.state()).isEqualTo(State.WAITING_EXTERNAL);
        assertThat(team.attempts).isEqualTo(2);
        assertThat(waiting.usage().corrections()).isOne();
        durable.checkpoint = waiting.requestExternalWake();
        var result = manager.run(request, goal, script(done("reviewed")), team);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        assertThat(result.steps().getLast().observation()).containsEntry("workerFollowUp", followUp.view());
        assertThat(result.usage().modelCalls()).isEqualTo(5);
        assertThat(result.usage().writes()).isEqualTo(2);
        verify(team.port).steer(any(), eq(offered), eq(choice));
        verify(team.port, never()).steer(any(), any(), anyString(), anyList());
    }

    @Test void typedSteerUsesSameAssignmentThenRequiresAnExplicitManagerReview() {
        var candidate = new ExternalReview.Candidate("r",1,"Unconfirmed",List.of());
        var team = new RemoteTeam() {
            public ExternalReview review(WorkflowCheckpoint checkpoint) {
                return new ExternalReview(List.of(candidate));
            }
        };
        var durable = new BoundedWorkflowRunnerTest.Store() {
            public boolean acceptsExternalAssignments() { return true; }
        };
        var manager = new BoundedWorkflowRunner(durable,clock);
        String assigned = "work:step:2";
        var options = new ExternalDecision.Offer(List.of(ExternalDecision.Option.FINISH),
            List.of(new ExternalDecision.ResultRef("r",1)));
        var offered = new ExternalAssignmentHost.Receipt(assigned,2,ExternalAssignmentHost.State.DECISION,
            "Follow up again",List.of("e"),new ExternalSpecialistTurn("policy","Policies",null,"Check",
                "Follow up again",List.of("e"),options,request.deadline(),"steer"));
        var waiting = new ExternalAssignmentHost.Receipt(assigned,2,ExternalAssignmentHost.State.PENDING,"",List.of());
        var completed = new ExternalAssignmentHost.Receipt(assigned,3,ExternalAssignmentHost.State.COMPLETED,"ready",List.of("e"));
        when(team.port.eligible(team.remote)).thenReturn(true);
        when(team.port.advance(any())).thenReturn(offered,completed);
        var choice = new ExternalDecision(ExternalDecision.Option.FINISH,List.of("e"),null,List.of());
        when(team.port.steer(any(),eq(offered),eq(choice))).thenReturn(waiting);
        var parked = manager.run(request,goal,script(done("internal"),policy()),team);
        assertThat(parked.state()).isEqualTo(State.WAITING_EXTERNAL);
        verify(team.port).steer(any(),eq(offered),eq(choice));
        verify(team.port,never()).steer(any(),any(),anyString(),anyList());
        durable.checkpoint = parked.requestExternalWake();
        var result = Map.of("outcome","completed","results",List.of(Map.of("ref","r","revision",1,
            "decision","inconclusive","reason","No comparison available")));
        var reviewed = new Decision(DecisionType.COMPLETE,null,Map.of("review",result),"answer",null);
        var last = manager.run(request,goal,script(done("incomplete"),reviewed),team);
        assertThat(last.state()).isEqualTo(State.COMPLETE);
        assertThat(last.message()).isEqualTo("answer");
        assertThat(last.steps().getLast().observation()).containsEntry("managerReview",result);
        assertThat(last.usage().writes()).isEqualTo(2);
    }

    Decision write() { return new Decision(DecisionType.ACTION, "write", Map.of("value", 31), null, null, null, true, null); }
    Decision done(String message, String... ids) {
        return new Decision(DecisionType.COMPLETE, null, null, message, null, null, false, Arrays.asList(ids));
    }
    Decision handBack() { return new Decision(DecisionType.HAND_BACK, null, null, "Needs policy", null); }
    Decision policy() { return new Decision(DecisionType.DELEGATE, null, null, null, null,
        new WorkflowDelegation("policy", "Check related policy", null, null)); }
    Planner script(Decision... list) {
        var queue = new ArrayDeque<>(Arrays.asList(list));
        return (c,a) -> { a.modelCall(); return queue.remove(); };
    }

    @Test void lastReadYieldsBeforeTheSpecialistPlansAndRetainsItsAssignment() {
        var limit = new WorkflowPolicy(true, 2, 2, 16, 3, goal.timeout(), goal.goal());
        var read = new Decision(DecisionType.ACTION, "read", Map.of(), null, null);
        var first = runner.run(request, limit, script(read), host);
        assertThat(first.state()).isEqualTo(State.YIELDED);
        assertThat(first.stopCode()).isEqualTo("WORKFLOW_ACTION_LIMIT");
        assertThat(first.usage().modelCalls()).isOne();
        assertThat(first.activeDelegation().task()).isEqualTo(initial);
        var resumed = runner.run(request, limit, script(write(), done("Reviewed", "work:step:3")), host);
        assertThat(resumed.state()).isEqualTo(State.COMPLETE);
        assertThat(resumed.deadline()).isEqualTo(first.deadline());
        assertThat(resumed.goal().segmentNumber()).isEqualTo(2);
        assertThat(resumed.usage().modelCalls()).isEqualTo(3);
        assertThat(resumed.usage().actions()).isEqualTo(3);
        assertThat(host.dispatched).containsExactly("work:step:2", "work:step:3");
    }

    @Test void secondSpecialistContinuesAcrossTheEightActionBoundaryWithoutRepeatingTheFirstSave() {
        var team = new Host() {
            @Override public List<WorkflowDelegationProfile> delegatedProfiles() {
                return List.of(super.delegatedProfiles().getFirst(),
                    new WorkflowDelegationProfile("policy", "rules", "Policies", List.of("read", "write")));
            }
            @Override public String fingerprint(Map<String,Object> params) { return params.toString(); }
        };
        java.util.function.IntFunction<Decision> read = id ->
            new Decision(DecisionType.ACTION, "read", Map.of("id", id), null, null);
        var first = runner.run(request, goal, script(read.apply(1), read.apply(2), write(), policy(),
            read.apply(3), read.apply(4), read.apply(5)), team);
        assertThat(first.state()).isEqualTo(State.YIELDED);
        assertThat(first.stopCode()).isEqualTo("WORKFLOW_ACTION_LIMIT");
        assertThat(first.activeDelegation().task().profileId()).isEqualTo("policy");
        assertThat(first.usage().actions()).isEqualTo(8);
        assertThat(first.usage().writes()).isOne();
        assertThat(team.value).isEqualTo(31);

        var second = new Decision(DecisionType.ACTION, "write", Map.of("value", 72), null, null, null, true, null);
        var nextRunner = new BoundedWorkflowRunner(store, clock);
        var result = nextRunner.run(request, goal,
            script(second, done("Both reviewed", "work:step:4", "work:step:9")), team);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        assertThat(result.message()).isEqualTo("Both reviewed");
        assertThat(result.goal().segmentNumber()).isEqualTo(2);
        assertThat(result.deadline()).isEqualTo(first.deadline());
        assertThat(result.usage().writes()).isEqualTo(2);
        assertThat(result.usage().modelCalls()).isEqualTo(9);
        assertThat(team.value).isEqualTo(72);
        assertThat(team.dispatched).containsExactly("work:step:2", "work:step:3", "work:step:4",
            "work:step:6", "work:step:7", "work:step:8", "work:step:9");
    }

    @Test void lastWriteKeepsTheReceiptAndRequiresManagerReviewAfterRenewal() {
        var limit = new WorkflowPolicy(true, 8, 1, 16, 3, goal.timeout(), goal.goal());
        var first = runner.run(request, limit, script(write()), host);
        assertThat(first.state()).isEqualTo(State.YIELDED);
        assertThat(first.stopCode()).isEqualTo("WORKFLOW_WRITE_LIMIT");
        assertThat(first.activeDelegation()).isNull();
        assertThat(first.usage().modelCalls()).isOne();
        host.authorized = false;
        assertThatThrownBy(() -> runner.run(request, limit, script(), host)).hasMessage("DENIED");
        host.authorized = true;
        var resumed = runner.run(request, limit, script(done("Reviewed", "work:step:2")), host);
        assertThat(resumed.state()).isEqualTo(State.COMPLETE);
        assertThat(resumed.usage().writes()).isOne();
        assertThat(resumed.usage().modelCalls()).isEqualTo(2);
        assertThat(host.dispatched).containsExactly("work:step:2");
    }

    @Test void zeroWritePolicyAndQuickReviewNeverRequireRenewal() {
        var readOnly = new WorkflowPolicy(true, 2, 0, 16, 3, goal.timeout(), goal.goal());
        assertThat(runner.run(request, readOnly, script(done("No change"), done("Reviewed")), host).state())
            .isEqualTo(State.COMPLETE);
        assertThat(host.dispatched).isEmpty();
        var bounded = new WorkflowPolicy(true, 2, 1, 16, 3, goal.timeout());
        var quickRunner = new BoundedWorkflowRunner(new BoundedWorkflowRunnerTest.Store(), clock);
        assertThat(quickRunner.run(request, bounded, script(write(), done("Reviewed", "work:step:2")), host).state())
            .isEqualTo(State.COMPLETE);
        assertThat(host.dispatched).containsExactly("work:step:2");
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void trustedFollowUpSkipsSelectionButNeverManagerReview(boolean background) throws Exception {
        var result = runner.run(request, background ? goal : quick, script(write(), done("wrong","invented"), done("reviewed","work:step:2")), host);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        assertThat(result.message()).isEqualTo("reviewed");
        assertThat(result.usage()).isEqualTo(new WorkflowAllowance.Usage(2,1,3,1));
        assertThat(result.activeDelegation()).isNull();
        assertThat(host.dispatched).containsExactly("work:step:2");
        assertThat(WorkflowAssignments.preferred(result,"0")).contains("orders");
        assertThat(WorkflowAssignments.preferred(result,"1")).isEmpty();
        assertThat(mapper.readValue(mapper.writeValueAsBytes(result), WorkflowCheckpoint.class).activeDelegation()).isNull();
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void missingOrStaleReferenceCannotFinishOrReplayASave(boolean background) {
        var result = runner.run(request, background ? goal : quick, script(write(), done("omitted"),
            done("wrong turn", "another:step:2"), done("reviewed","work:step:2")), host);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        assertThat(result.message()).isEqualTo("reviewed");
        assertThat(result.usage().corrections()).isEqualTo(2);
        assertThat(host.dispatched).containsExactly("work:step:2");
    }

    @ParameterizedTest @ValueSource(booleans={false,true})
    void approvedHistoryRequiresParticipantDiscoveryAndNeverBecomesJournalContent(boolean background) throws Exception {
        var authority = mock(WorkflowExecution.Authority.class);
        when(authority.requestRevision()).thenReturn("0");
        var read = new Decision(DecisionType.READ_HISTORY, null, Map.of("otherConversation", "ignored"), null, null);
        var inner = script(read, handBack(), policy(), done("policy answer"), read, done("reviewed"));
        var seen = new ArrayList<Boolean>();
        var result = runner.run(request, background ? goal : quick, (work, allowance) -> {
            var input = new LinkedHashMap<String, Object>();
            input.put("history", List.of("prior-private-value"));
            view.populate(input, work, authority, List.of());
            seen.add(input.containsKey("history"));
            assertThat(input.containsKey("historyAvailable")).isNotEqualTo(input.containsKey("history"));
            return inner.next(work, allowance);
        }, host);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        assertThat(seen).containsExactly(false, true, false, false, false, true);
        assertThat(result.usage().actions()).isEqualTo(4);
        assertThat(host.dispatched).isEmpty();
        String journal = mapper.writeValueAsString(result);
        assertThat(journal).doesNotContain("prior-private-value", "otherConversation");
        var resumed = mapper.readValue(journal, WorkflowCheckpoint.class);
        var input = new LinkedHashMap<String, Object>();
        input.put("history", List.of("current projection"));
        view.populate(input, resumed, authority, List.of());
        assertThat(input.get("history")).isEqualTo(List.of("current projection"));
        when(authority.requestRevision()).thenReturn("1");
        view.populate(input, resumed, authority, List.of());
        assertThat(input).doesNotContainKey("history");
        var noHistory = new LinkedHashMap<String, Object>();
        noHistory.put("history", List.of());
        view.populate(noHistory, resumed, authority, List.of());
        assertThat(noHistory).doesNotContainKey("historyAvailable");
        var inline = new WorkflowTeamView(mapper, new WorkflowTeamPolicy(true, 30, WorkflowTeamPolicy.Discovery.FULL, true));
        var full = new LinkedHashMap<String, Object>();
        full.put("history", List.of("existing inline contract"));
        inline.populate(full, resumed, authority, List.of());
        assertThat(full).containsKey("history").doesNotContainKey("historyAvailable");
    }

    @Test void onlyManagerCanDelegateAndAnswer() {
        var result = runner.run(request, quick, script(handBack(), policy(), done("child report"), done("manager answer")), host);
        assertThat(result.message()).isEqualTo("manager answer");
        assertThat(result.steps()).extracting(Step::action).containsExactly("profile:orders","profile:policy");
        assertThat(WorkflowAssignments.preferred(result,"0")).contains("policy");
        assertThat(host.dispatched).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"policy", "unknown"})
    void managerMayNominateOnlyASuccessfulMember(String nomination) {
        var answer = new Decision(DecisionType.COMPLETE, null, Map.of("followUpProfile", nomination), "reviewed", null);
        var result = runner.run(request, quick, script(done("orders done"), policy(), done("policy done"), answer), host);
        assertThat(result.state()).isEqualTo(State.COMPLETE);
        var next = WorkflowAssignments.preferred(result, "0");
        if ("policy".equals(nomination)) assertThat(next).contains("policy");
        else assertThat(next).isEmpty();
    }

    @Test void handBackLoopDoesNotResetAllowance() {
        var result = runner.run(request, quick, script(handBack(), policy(), handBack(), policy(),
            new Decision(DecisionType.NEEDS_INPUT,null,null,"need detail",null)), host);
        assertThat(result.state()).isEqualTo(State.NEEDS_INPUT);
        assertThat(result.usage().corrections()).isOne();
        assertThat(result.steps()).hasSize(2);
    }

    @Test void discoveryDoesNotExecuteOrBypassVisibility() {
        var result = runner.run(request, quick, script(
            new Decision(DecisionType.DESCRIBE_ACTIONS,null,Map.of("names",List.of("read")),null,null),
            new Decision(DecisionType.DESCRIBE_ACTIONS,null,Map.of("names",List.of("hidden")),null,null)),host);
        assertThat(result.state()).isEqualTo(State.STOPPED);
        assertThat(result.steps().getLast().discovery()).isTrue();
        assertThat(host.dispatched).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(ints = {3, 10, 50})
    void localCatalogueKeepsAllVisibleActionsAndRechecksDescriptions(int count) {
        var authority = mock(WorkflowExecution.Authority.class);
        when(authority.requestRevision()).thenReturn("0");
        var visible = new ArrayList<AIActionMetaData>();
        for (int i = 0; i < count; i++) visible.add(AIActionMetaData.builder()
            .name(i == 0 ? "read" : "other" + i).description("Order lookup")
            .accessMode(ActionAccessMode.READ).parameters(Map.of("key", "details-" + i)).build());
        var describe = new Decision(DecisionType.DESCRIBE_ACTIONS, null, Map.of("names", List.of("read")), null, null);
        var inner = script(describe, done("child"), done("reviewed"));
        var result = runner.run(request, quick, (work, allowance) -> {
            var input = new LinkedHashMap<String, Object>();
            view.populate(input, work, authority, visible);
            if (work.activeDelegation() == null) {
                assertThat((List<?>)input.get("actions")).isEmpty();
                assertThat(input).doesNotContainKeys("definitions", "schemaDiscovery");
            } else {
                assertThat((List<?>)input.get("actions")).hasSize(count);
                if (!input.containsKey("schemaDiscovery")) {
                    assertThat(count).isLessThanOrEqualTo(12);
                    assertThat((List<?>)input.get("actions")).allMatch(AIActionMetaData.class::isInstance);
                } else if (work.steps().getLast().discovery()) {
                    assertThat(input.get("definitions")).isEqualTo(List.of(visible.getFirst()));
                    var revoked = new LinkedHashMap<String, Object>();
                    view.populate(revoked, work, authority, visible.subList(1, count));
                    assertThat(revoked.toString()).doesNotContain("details-0");
                    assertThat((List<?>)revoked.get("definitions")).isEmpty();
                } else {
                    assertThat((List<?>)input.get("definitions")).isEmpty();
                }
            }
            return inner.next(work, allowance);
        }, host);
        assertThat(result.message()).isEqualTo("reviewed");
        assertThat(host.dispatched).isEmpty();
    }

    @Test void oversizedActionRemainsVisibleWithoutSendingTruncatedParameters() {
        var authority = mock(WorkflowExecution.Authority.class);
        when(authority.requestRevision()).thenReturn("0");
        var action = AIActionMetaData.builder().name("read").description("Read orders")
            .accessMode(ActionAccessMode.READ).parameters(Map.of("key", "schema".repeat(10000))).build();
        var describe = new Decision(DecisionType.DESCRIBE_ACTIONS, null, Map.of("names", List.of("read")), null, null);
        var inner = script(describe, done("child"), done("reviewed"));
        var result = runner.run(request, quick, (work, allowance) -> {
            if (work.activeDelegation() != null && work.steps().getLast().discovery()) {
                var input = new LinkedHashMap<String, Object>();
                view.populate(input, work, authority, List.of(action));
                assertThat((List<?>)input.get("actions")).hasSize(1);
                assertThat(input.get("definitionsNotLoaded")).isEqualTo(List.of("read"));
                assertThat(input.toString()).doesNotContain("schemaschema");
            }
            return inner.next(work, allowance);
        }, host);
        assertThat(result.message()).isEqualTo("reviewed");
        assertThat(host.dispatched).isEmpty();
    }

    @Test void lostReplyResumesChildThenReviewsWithoutReplayingWrite() {
        host.loseReply = true;
        var stopped = runner.run(request, goal, script(write()),host);
        assertThat(stopped.state()).isEqualTo(State.PAUSED);
        var result = runner.resumeGoal(request, goal, script(done("child"), done("reviewed","work:step:2")),host);
        assertThat(result.message()).isEqualTo("reviewed");
        assertThat(host.reconciled).isOne();
        assertThat(host.dispatched).containsExactly("work:step:2");
    }

    @Test void siblingReceivesOnlyItsOwnEvidenceAndManagerOnlyApprovedSummaries() {
        var authority = mock(WorkflowExecution.Authority.class);
        when(authority.requestRevision()).thenReturn("0");
        var tools = new ArrayList<AIActionMetaData>();
        for (int i=0;i<16;i++) tools.add(AIActionMetaData.builder().name(i==0?"read":"r"+i)
            .description("An order").accessMode(ActionAccessMode.READ).parameters(Map.of("key", "public detail")).build());
        var inner = script(new Decision(DecisionType.ACTION,"read",Map.of(),null,null), handBack(),policy(),
            new Decision(DecisionType.DESCRIBE_ACTIONS,null,Map.of("names",List.of("read")),null,null),done("child"),done("manager"));
        var result = runner.run(request, quick, (c,a)->{
            var input = new LinkedHashMap<String,Object>();
            var active = c.activeDelegation();
            view.populate(input,c,authority,tools);
            if (active == null || active.task().profileId().equals("policy"))
                assertThat(input.toString()).doesNotContain("value=0");
            if (active != null && c.steps().getLast().discovery())
                assertThat((List<?>)input.get("definitions")).hasSize(1);
            return inner.next(c,a);
        },host);
        assertThat(result.message()).isEqualTo("manager");
    }

    @Test void resumedJournalCannotEscalateReadOnlySpecialist() {
        var result = runner.run(request, goal, script(handBack(),policy(),write()),host);
        assertThat(result.state()).isEqualTo(State.STOPPED);
        assertThat(host.dispatched).isEmpty();
    }
}
