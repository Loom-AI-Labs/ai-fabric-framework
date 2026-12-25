# Bounded Read/Write Workflows

Workflows are an opt-in execution posture for an existing native specialist.
The model chooses one next action, observes its approved result, and chooses
again. Existing chat, read planning and specialist chains are unchanged when
workflow execution is disabled, which is the default.

For opt-in durable goals, nonterminal segment continuation, current directive
revisions and scoped profile focus, see [Goal Execution](goal-execution-contract.md).
The limits and terminal stops described below remain the ordinary bounded mode.

```yaml
execution:
  strategy: BOUNDED_ITERATIVE
  writePolicy: ACTION_POLICY
  workflow:
    enabled: true
    maxActions: 8
    maxWrites: 3
    maxModelCalls: 16
    maxCorrections: 2
    timeout: PT120S
capabilities:
  actions:
    visible: [read_draft, check_draft, update_draft]
    requestableReads: [read_draft, check_draft]
    proposableWrites: [update_draft]
```

This is a fragment of a normal `Specialist` manifest, not a new deployment mode.
The specialist still declares its input/output schemas, instructions, limits
and conversation contract. Its visible tools are intersected with the caller's
effective capabilities. A manifest cannot create permission to execute a tool.

## Host Integration

The application implements `WorkflowExecutionBindingProvider` and returns a
trusted `WorkflowExecution` for the registered definition and verified request.
Never deserialize that binding from a chat body. It supplies:

- A stable work ID and request, authority and definition fingerprints.
- The narrower of published policy and verified request limits/deadlines.
- A leased `WorkflowCheckpointStore` and current authorization checks.
- Approved observation projection and receiver receipt reconciliation.
- Optional typed, noncommitted validation findings eligible for correction.

`DurableWorkflowCheckpointStore` uses the existing encrypted durable execution
record and lease. The host must use a real durable repository and configured
encryption/fingerprint keys. There is no implicit production in-memory store.

The normal gateway opens the root model-call scope before its preflight and
keeps it through output binding. Planner calls, structured repairs and any
inherited child work use that root allowance. Child scopes cannot replace it.
Model limits are distinct from the application's financial/provider ledger;
hosts must retain their existing provider accounting and admission guards.

### Internal checkpoints and live authorization

By default the runner uses full authorization throughout. A trusted host can
implement `WorkflowExecution.Authority.verifyCheckpointAndGetGuard` to check
an already admitted segment locally. Check the current work owner, lease,
deadline, control epoch, pause/cancellation state and budget on every call.
Return only the exact guard just checked. This is an execution hook, never
a model parameter, a new grant or a time-based permission cache.

- Use the local path only for internal planning transitions, read and
  correction accounting, and bookkeeping before a governed dispatch.
- Verify live at admission, resume, every model call (including corrections),
  write reservation, actual handler access, reconciliation and completion.
  The bound guard's `verifyBeforeAction` must independently check current
  authority. A different or absent guard cannot substitute for it.
- Check current ownership and permission at the receiver in the transaction
  that accesses the resource. A revoked login must block the next external
  boundary even if the previous local checkpoint passed. Keep the original
  lease deadline; do not extend it on an internal check.
- For a custom runner adapter, `Actions.verifyCheckpoint` and
  `Actions.verifyDispatch` default to full checks. Override the latter only
  if an independent live check immediately precedes the handler. Planning
  providers must use the root model-call scope, including inherited work.

## Effects and Confirmation

All action dispatch uses `DefaultGovernedActionInvocationService`. Registered
READ tools remain READ, and draft writers remain genuine WRITE tools. With
`ACTION_POLICY`, a writer whose actual policy does not require confirmation can
execute immediately. Confirmation-required writers pause with one ordinary
pending proposal; they are not silently treated as confirmed.

The host's existing proposal lifecycle authorizes and executes a confirmed
operation. Only then may its trusted authority request
`resumeConfirmedReceipt()`. The runner reconciles the original operation's
receiver receipt before continuing; it does not dispatch the writer again.
Without an executed receipt the work remains paused. The original deadline,
scope, counters and definition still apply. The host must connect its real
confirmation lifecycle; a model or request boolean is not confirmation.

