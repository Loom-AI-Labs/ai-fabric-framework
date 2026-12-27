package ai.fabric.intent.orchestration.workflow;

import java.util.*;

/** Manager-facing handles only. The host retains original event bytes, receipts and ownership. */
public record ExternalReview(List<Candidate> candidates) {
    public static final int MAX_RESULTS = 12;
    public record Candidate(String ref, int revision, String summary, List<String> contraryRefs) {
        public Candidate {
            new ExternalDecision.ResultRef(ref,revision);
            contraryRefs = List.copyOf(contraryRefs);
            if (summary == null || summary.isBlank() || summary.length() > 512 || contraryRefs.size() > 6
                || new HashSet<>(contraryRefs).size()!=contraryRefs.size()
                || contraryRefs.stream().anyMatch(r -> r.isBlank() || r.length()>128 || r.equals(ref)))
                throw new IllegalArgumentException("WORKFLOW_REVIEW_CANDIDATE");
        }
    }
    public ExternalReview {
        candidates = List.copyOf(candidates);
        if (candidates.size() > MAX_RESULTS || candidates.stream().map(Candidate::ref).distinct().count() != candidates.size())
            throw new IllegalArgumentException("WORKFLOW_REVIEW_INDEX");
    }

    /** Only complete, latest and explicitly reviewed results may be committed. */
    public boolean accepts(Object value) {
        if (!(value instanceof Map<?,?> m) || !m.keySet().equals(Set.of("outcome","results"))
            || !"completed".equals(m.get("outcome")) || !(m.get("results") instanceof List<?> rows)
            || rows.size()!=candidates.size()) return false;
        var remaining = new HashMap<String,Candidate>();
        candidates.forEach(c -> remaining.put(c.ref(),c));
        for (var row : rows) {
            if (!(row instanceof Map<?,?> r) || !(r.get("ref") instanceof String ref)
                || !(r.get("reason") instanceof String reason) || reason.isBlank() || reason.length()>240
                || !(r.get("decision") instanceof String decision)
                || !Set.of("retain","withdraw","inconclusive").contains(decision)) return false;
            var c = remaining.remove(ref);
            if (c==null || !(Objects.equals(r.get("revision"), c.revision())
                || Objects.equals(r.get("revision"), (long)c.revision()))) return false;
            var fields = new HashSet<>(Set.of("ref","revision","decision","reason"));
            if (decision.equals("withdraw")) {
                fields.add("contraryRefs");
                if (!(r.get("contraryRefs") instanceof List<?> refs) || refs.isEmpty()
                    || !refs.stream().allMatch(String.class::isInstance)
                    || refs.size()!=new HashSet<>(refs).size() || !c.contraryRefs().containsAll(refs)) return false;
            }
            if (!r.keySet().equals(fields)) return false;
        }
        return remaining.isEmpty();
    }
}
