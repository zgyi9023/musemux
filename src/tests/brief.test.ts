import { test } from "node:test";
import assert from "node:assert/strict";
import { briefChangedLines, briefDeliveryFor, nextBriefVersion } from "../shared/brief";

test("brief version increments", () => {
  assert.equal(nextBriefVersion(null), 1);
  assert.equal(nextBriefVersion({ version: 3, text: "x", updatedAtMs: 1 }), 4);
});

test("changed lines only", () => {
  assert.deepEqual(briefChangedLines("a\nb\nc", "a\nB2\nc\nd"), ["B2", "d"]);
});

test("delivery: up-to-date, one-behind diff, new member full", () => {
  const brief = { version: 2, text: "目标A\n截止周五", prevText: "目标A", updatedAtMs: 2 };
  assert.equal(briefDeliveryFor(brief, 2).segment, "");
  const diff = briefDeliveryFor(brief, 1);
  assert.match(diff.segment, /变更段/);
  assert.match(diff.segment, /截止周五/);
  assert.doesNotMatch(diff.segment, /目标A\n/);
  assert.equal(diff.version, 2);
  const full = briefDeliveryFor(brief, 0);
  assert.match(full.segment, /团队共享简报 v2/);
  assert.match(full.segment, /目标A/);
  assert.equal(briefDeliveryFor(null, 0).segment, "");
});
