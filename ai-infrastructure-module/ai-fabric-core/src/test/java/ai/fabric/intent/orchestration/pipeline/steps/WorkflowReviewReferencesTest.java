package ai.fabric.intent.orchestration.pipeline.steps;

import ai.fabric.intent.orchestration.workflow.BoundedWorkflowRunner.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WorkflowReviewReferencesTest {
    private final List<String> saved = List.of("turn:step:3", "turn:step:6");
    private final WorkflowReviewReferences review = new WorkflowReviewReferences(saved);

    private Decision complete(List<String> ids, Map<String, Object> parameters) {
        return new Decision(DecisionType.COMPLETE, null, parameters, "Reviewed", null, null, false, ids);
    }

    @Test void compactAndCanonicalReferencesPreserveExactlyWhatTheManagerSubmitted() {
        var handles = review.handles();
        assertThat(handles).hasSize(2).doesNotHaveDuplicates();
        assertThat(review.resolve(complete(handles, null)).effectReferences()).isEqualTo(saved);
        assertThat(review.resolve(complete(saved, null)).effectReferences()).isEqualTo(saved);
        assertThat(review.resolve(complete(null, null)).effectReferences()).isEmpty();
        assertThat(review.resolve(complete(List.of(handles.getLast()), null)).effectReferences()).containsExactly(saved.getLast());
        var different = new WorkflowReviewReferences(saved);
        assertThat(different.resolve(complete(handles, null)).effectReferences()).isEqualTo(handles);
        assertThat(review.resolve(complete(List.of("invented"), null)).effectReferences()).containsExactly("invented");
        assertThat(new WorkflowReviewReferences(List.of()).handles()).isEmpty();
    }

    @Test void recoverOnlyUnambiguousCompletionMetadataAndNeverChangeBusinessInputs() {
        var parameters = Map.<String,Object>of("effectReferences", review.handles(), "followUpProfile", "orders");
        var lifted = review.resolve(complete(null, parameters));
        assertThat(lifted.parameters()).containsOnly(entry("followUpProfile", "orders"));
        assertThat(lifted.effectReferences()).isEqualTo(saved);
        assertThatThrownBy(() -> review.resolve(complete(List.of("wrong"), parameters))).isInstanceOf(PlanningFinding.class);
        assertThatThrownBy(() -> review.resolve(complete(null, Map.of("effectReferences", List.of(1)))))
            .isInstanceOf(PlanningFinding.class);
        var action = new Decision(DecisionType.ACTION, "write", parameters, null, null);
        assertThat(review.resolve(action)).isSameAs(action);
    }
}
