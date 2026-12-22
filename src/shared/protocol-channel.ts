/**
 * Protocol-channel (sidecar) fallback policy for group dispatch.
 *
 * Pure decision logic, mirrored by macos/Sources/ProtocolChannel.swift.
 * The sidecar reports one of: ok | needs_approval | needs_auth | fallback,
 * plus checkpoint events. A checkpoint with submitted=true means the chat
 * frame was about to be sent (submitted-unconfirmed); a later
 * submitted=false proves the frame never left / was rejected before
 * delivery, so the LAST checkpoint event decides whether a resend could
 * duplicate the message.
 */

export type ProtocolOutcomeKind =
  | "ok"
  | "needs_approval"
  | "needs_auth"
  | "fallback"
  | "spawn_error";

export interface ProtocolCheckpointEvent {
  submitted: boolean;
  nodeId?: string | null;
  sessionId?: string | null;
}

export type ProtocolDecision =
  | "deliver" // reply received, post to group
  | "suspend_approval" // persist approval, wait for the user, never auto-approve
  | "surface_needs_auth" // login expired: show it, no DOM fallback, no member swap
  | "retry_protocol" // pre-submit failure, one automatic retry
  | "fallback_dom" // pre-submit failure after retry: DOM channel may send
  | "reconcile_history"; // submitted-unconfirmed: history check, NEVER resend via DOM

export const PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS = 2; // initial + one retry
export const PROTOCOL_CIRCUIT_THRESHOLD = 3; // consecutive pre-submit failures
export const PROTOCOL_CIRCUIT_OPEN_MS = 10 * 60 * 1000;

/** True when the last checkpoint says the frame may have been delivered. */
export function isSubmittedUnconfirmed(
  checkpoints: ProtocolCheckpointEvent[]
): boolean {
  if (checkpoints.length === 0) return false;
  return checkpoints[checkpoints.length - 1].submitted === true;
}

export function decideProtocolOutcome(input: {
  kind: ProtocolOutcomeKind;
  checkpoints: ProtocolCheckpointEvent[];
  /** 1-based count of protocol attempts already made for this turn. */
  attempt: number;
}): ProtocolDecision {
  const { kind, checkpoints, attempt } = input;
  if (kind === "ok") return "deliver";
  if (kind === "needs_approval") return "suspend_approval";
  if (kind === "needs_auth") {
    // Auth failure after a submitted frame is still submitted-unconfirmed:
    // reconcile instead of declaring the login dead on an unknown outcome.
    return isSubmittedUnconfirmed(checkpoints)
      ? "reconcile_history"
      : "surface_needs_auth";
  }
  // fallback / spawn_error
  if (isSubmittedUnconfirmed(checkpoints)) return "reconcile_history";
  if (attempt < PROTOCOL_MAX_PRE_SUBMIT_ATTEMPTS) return "retry_protocol";
  return "fallback_dom";
}

export interface CircuitState {
  consecutivePreSubmitFailures: number;
  openUntilMs: number;
}

export function emptyCircuit(): CircuitState {
  return { consecutivePreSubmitFailures: 0, openUntilMs: 0 };
}

export function circuitIsOpen(state: CircuitState, nowMs: number): boolean {
  return state.openUntilMs > nowMs;
}

/** Record one pre-submit failure; opens the circuit at the threshold. */
export function circuitRecordFailure(
  state: CircuitState,
  nowMs: number
): CircuitState {
  const failures = state.consecutivePreSubmitFailures + 1;
  return {
    consecutivePreSubmitFailures: failures,
    openUntilMs:
      failures >= PROTOCOL_CIRCUIT_THRESHOLD
        ? nowMs + PROTOCOL_CIRCUIT_OPEN_MS
        : state.openUntilMs,
  };
}

export function circuitRecordSuccess(): CircuitState {
  return emptyCircuit();
}

export interface ApprovalOptionLike {
  label: string;
  decision: string;
  destructive?: boolean;
}

/**
 * A user decision is only ever taken from the approval object's own
 * options. Anything else (stale UI, tampered payload) is rejected.
 */
export function isValidApprovalDecision(
  options: ApprovalOptionLike[] | null | undefined,
  decision: string
): boolean {
  if (!options || !decision) return false;
  return options.some((o) => o.decision === decision);
}

/** Named protocol session title for a group; suffix only on name collision. */
export function protocolSessionTitle(
  groupName: string,
  groupId: string,
  otherGroupNames: string[]
): string {
  const base = `Switcher群聊·${groupName}`;
  if (!otherGroupNames.includes(groupName)) return base;
  return `${base}·${groupId.slice(0, 6)}`;
}
