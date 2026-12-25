package ai.fabric.execution.state;

import ai.fabric.execution.gateway.ExecutionHandleStatus;
import ai.fabric.execution.specialist.SpecialistId;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Storage-neutral durable state for one bounded specialist job.
 */
public record DurableExecutionRecord(
    String invocationId,
    SpecialistId specialistId,
    String specialistContentHash,
    String accessFingerprint,
    String idempotencyFingerprint,
    String requestFingerprint,
    String protectedRequest,
    String protectedResult,
    ExecutionHandleStatus status,
    String failureReason,
    Instant deadline,
    Instant createdAt,
    Instant updatedAt,
    Instant completedAt,
    Instant expiresAt,
    String leaseOwner,
    Instant leaseUntil,
    int attemptCount,
    long version,
    String protectedWorkflowCheckpoint,
    String goalAuthorityReference,
    Instant nextEligibleAt,
    boolean goalNotificationPending,
    boolean externalGoal
) {
    private static final Pattern SHA_256 = Pattern.compile("[a-f0-9]{64}");

    public DurableExecutionRecord(String invocationId, SpecialistId specialistId, String specialistContentHash,
        String accessFingerprint, String idempotencyFingerprint, String requestFingerprint, String protectedRequest,
        String protectedResult, ExecutionHandleStatus status, String failureReason, Instant deadline,
        Instant createdAt, Instant updatedAt, Instant completedAt, Instant expiresAt, String leaseOwner,
        Instant leaseUntil, int attemptCount, long version, String protectedWorkflowCheckpoint,
        String goalAuthorityReference, Instant nextEligibleAt, boolean goalNotificationPending) {
        this(invocationId, specialistId, specialistContentHash, accessFingerprint, idempotencyFingerprint,
            requestFingerprint, protectedRequest, protectedResult, status, failureReason, deadline, createdAt,
            updatedAt, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version, protectedWorkflowCheckpoint,
            goalAuthorityReference, nextEligibleAt, goalNotificationPending, false);
    }

    public DurableExecutionRecord(String invocationId, SpecialistId specialistId, String specialistContentHash,
        String accessFingerprint, String idempotencyFingerprint, String requestFingerprint, String protectedRequest,
        String protectedResult, ExecutionHandleStatus status, String failureReason, Instant deadline,
        Instant createdAt, Instant updatedAt, Instant completedAt, Instant expiresAt, String leaseOwner,
        Instant leaseUntil, int attemptCount, long version, String protectedWorkflowCheckpoint) {
        this(invocationId, specialistId, specialistContentHash, accessFingerprint, idempotencyFingerprint,
            requestFingerprint, protectedRequest, protectedResult, status, failureReason, deadline, createdAt,
            updatedAt, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version, protectedWorkflowCheckpoint,
            null, null, false);
    }

    public DurableExecutionRecord(String invocationId, SpecialistId specialistId, String specialistContentHash,
        String accessFingerprint, String idempotencyFingerprint, String requestFingerprint, String protectedRequest,
        String protectedResult, ExecutionHandleStatus status, String failureReason, Instant deadline,
        Instant createdAt, Instant updatedAt, Instant completedAt, Instant expiresAt, String leaseOwner,
        Instant leaseUntil, int attemptCount, long version) {
        this(invocationId, specialistId, specialistContentHash, accessFingerprint, idempotencyFingerprint,
            requestFingerprint, protectedRequest, protectedResult, status, failureReason, deadline, createdAt,
            updatedAt, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version, null);
    }

    public DurableExecutionRecord withWorkflowCheckpoint(String checkpoint, Instant now) {
        if (status != ExecutionHandleStatus.RUNNING || leaseOwner == null)
            throw new IllegalStateException("A workflow checkpoint requires an owned running execution");
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, protectedResult, status, failureReason,
            deadline, createdAt, now, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version + 1, checkpoint,
            goalAuthorityReference, nextEligibleAt, goalNotificationPending, externalGoal);
    }

    public boolean assignmentParent() {
        return !externalGoal && goalAuthorityReference != null
            && goalAuthorityReference.startsWith(ai.fabric.execution.gateway.GoalExecutionRequest.TEAM_PREFIX);
    }
    public boolean waitCapable() { return externalGoal || assignmentParent(); }
    public boolean goalExecution() { return goalAuthorityReference != null; }

    public DurableExecutionRecord withGoalAuthority(String reference) {
        return withGoalAuthority(reference, false);
    }

    public DurableExecutionRecord withGoalAuthority(String reference, boolean external) {
        if (reference == null || reference.isBlank() || reference.length() > 512 || status != ExecutionHandleStatus.QUEUED)
            throw new IllegalArgumentException("Invalid durable goal authority reference");
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, protectedResult, status, failureReason,
            deadline, createdAt, updatedAt, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version,
            protectedWorkflowCheckpoint, reference, null, false, external);
    }

    /** Release the claim without spending a recovery attempt; wake never resets prior crash history. */
    public DurableExecutionRecord externalWait(String result, String checkpoint, boolean wake, Instant now) {
        if (!waitCapable() || !now.isBefore(deadline) || checkpoint == null
            || (status != ExecutionHandleStatus.RUNNING && !(wake && status == ExecutionHandleStatus.WAITING_EXTERNAL)))
            throw new IllegalStateException("Invalid external wait transition");
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, wake ? null : result,
            wake ? ExecutionHandleStatus.QUEUED : ExecutionHandleStatus.WAITING_EXTERNAL, null,
            deadline, createdAt, now, null, expiresAt, null, null,
            status == ExecutionHandleStatus.RUNNING ? Math.max(0, attemptCount - 1) : attemptCount, version + 1,
            checkpoint, goalAuthorityReference, null, true, externalGoal);
    }

    public DurableExecutionRecord goalTransition(ExecutionHandleStatus newStatus, String result, String reason,
        Instant eligibleAt, Instant now, boolean successfulSegment) {
        if (!goalExecution() || terminal() || status == ExecutionHandleStatus.WAITING_EXTERNAL || (newStatus != ExecutionHandleStatus.YIELDED
            && newStatus != ExecutionHandleStatus.PAUSED && newStatus != ExecutionHandleStatus.QUEUED))
            throw new IllegalStateException("Invalid nonterminal goal transition");
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, result, newStatus, reason,
            deadline, createdAt, now, null, expiresAt, null, null,
            newStatus == ExecutionHandleStatus.QUEUED ? 0 : successfulSegment ? Math.max(0, attemptCount - 1) : attemptCount, version + 1,
            protectedWorkflowCheckpoint, goalAuthorityReference, eligibleAt, true, externalGoal);
    }

    public DurableExecutionRecord controlled(ExecutionHandleStatus newStatus, String result, String checkpoint,
        String reason, Instant now, Duration retention) {
        boolean expired = waitCapable() && newStatus == ExecutionHandleStatus.EXPIRED && !now.isBefore(deadline);
        if (!goalExecution() || terminal() || (newStatus == ExecutionHandleStatus.QUEUED && status != ExecutionHandleStatus.PAUSED)
            || (!expired && newStatus != ExecutionHandleStatus.QUEUED
            && newStatus != ExecutionHandleStatus.PAUSED && newStatus != ExecutionHandleStatus.CANCELLED))
            throw new IllegalStateException("Invalid goal control transition");
        boolean stopped = expired || newStatus == ExecutionHandleStatus.CANCELLED;
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, result, newStatus, reason, deadline, createdAt,
            now, stopped ? now : null, stopped ? now.plus(retention) : expiresAt, null, null,
            newStatus == ExecutionHandleStatus.QUEUED ? 0 : attemptCount, version + 1, checkpoint,
            goalAuthorityReference, newStatus == ExecutionHandleStatus.QUEUED ? now : null, true, externalGoal);
    }

    public DurableExecutionRecord notificationDelivered() {
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, protectedResult, status, failureReason,
            deadline, createdAt, updatedAt, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version + 1,
            protectedWorkflowCheckpoint, goalAuthorityReference, nextEligibleAt, false, externalGoal);
    }

    public DurableExecutionRecord withFencedWorkflowOutcome(String checkpoint, Instant now) {
        if (status != ExecutionHandleStatus.PAUSED && status != ExecutionHandleStatus.CANCELLED && status != ExecutionHandleStatus.EXPIRED)
            throw new IllegalStateException("Receipt settlement requires an explicit control fence");
        return new DurableExecutionRecord(invocationId, specialistId, specialistContentHash, accessFingerprint,
            idempotencyFingerprint, requestFingerprint, protectedRequest, protectedResult, status, failureReason,
            deadline, createdAt, now, completedAt, expiresAt, leaseOwner, leaseUntil, attemptCount, version + 1,
            checkpoint, goalAuthorityReference, nextEligibleAt, goalExecution(), externalGoal);
    }

    public DurableExecutionRecord {
        invocationId = requireText(invocationId, "invocationId");
        Objects.requireNonNull(specialistId, "specialistId is required");
        specialistContentHash = requireHash(
            specialistContentHash,
            "specialistContentHash"
        );
        accessFingerprint = requireHash(
            accessFingerprint,
            "accessFingerprint"
        );
        idempotencyFingerprint = optionalHash(
            idempotencyFingerprint,
            "idempotencyFingerprint"
        );
        requestFingerprint = requireHash(
            requestFingerprint,
            "requestFingerprint"
        );
        protectedRequest = requireText(
            protectedRequest,
            "protectedRequest"
        );
        Objects.requireNonNull(status, "status is required");
        if ((externalGoal && (goalAuthorityReference == null || goalAuthorityReference.isBlank()))
            || (status == ExecutionHandleStatus.WAITING_EXTERNAL && (!(externalGoal || goalAuthorityReference != null && goalAuthorityReference.startsWith(ai.fabric.execution.gateway.GoalExecutionRequest.TEAM_PREFIX)) || leaseOwner != null
                || nextEligibleAt != null || protectedWorkflowCheckpoint == null)))
            throw new IllegalArgumentException("An external wait requires an unleased, bound goal checkpoint");
        failureReason = normalizeOptional(failureReason);
        Objects.requireNonNull(deadline, "deadline is required");
        Objects.requireNonNull(createdAt, "createdAt is required");
        Objects.requireNonNull(updatedAt, "updatedAt is required");
        Objects.requireNonNull(expiresAt, "expiresAt is required");
        leaseOwner = normalizeOptional(leaseOwner);
        if ((leaseOwner == null) != (leaseUntil == null)) {
            throw new IllegalArgumentException(
                "leaseOwner and leaseUntil must be set together"
            );
        }
        if (attemptCount < 0) {
            throw new IllegalArgumentException(
                "attemptCount must not be negative"
            );
        }
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative");
        }
        if (isTerminal(status) && completedAt == null) {
            throw new IllegalArgumentException(
                "terminal execution requires completedAt"
            );
        }
    }

    public static DurableExecutionRecord queued(
        String invocationId,
        SpecialistId specialistId,
        String specialistContentHash,
        String accessFingerprint,
        String idempotencyFingerprint,
        String requestFingerprint,
        String protectedRequest,
        Instant deadline,
        Instant now,
        Duration retention
    ) {
        Objects.requireNonNull(retention, "retention is required");
        return new DurableExecutionRecord(
            invocationId,
            specialistId,
            specialistContentHash,
            accessFingerprint,
            idempotencyFingerprint,
            requestFingerprint,
            protectedRequest,
            null,
            ExecutionHandleStatus.QUEUED,
            null,
            deadline,
            now,
            now,
            null,
            later(deadline, now).plus(retention),
            null,
            null,
            0,
            0
        );
    }

    public boolean terminal() {
        return isTerminal(status);
    }

    public boolean claimable(Instant now, int maxAttempts) {
        Objects.requireNonNull(now, "now is required");
        if (terminal() || !now.isBefore(deadline)
            || attemptCount >= maxAttempts) {
            return false;
        }
        return status == ExecutionHandleStatus.QUEUED
            || (status == ExecutionHandleStatus.YIELDED && (nextEligibleAt == null || !now.isBefore(nextEligibleAt)))
            || (
                status == ExecutionHandleStatus.RUNNING
                    && leaseUntil != null
                    && !leaseUntil.isAfter(now)
            );
    }

    public DurableExecutionRecord claimed(
        String workerId,
        Instant now,
        Instant newLeaseUntil
    ) {
        workerId = requireText(workerId, "workerId");
        Objects.requireNonNull(now, "now is required");
        if (waitCapable() && !claimable(now, Integer.MAX_VALUE))
            throw new IllegalStateException("External goal is not eligible for a claim");
        Objects.requireNonNull(
            newLeaseUntil,
            "newLeaseUntil is required"
        );
        if (!newLeaseUntil.isAfter(now)) {
            throw new IllegalArgumentException(
                "newLeaseUntil must be after now"
            );
        }
        return copy(
            protectedResult,
            ExecutionHandleStatus.RUNNING,
            "GOAL_RESUME_REQUESTED".equals(failureReason) ? failureReason : null,
            now,
            completedAt,
            expiresAt,
            workerId,
            newLeaseUntil,
            attemptCount + 1
        );
    }

    public DurableExecutionRecord completed(
        ExecutionHandleStatus terminalStatus,
        String result,
        String reason,
        Instant now,
        Duration retention
    ) {
        if (!isTerminal(terminalStatus)) {
            throw new IllegalArgumentException(
                "completed status must be terminal"
            );
        }
        Objects.requireNonNull(now, "now is required");
        Objects.requireNonNull(retention, "retention is required");
        return copy(
            result,
            terminalStatus,
            reason,
            now,
            now,
            now.plus(retention),
            null,
            null,
            attemptCount
        );
    }

    private DurableExecutionRecord copy(
        String result,
        ExecutionHandleStatus newStatus,
        String reason,
        Instant newUpdatedAt,
        Instant newCompletedAt,
        Instant newExpiresAt,
        String newLeaseOwner,
        Instant newLeaseUntil,
        int newAttemptCount
    ) {
        return new DurableExecutionRecord(
            invocationId,
            specialistId,
            specialistContentHash,
            accessFingerprint,
            idempotencyFingerprint,
            requestFingerprint,
            protectedRequest,
            result,
            newStatus,
            reason,
            deadline,
            createdAt,
            newUpdatedAt,
            newCompletedAt,
            newExpiresAt,
            newLeaseOwner,
            newLeaseUntil,
            newAttemptCount,
            version + 1,
            protectedWorkflowCheckpoint,
            goalAuthorityReference,
            nextEligibleAt,
            goalExecution() && isTerminal(newStatus) || goalNotificationPending,
            externalGoal
        );
    }

    private static boolean isTerminal(ExecutionHandleStatus status) {
        return status == ExecutionHandleStatus.SUCCEEDED
            || status == ExecutionHandleStatus.FAILED
            || status == ExecutionHandleStatus.CANCELLED
            || status == ExecutionHandleStatus.REJECTED
            || status == ExecutionHandleStatus.EXPIRED;
    }

    private static Instant later(Instant first, Instant second) {
        return first.isAfter(second) ? first : second;
    }

    private static String optionalHash(String value, String field) {
        String normalized = normalizeOptional(value);
        return normalized == null ? null : requireHash(normalized, field);
    }

    private static String requireHash(String value, String field) {
        String normalized = requireText(value, field);
        if (!SHA_256.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                field + " must be a lowercase SHA-256 value"
            );
        }
        return normalized;
    }

    private static String requireText(String value, String field) {
        String normalized = normalizeOptional(value);
        if (normalized == null) {
            throw new IllegalArgumentException(field + " is required");
        }
        return normalized;
    }

    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
