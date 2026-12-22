/**
 * P1 team shared brief: versioned group brief, changed-segment delivery,
 * per-member acknowledgement. Pure logic mirrored in Swift/Kotlin.
 */
import type { GroupBrief } from "./types";

export function nextBriefVersion(current: GroupBrief | null | undefined): number {
  return (current?.version || 0) + 1;
}

/** Lines added/changed in `next` relative to `prev` (order preserved). */
export function briefChangedLines(prev: string, next: string): string[] {
  const prevSet = new Set(
    prev.split("\n").map((l) => l.trim()).filter(Boolean)
  );
  return next
    .split("\n")
    .map((l) => l.trimEnd())
    .filter((l) => l.trim() && !prevSet.has(l.trim()));
}

export interface BriefDelivery {
  /** Segment to inject into the member prompt ("" = nothing new). */
  segment: string;
  /** Brief version this delivery acknowledges. */
  version: number;
}

/**
 * What to deliver to a member who last acknowledged `ackVersion`:
 * - up to date: nothing
 * - exactly one version behind and prevText known: changed lines only
 * - otherwise (new member / missed versions): full brief
 */
export function briefDeliveryFor(
  brief: GroupBrief | null | undefined,
  ackVersion: number
): BriefDelivery {
  if (!brief || !brief.text.trim()) return { segment: "", version: ackVersion };
  if (ackVersion >= brief.version) return { segment: "", version: brief.version };
  if (ackVersion === brief.version - 1 && typeof brief.prevText === "string") {
    const changed = briefChangedLines(brief.prevText, brief.text);
    if (changed.length > 0) {
      return {
        segment: `[团队共享简报 v${brief.version} 变更段]\n${changed.join("\n")}`,
        version: brief.version,
      };
    }
    return {
      segment: `[团队共享简报 v${brief.version}]（本版仅删减内容，以最新版为准）\n${brief.text}`,
      version: brief.version,
    };
  }
  return {
    segment: `[团队共享简报 v${brief.version}]\n${brief.text}`,
    version: brief.version,
  };
}
