package ai.fabric.intent.orchestration.workflow;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** One request-wide allowance. Child work must inherit this instance, not create another. */
public final class WorkflowAllowance {
    public record Usage(int actions, int writes, int modelCalls, int corrections) {
        public Usage {
            if (actions < 0 || writes < 0 || modelCalls < 0 || corrections < 0 || writes > actions)
                throw new IllegalArgumentException("Invalid workflow usage");
        }
        public static Usage empty() { return new Usage(0, 0, 0, 0); }
        public Usage minus(Usage baseline) {
            return new Usage(actions - baseline.actions, writes - baseline.writes,
                modelCalls - baseline.modelCalls, corrections - baseline.corrections);
        }
    }
    public static final class Stop extends RuntimeException {
        private final String code;
        public Stop(String code) { super(code); this.code = code; }
        public String code() { return code; }
    }

    private final WorkflowPolicy policy;
    private final Instant deadline;
    private final Clock clock;
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private Usage usage;
    enum Admission {
        MODEL(WorkflowBoundary.MODEL), WRITE(WorkflowBoundary.WRITE),
        READ(WorkflowBoundary.READ_ACCOUNTING), CORRECTION(WorkflowBoundary.CORRECTION);
        final WorkflowBoundary boundary;
        Admission(WorkflowBoundary boundary) { this.boundary = boundary; }
    }
    private final BiConsumer<Usage, Admission> admissionRecorder;
    private final Usage segmentStart;
    private final Instant segmentDeadline;

    public WorkflowAllowance(WorkflowPolicy policy, Instant deadline, Clock clock, Usage usage) {
        this(policy, deadline, clock, usage, ignored -> {});
    }
    public WorkflowAllowance(WorkflowPolicy policy, Instant deadline, Clock clock, Usage usage, Consumer<Usage> admissionRecorder) {
        this(policy, deadline, clock, usage, admissionRecorder, null);
    }
    public WorkflowAllowance(WorkflowPolicy policy, Instant deadline, Clock clock, Usage usage,
                             Consumer<Usage> admissionRecorder, WorkflowGoalProgress goal) {
        this(policy, deadline, clock, usage, goal, recorder(admissionRecorder));
    }
    private static BiConsumer<Usage, Admission> recorder(Consumer<Usage> recorder) {
        Objects.requireNonNull(recorder);
        return (usage, kind) -> recorder.accept(usage);
    }
    WorkflowAllowance(WorkflowPolicy policy, Instant deadline, Clock clock, Usage usage,
                      WorkflowGoalProgress goal, BiConsumer<Usage, Admission> admissionRecorder) {
        this.policy = Objects.requireNonNull(policy);
        this.deadline = Objects.requireNonNull(deadline);
        this.clock = Objects.requireNonNull(clock);
        this.usage = Objects.requireNonNull(usage);
        this.admissionRecorder = Objects.requireNonNull(admissionRecorder);
        this.segmentStart = goal == null ? Usage.empty() : goal.segmentStartUsage();
        this.segmentDeadline = goal == null ? deadline : goal.segmentDeadline();
        if (!policy.enabled()) throw new IllegalArgumentException("Workflow is disabled");
        var segment = segmentUsage();
        if (segment.actions() > policy.maxActions() || segment.writes() > policy.maxWrites()
            || segment.modelCalls() > policy.maxModelCalls() || segment.corrections() > policy.maxCorrections())
            throw new IllegalArgumentException("Persisted usage exceeds workflow policy");
    }

    public void verify() {
        if (cancelled.get() || Thread.currentThread().isInterrupted()) throw new Stop("WORKFLOW_CANCELLED");
        if (!clock.instant().isBefore(deadline)) throw new Stop("WORKFLOW_DEADLINE_EXCEEDED");
        if (!clock.instant().isBefore(segmentDeadline)) throw new Stop("WORKFLOW_SEGMENT_DEADLINE");
    }
    public synchronized void modelCall() {
        verify();
        if (segmentUsage().modelCalls() >= policy.maxModelCalls()) throw new Stop("WORKFLOW_MODEL_LIMIT");
        admit(new Usage(usage.actions(), usage.writes(), usage.modelCalls() + 1, usage.corrections()), Admission.MODEL);
    }
    public synchronized void action(boolean write) {
        verify();
        if (segmentUsage().actions() >= policy.maxActions()) throw new Stop("WORKFLOW_ACTION_LIMIT");
        if (write && segmentUsage().writes() >= policy.maxWrites()) throw new Stop("WORKFLOW_WRITE_LIMIT");
        admit(new Usage(usage.actions() + 1, usage.writes() + (write ? 1 : 0), usage.modelCalls(), usage.corrections()),
            write ? Admission.WRITE : Admission.READ);
    }
    public synchronized void correction() {
        verify();
        if (segmentUsage().corrections() >= policy.maxCorrections()) throw new Stop("WORKFLOW_CORRECTION_LIMIT");
        admit(new Usage(usage.actions(), usage.writes(), usage.modelCalls(), usage.corrections() + 1), Admission.CORRECTION);
    }
    private void admit(Usage next, Admission kind) { admissionRecorder.accept(next, kind); usage = next; }
    public synchronized Usage usage() { return usage; }
    public synchronized Usage segmentUsage() { return usage.minus(segmentStart); }
    public Instant deadline() { return deadline; }
    public void cancel() { cancelled.set(true); }
}
