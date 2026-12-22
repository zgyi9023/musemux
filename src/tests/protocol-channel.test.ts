import assert from "node:assert/strict";
import test from "node:test";
import {
  circuitIsOpen,
  circuitRecordFailure,
  circuitRecordSuccess,
  decideProtocolOutcome,
  emptyCircuit,
  isSubmittedUnconfirmed,
  isValidApprovalDecision,
  protocolSessionTitle,
  PROTOCOL_CIRCUIT_OPEN_MS,
  PROTOCOL_CIRCUIT_THRESHOLD,
} from "../shared/protocol-channel";

test("ok delivers, needs_approval suspends (never auto-approve)", () => {
  assert.equal(
    decideProtocolOutcome({ kind: "ok", checkpoints: [{ submitted: true }], attempt: 1 }),
    "deliver"
  );
  assert.equal(
    decideProtocolOutcome({
      kind: "needs_approval",
      checkpoints: [{ submitted: true }],
      attempt: 1,
    }),
    "suspend_approval"
  );
});

test("needs_auth surfaces without DOM fallback or swap", () => {
  assert.equal(
    decideProtocolOutcome({ kind: "needs_auth", checkpoints: [], attempt: 1 }),
    "surface_needs_auth"
  );
  assert.equal(
    decideProtocolOutcome({
      kind: "needs_auth",
      checkpoints: [{ submitted: false }],
      attempt: 2,
    }),
    "surface_needs_auth"
  );
});

test("needs_auth after a submitted frame reconciles instead", () => {
  assert.equal(
    decideProtocolOutcome({
      kind: "needs_auth",
      checkpoints: [{ submitted: true, nodeId: "n1" }],
      attempt: 1,
    }),
    "reconcile_history"
  );
});

test("pre-submit failure retries once, then falls back to DOM", () => {
  assert.equal(
    decideProtocolOutcome({ kind: "fallback", checkpoints: [], attempt: 1 }),
    "retry_protocol"
  );
  assert.equal(
    decideProtocolOutcome({
      kind: "fallback",
      checkpoints: [{ submitted: false }],
      attempt: 1,
    }),
    "retry_protocol"
  );
  assert.equal(
    decideProtocolOutcome({ kind: "fallback", checkpoints: [], attempt: 2 }),
    "fallback_dom"
  );
  // Sidecar unavailable (spawn error) is a pre-submit failure class.
  assert.equal(
    decideProtocolOutcome({ kind: "spawn_error", checkpoints: [], attempt: 1 }),
    "retry_protocol"
  );
  assert.equal(
    decideProtocolOutcome({ kind: "spawn_error", checkpoints: [], attempt: 2 }),
    "fallback_dom"
  );
});

test("submitted-unconfirmed never resends via DOM, on any attempt", () => {
  for (const attempt of [1, 2, 3]) {
    assert.equal(
      decideProtocolOutcome({
        kind: "fallback",
        checkpoints: [{ submitted: true, nodeId: "n1" }],
        attempt,
      }),
      "reconcile_history"
    );
  }
});

test("last checkpoint decides: true then false is provably unsent", () => {
  const events = [{ submitted: true }, { submitted: false }];
  assert.equal(isSubmittedUnconfirmed(events), false);
  assert.equal(
    decideProtocolOutcome({ kind: "fallback", checkpoints: events, attempt: 1 }),
    "retry_protocol"
  );
  assert.equal(isSubmittedUnconfirmed([]), false);
  assert.equal(
    isSubmittedUnconfirmed([{ submitted: false }, { submitted: true }]),
    true
  );
});

test("circuit opens after consecutive pre-submit failures, success resets", () => {
  let s = emptyCircuit();
  const now = 1_000_000;
  for (let i = 0; i < PROTOCOL_CIRCUIT_THRESHOLD - 1; i++) {
    s = circuitRecordFailure(s, now);
    assert.equal(circuitIsOpen(s, now), false);
  }
  s = circuitRecordFailure(s, now);
  assert.equal(circuitIsOpen(s, now), true);
  assert.equal(circuitIsOpen(s, now + PROTOCOL_CIRCUIT_OPEN_MS + 1), false);
  assert.deepEqual(circuitRecordSuccess(), emptyCircuit());
});

test("approval decision must come from the approval options", () => {
  const options = [
    { label: "允许一次", decision: "allow_once" },
    { label: "拒绝", decision: "deny", destructive: true },
  ];
  assert.equal(isValidApprovalDecision(options, "allow_once"), true);
  assert.equal(isValidApprovalDecision(options, "deny"), true);
  assert.equal(isValidApprovalDecision(options, "allow_always"), false);
  assert.equal(isValidApprovalDecision(options, ""), false);
  assert.equal(isValidApprovalDecision(null, "allow_once"), false);
  assert.equal(isValidApprovalDecision([], "allow_once"), false);
});

test("protocol session title: named per group, suffix only on collision", () => {
  assert.equal(protocolSessionTitle("测试", "abcdef123456", ["别的群"]), "Switcher群聊·测试");
  assert.equal(
    protocolSessionTitle("测试", "abcdef123456", ["测试"]),
    "Switcher群聊·测试·abcdef"
  );
});
