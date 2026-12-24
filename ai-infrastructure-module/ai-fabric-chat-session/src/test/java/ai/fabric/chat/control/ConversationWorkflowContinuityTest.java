package ai.fabric.chat.control;

import ai.fabric.intent.orchestration.workflow.*;
import java.time.*;
import java.util.*;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ConversationWorkflowContinuityTest {
    final Instant now = Instant.parse("2026-01-01T12:00:00Z");
    final ConversationControlGateway gateway = mock(ConversationControlGateway.class);
    final ConversationScope scope = new ConversationScope("tenant", "deployment", "conversation", "owner");
    final ConversationTeam team = new ConversationTeam("release", "review", List.of(new ConversationTeam.Member(
        new WorkflowDelegationProfile("a", "v1", "prepare", List.of("read")), "Prepare")),
        new WorkflowTeamPolicy(true, 30, WorkflowTeamPolicy.Discovery.AUTOMATIC, true));
    final Map<String, Object> values = new HashMap<>(Map.of("other", "retained"));
    ConversationWorkflowContinuity turn(int offset, long epoch, String binding) {
        var time = now.plusSeconds(offset);
        var lease = new ConversationTurnLease(scope, "lease" + offset, epoch, time, time.plusSeconds(60));
        return new ConversationWorkflowContinuity(gateway, lease, Clock.fixed(time, ZoneOffset.UTC), time, binding, "turn" + offset);
    }
    ConversationWorkflowContinuityTest() {
        when(gateway.orchestrationState(eq(scope), anyLong())).thenAnswer(i ->
            Optional.of(new ConversationOrchestrationState(scope, 3, values, now)));
        when(gateway.updateOrchestrationState(eq(scope), anyLong(), any())).thenAnswer(i -> {
            i.<UnaryOperator<Map<String, Object>>>getArgument(2).apply(values);
            return new ConversationOrchestrationState(scope, 4, values, now);
        });
    }

    @Test void preferenceIsScopedShortLivedAndNeverContainsWork() {
        turn(0, 1, "draft").reviewed(team, Optional.of("a"));
        assertThat(turn(2, 1, "draft").preferred(team)).contains("a");
        assertThat(turn(0, 1, "draft").preferred(team)).isEmpty();
        assertThat(turn(3, 2, "draft").preferred(team)).isEmpty();
        assertThat(turn(4, 1, "other").preferred(team)).isEmpty();
        assertThat(turn(8, 1, "draft").preferred(new ConversationTeam("changed", "review", team.members(), team.policy()))).isEmpty();
        assertThat(turn(1800, 1, "draft").preferred(team)).isEmpty();
        assertThat(values).containsEntry("other", "retained");
        assertThat(values.toString()).doesNotContain("prepare", "read", "lease0");
    }

    @Test void staleCompletionCannotRestoreClearedHintAndLeaseIsVerified() {
        turn(5, 1, "draft").reviewed(team, Optional.empty());
        turn(1, 1, "draft").reviewed(team, Optional.of("a"));
        assertThat(turn(6, 1, "draft").preferred(team)).isEmpty();
        turn(7, 1, "draft").reviewed(team, Optional.of("a"));
        doThrow(new SecurityException()).when(gateway).verifyAiTurnLease(any());
        assertThat(turn(8, 1, "draft").preferred(team)).isEmpty();
    }
}
