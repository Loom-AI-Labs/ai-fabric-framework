package ai.fabric.intent.action.connector;

import ai.fabric.intent.orchestration.workflow.WorkflowExecution;
import java.time.Instant;

/**
 * Opt-in contract implemented by the trusted workflow host, never by a tool parameter.
 * The host verifies the current grant and pins the receiver before issuing an opaque,
 * short-lived reference. A lookup references the original operation but cannot execute it.
 */
public interface WorkflowWriteBinding extends WorkflowExecution.Authority {
    boolean requiresWriteBinding();

    Permit authorizeWrite(String action, String operationId, String connectorUrl,
                          boolean lookup, String parametersJson);

    record Permit(String logicalKey, String reference, Instant expiresAt) {
        @Override public String toString() { return "Permit[redacted]"; }
    }

    /** Throw across the governed invocation boundary: FAILED would incorrectly permit a new write. */
    final class Indeterminate extends RuntimeException {
        public Indeterminate() { super("WORKFLOW_WRITE_OUTCOME_UNKNOWN"); }
    }
}
