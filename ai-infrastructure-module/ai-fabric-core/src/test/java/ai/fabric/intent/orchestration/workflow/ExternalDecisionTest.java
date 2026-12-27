package ai.fabric.intent.orchestration.workflow;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static ai.fabric.intent.orchestration.workflow.ExternalDecision.Option.*;

class ExternalDecisionTest {
    private final List<String> scope = List.of("e1");
    private final ExternalDecision.ResultRef current = new ExternalDecision.ResultRef("r1", 2);
    private final ExternalDecision.Offer offered = new ExternalDecision.Offer(List.of(FINISH, FOLLOW_UP), List.of(current));
    private final ExternalReview reviewed = new ExternalReview(List.of(
        new ExternalReview.Candidate("r1", 2, "Evidence supplied", List.of("c1"))));

    @Test void discoveryIsExplicitOnlyWhenTheHostOffersItWithCapacity() {
        var options = List.of(FINISH, FOLLOW_UP);
        var discover = new HashMap<String,Object>(Map.of("option","FOLLOW_UP","instruction","Investigate the gap",
            "evidenceRefs",scope,"resultRefs",List.of()));
        var empty = new ExternalDecision.Offer(options,List.of(),12);
        assertEquals(discover, empty.select(discover,scope).parameters());
        assertEquals(true, empty.view().get("discoveryAllowed"));
        assertThrows(IllegalArgumentException.class, () -> offered.select(discover,scope));
        assertThrows(IllegalArgumentException.class, () -> new ExternalDecision.Offer(options,List.of(),0));
        assertThrows(IllegalArgumentException.class, () -> new ExternalDecision.Offer(options,List.of(current),0).select(discover,scope));
        assertThrows(IllegalArgumentException.class, () -> empty.select(discover,List.of("different")));
        var many = List.of(current,new ExternalDecision.ResultRef("r2",1),new ExternalDecision.ResultRef("r3",1));
        assertThrows(IllegalArgumentException.class, () -> new ExternalDecision.Offer(options,many));
        var expanded = new ExternalDecision.Offer(options,many,9);
        assertEquals(discover,expanded.select(discover,scope).parameters());
        discover.remove("resultRefs");
        assertThrows(IllegalArgumentException.class, () -> expanded.select(discover,scope));
        discover.put("resultRefs",many.stream().map(ExternalDecision.ResultRef::view).toList());
        assertThrows(IllegalArgumentException.class, () -> expanded.select(discover,scope));
        discover.put("resultRefs",List.of(many.getLast().view()));
        assertEquals(discover,expanded.select(discover,scope).parameters());
    }

    @Test void choicesAreClosedAndGrounded() {
        var input = new HashMap<String,Object>(Map.of("option","FOLLOW_UP","instruction","Verify batching",
            "evidenceRefs",scope,"resultRefs",List.of(current.view())));
        assertEquals(input, offered.select(input,scope).parameters());
        for (var extra : List.of("jobId","assignment","release","grant","eventId","topic","commandId")) {
            input.put(extra,"injected");
            assertThrows(IllegalArgumentException.class, () -> offered.select(input,scope));
            input.remove(extra);
        }
        assertThrows(IllegalArgumentException.class, () -> offered.select(input,List.of("e2")));
        for (var bad : List.of(List.of(),List.of(current.view(),current.view()),
                List.of(Map.of("ref","r1","revision",1)),List.of(Map.of("ref","r1","revision",2.0)),
                List.of(Map.of("ref","unknown","revision",2)))) {
            input.put("resultRefs",bad);
            assertThrows(IllegalArgumentException.class, () -> offered.select(input,scope));
        }
    }

    @Test void finishHasNoInstructionAndIsNotOfferedAtOrientation() {
        var orientation = new ExternalDecision.Offer(List.of(ADVANCE),List.of());
        var finish = Map.of("option","FINISH","evidenceRefs",scope);
        assertEquals(finish,offered.select(finish,scope).parameters());
        assertThrows(IllegalArgumentException.class, () -> orientation.select(finish,scope));
        assertThrows(IllegalArgumentException.class, () -> offered.select(
            Map.of("option","FINISH","evidenceRefs",scope,"instruction","continue"),scope));
        var next = Map.of("option","ADVANCE","instruction","Check next","evidenceRefs",scope);
        assertEquals(next,orientation.select(next,scope).parameters());
        assertThrows(IllegalArgumentException.class, () -> offered.select(next,scope));
        assertThrows(IllegalArgumentException.class, () -> new ExternalDecision.Offer(List.of(FOLLOW_UP,FINISH),List.of()));
    }

    @Test void explicitReviewOfEveryCurrentRevisionIsRequired() {
        var row = new HashMap<String,Object>(Map.of("ref","r1","revision",2,"decision","retain","reason","Confirmed"));
        var output = Map.of("outcome","completed","results",List.of(row));
        assertTrue(reviewed.accepts(output));
        assertFalse(reviewed.accepts(Map.of("outcome","completed","results",List.of(row,row))));
        assertFalse(reviewed.accepts(Map.of("outcome","completed","results",List.of())));
        assertTrue(new ExternalReview(List.of()).accepts(Map.of("outcome","completed","results",List.of())));
        row.put("revision",1);
        assertFalse(reviewed.accepts(output));
        row.put("revision",2);
        row.put("decision","withdraw");
        assertFalse(reviewed.accepts(output));
        row.put("contraryRefs",List.of("unknown"));
        assertFalse(reviewed.accepts(output));
        row.put("contraryRefs",List.of("c1"));
        assertTrue(reviewed.accepts(output));
        row.put("owner","injected");
        assertFalse(reviewed.accepts(output));
    }
}