Before dispatch, each step records a stable operation ID and parameter
fingerprint. Receiver mutation and idempotency receipt must commit atomically
in the receiver's transaction. A lost response is an unknown effect until
receipt readback resolves it. A different payload under the same operation ID
is a conflict, not another attempt. Distinct corrective writes use distinct
step IDs, even if they call the same action.

## Stops and Privacy

`NEEDS_INPUT`, unsupported work, actual authorization denial, cancellation,
provider unavailability, funding limits and deadlines stop the loop. Only typed
parameter or candidate-validation findings may use the correction allowance.
No phrase matcher judges the model's message, and there is no canned-answer or
unconfigured extra-generation fallback.

Completed effects survive narration failure and cancellation. Public work
metadata contains actual step identities, effects, counters and stop codes,
not private parameters, credentials or raw observations. Preview blocks writes.
Cancellation is not rollback of a committed receiver transaction.

When canonical conversation control owns history, keep specialist validated-turn
recording disabled and supply its approved snapshot instead of starting a second
history owner. `ConversationMessageProtection` is an optional host SPI for
protecting canonical message bodies at rest; existing products remain unchanged
by default. `INTERRUPT_AI` advances the control epoch without closing the owned
conversation. Application erasure should retain closed ownership tombstones and
independent financial records while removing private content.

## Nested inputs and repair

For a typed action, use `AIActionParamSchema.items` for an array and
`properties` plus `requiredProperties` for each closed object. A child can
declare `requiredWhen`: the property must be present if any named sibling
has one of the listed literal string values. A child's existing type and
null rules still apply. For example, the schema below requires an amount
on an ADD line, without imposing it on DELETE:

```java
var line = AIActionParamSchema.builder().type(AIActionParamType.OBJECT)
    .requiredProperties(List.of("kind"))
    .properties(Map.of(
        "kind", AIActionParamSchema.builder().type(AIActionParamType.STRING)
            .allowedValues(List.of("ADD", "DELETE")).build(),
        "amount", AIActionParamSchema.builder().type(AIActionParamType.NUMBER)
            .requiredWhen(Map.of("kind", List.of("ADD"))).build()))
    .example(Map.of("kind", "ADD", "amount", 1)).build();
```

Examples must be public, synthetic and appropriate to the action. They are
not defaults, approvals or evidence. Test them against the declared contract.
For small teams the prompt can omit empty schema metadata before switching
to summary/discovery; the execution contract and prompt limits do not change.

An INVALID typed input can produce `parameterFeedback` in the rejected step's
observation. The first actionable object can report its position, missing
fields, unexpected short identifiers and applicable enum choices. This
does not echo values or parse provider/receiver error text. The planner
chooses the repair. No aliases are inferred, no operations are replayed and
the existing correction limits continue to apply. Native JSON Schema,
receiver validation, denial and unknown-outcome handling are separate.

## Declared Completion Contracts

A trusted host can optionally implement `WorkflowExecution.Authority.validateCompletion`.
It returns a bounded `CompletionFinding` only when the requested execution outcome
is not established by actual observations or receipts. For example, an explicit
draft-save command cannot be completed from a validation-only receipt while its
checked changes remain unapplied. A no-op or preview does not require a write.

This protects an execution-result contract, not semantic confidence or answer
wording. Do not classify a model's prose, require an arbitrary number of actions,
or invent a replacement action. The finding is supplied to the model within the
same correction, call, action and deadline allowance. The model still selects the
next authorized action or chooses NEEDS_INPUT/UNSUPPORTED. Zero corrections stops
with visible findings; completion checks never dispatch effects automatically.
Existing hosts return no finding by default. Ordinary chat and read-only flows
remain unchanged. Schema repair also receives a bounded decision-contract detail
without provider exception bodies or raw invalid model output.

The planner requests provider-native JSON-object output through the existing
provider-neutral hints. Its dynamic action-parameter maps remain framework
validated, not constrained to a lossy strict provider schema. Multiple malformed
decisions can be repaired within the configured correction/no-progress/call
limits. A malformed reply after an executed write retains the receipt and lets
the model decide its next step; narration failure never replays that write.
Internal repair instructions remain diagnostic findings, not customer speech.
