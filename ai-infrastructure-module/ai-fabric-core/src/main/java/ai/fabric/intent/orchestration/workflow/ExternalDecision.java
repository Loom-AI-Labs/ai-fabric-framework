package ai.fabric.intent.orchestration.workflow;

import java.util.*;

/** Closed specialist choices. Run identity, command IDs and revision locks belong to the host. */
public record ExternalDecision(Option option, List<String> evidenceRefs, String instruction, List<ResultRef> resultRefs,
                               boolean discovery) {
    public ExternalDecision(Option option, List<String> evidenceRefs, String instruction, List<ResultRef> resultRefs) {
        this(option, evidenceRefs, instruction, resultRefs, false);
    }
    public enum Option { ADVANCE, FOLLOW_UP, FINISH }
    /** Only static contract guidance is safe to return to a model or journal. */
    public static final class Invalid extends IllegalArgumentException {
        private final String field;
        Invalid(String field, String repair) { super(repair); this.field = field; }
        public String field() { return field; }
    }

    public record ResultRef(String ref, int revision) {
        public ResultRef {
            require(ref != null && !ref.isBlank() && ref.length() <= 128 && revision > 0);
        }
        public Map<String,Object> view() { return Map.of("ref", ref, "revision", revision); }
        public static ResultRef parse(Object value) {
            require(value instanceof Map<?,?>);
            var m = (Map<?,?>)value;
            require(m.keySet().equals(Set.of("ref","revision")) && m.get("ref") instanceof String
                && (m.get("revision") instanceof Integer || m.get("revision") instanceof Long));
            long revision = ((Number)m.get("revision")).longValue();
            require(revision > 0 && revision <= Integer.MAX_VALUE);
            return new ResultRef((String)m.get("ref"), (int)revision);
        }
    }

    /** Null means revision-only. A discovery allowance comes exclusively from the pinned host. */
    public record Offer(List<Option> options, List<ResultRef> results, Integer discoverySlots) {
        public Offer(List<Option> options, List<ResultRef> results) {
            this(options, results, null);
        }
        public Offer {
            options = List.copyOf(options);
            results = List.copyOf(results);
            require(discoverySlots == null ? results.size() <= 2 :
                discoverySlots >= 0 && discoverySlots <= ExternalReview.MAX_RESULTS - results.size());
            require(!options.isEmpty() && unique(options)
                && results.stream().map(ResultRef::ref).distinct().count() == results.size()
                && (options.contains(Option.ADVANCE) || options.contains(Option.FINISH))
                && (!options.contains(Option.FOLLOW_UP) || !results.isEmpty() || discoverySlots != null && discoverySlots > 0)
                && !(options.contains(Option.ADVANCE) && options.contains(Option.FINISH)));
        }
        public boolean allowsDiscovery() {
            return discoverySlots != null && discoverySlots > 0 && options.contains(Option.FOLLOW_UP);
        }
        public Map<String,Object> view() {
            var view = new LinkedHashMap<String,Object>();
            view.put("decisionOptions", options.stream().map(Enum::name).toList());
            view.put("results", results.stream().map(ResultRef::view).toList());
            if (allowsDiscovery()) view.put("discoveryAllowed", true);
            return Collections.unmodifiableMap(view);
        }
        public ExternalDecision select(Map<String,?> input, List<String> observed) {
            if (input == null || !(input.get("option") instanceof String label))
                throw new Invalid("OPTION","Return the choice directly with option, not a wrapped command.");
            var option = options.stream().filter(o -> o.name().equals(label)).findFirst()
                .orElseThrow(() -> new Invalid("OPTION","Choose only a currently offered option: " + options));
            var fields = switch (option) {
                case FINISH -> Set.of("option","evidenceRefs");
                case ADVANCE -> Set.of("option","evidenceRefs","instruction");
                case FOLLOW_UP -> Set.of("option","evidenceRefs","instruction","resultRefs");
            };
            if (!fields.containsAll(input.keySet()))
                throw new Invalid("FIELDS","For " + option + " supply only " + fields + ".");
            if (!(input.get("evidenceRefs") instanceof List<?> refs) || refs.isEmpty() || refs.size() > 32
                || !unique(refs) || refs.stream().anyMatch(r -> !(r instanceof String s) || s.isBlank() || s.length() > 128)
                || !observed.containsAll(refs))
                throw new Invalid("EVIDENCE","Use 1 to 32 distinct current evidenceRefs, not result identifiers.");
            List<ResultRef> selected = List.of();
            if (option == Option.FOLLOW_UP) {
                if (!(input.get("resultRefs") instanceof List<?> targets) || targets.size() > 2
                    || targets.isEmpty() && !allowsDiscovery())
                    throw new Invalid("TARGETS","Provide one or two current resultRefs for recheck."
                        + (allowsDiscovery() ? " Use an explicit empty array for same-topic discovery." : ""));
                try { selected = targets.stream().map(ResultRef::parse).toList(); }
                catch (IllegalArgumentException malformed) {
                    throw new Invalid("REVISION","Each resultRef must contain just ref and its integer revision.");
                }
                if (!unique(selected) || !results.containsAll(selected))
                    throw new Invalid("REVISION","Use distinct current ref/revision pairs from results.");
            }
            if (option != Option.FINISH && (!(input.get("instruction") instanceof String text)
                || text.isBlank() || text.length() > 2048))
                throw new Invalid("INSTRUCTION","Provide a nonblank instruction of at most 2048 characters.");
            return new ExternalDecision(option, refs.stream().map(String.class::cast).toList(),
                (String)input.get("instruction"), selected, option == Option.FOLLOW_UP && selected.isEmpty() && allowsDiscovery());
        }
    }

    public ExternalDecision {
        evidenceRefs = List.copyOf(evidenceRefs);
        resultRefs = List.copyOf(resultRefs);
        require(option != null && !evidenceRefs.isEmpty() && evidenceRefs.size() <= 32 && unique(evidenceRefs)
            && evidenceRefs.stream().noneMatch(r -> r.isBlank() || r.length() > 128));
        require(option == Option.FINISH ? instruction == null :
            instruction != null && !instruction.isBlank() && instruction.length() <= 2048);
        require(option == Option.FOLLOW_UP ? discovery == resultRefs.isEmpty() && resultRefs.size() <= 2 && unique(resultRefs)
            : !discovery && resultRefs.isEmpty());
    }

    public Map<String,Object> parameters() {
        var map = new LinkedHashMap<String,Object>();
        map.put("option", option.name());
        map.put("evidenceRefs", evidenceRefs);
        if (instruction != null) map.put("instruction", instruction);
        if (option == Option.FOLLOW_UP) map.put("resultRefs", resultRefs.stream().map(ResultRef::view).toList());
        return Collections.unmodifiableMap(map);
    }

    private static boolean unique(List<?> values) { return new HashSet<>(values).size() == values.size(); }
    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("WORKFLOW_EXTERNAL_CHOICE_INVALID");
    }
}
