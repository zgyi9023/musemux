import { test } from "node:test";
import assert from "node:assert/strict";
import { quotaStaleness, shouldAvoidQuota } from "../shared/quota";

function acc(used: number) {
  return {
    quotaDetail: {
      planLabel: "周限额", planValue: `已使用 ${used}%`, planSubtext: "周限额重置时间：12月27日",
      planUsedPercent: used, extraLabel: null, extraValue: null,
      extraSubtext: null, extraUsedPercent: null,
    },
    quotaText: null, quotaPercent: null,
  };
}

test("avoid threshold", () => {
  assert.equal(shouldAvoidQuota(acc(89), 90), false);
  assert.equal(shouldAvoidQuota(acc(90), 90), true);
  assert.equal(shouldAvoidQuota(acc(100), 90), true);
  assert.equal(shouldAvoidQuota(acc(50), 40), true);
});

test("staleness levels", () => {
  const now = 1_000_000_000_000;
  assert.equal(quotaStaleness(now - 60_000, now).level, "fresh");
  assert.equal(quotaStaleness(now - 7 * 3600_000, now).level, "stale");
  assert.equal(quotaStaleness(now - 25 * 3600_000, now).level, "very_stale");
  assert.equal(quotaStaleness(null, now).level, "unknown");
  assert.match(quotaStaleness(now - 25 * 3600_000, now).label, /过期/);
});
