package ai.fabric.intent.orchestration.workflow;

import java.util.*;

/** Closed manager choices. Run identity, command IDs and revision locks belong to the host. */
public record ExternalDecision(Option option, List<String> evidenceRefs, String instruction, List<ResultRef> resultRefs,
                               boolean discovery) {
    public ExternalDecision(Option option, List<String> evidenceRefs, String instruction, List<ResultRef> resultRefs) {
        this(option, evidenceRefs, instruction, resultRefs, false);
    }
    public enum Option { ADVANCE, FOLLOW_UP, FINISH }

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
            require(input != null && input.get("option") instanceof String && input.get("evidenceRefs") instanceof List<?>);
            var option = Option.valueOf((String)input.get("option"));
            require(options.contains(option));
            var fields = switch (option) {
                case FINISH -> Set.of("option","evidenceRefs");
                case ADVANCE -> Set.of("option","evidenceRefs","instruction");
                case FOLLOW_UP -> Set.of("option","evidenceRefs","instruction","resultRefs");
            };
            require(input.keySet().equals(fields));
            var refs = (List<?>)input.get("evidenceRefs");
            require(refs.stream().allMatch(r -> r instanceof String s && !s.isBlank() && s.length() <= 128)
                && observed.containsAll(refs));
            List<ResultRef> selected = List.of();
            if (option == Option.FOLLOW_UP) {
                require(input.get("resultRefs") instanceof List<?>);
                selected = ((List<?>)input.get("resultRefs")).stream().map(ResultRef::parse).toList();
                require(results.containsAll(selected));
            }
            require(option == Option.FINISH || input.get("instruction") instanceof String);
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
