import { test } from "node:test";
import assert from "node:assert/strict";
import {
  exportGroupJson, exportGroupMarkdown, prunePlan, searchGroupMessages,
} from "../shared/group-search";
import type { GroupChatRecord } from "../shared/types";

function group(): GroupChatRecord {
  return {
    id: "g1", name: "测试群", members: [], createdAtMs: 1,
    sharedContext: "", sharedSkills: [], memberRoles: [],
    workflowMode: "parallel", maxRelayHops: 2, threadBindings: [],
    brief: { version: 2, text: "目标A", updatedAtMs: 2 },
    messages: [
      {
        id: "m1", role: "user", sender: null, senderName: "我",
        content: "请做视频回群验证", createdAtMs: 1000, status: "done",
        targets: [], error: null,
        attachments: [{
          id: "a1", kind: "video", name: "clip.mp4", mimeType: "video/mp4",
          dataUrl: "", sizeBytes: 10, localPath: "/secret/path/clip.mp4", sha256: "ab",
        }],
      },
      {
        id: "m2", role: "assistant", sender: { kind: "muse", id: "x" },
        senderName: "成员B", content: "视频已生成", createdAtMs: 2000,
        status: "done", targets: [], error: null, model: "默认模型",
      },
    ],
  } as GroupChatRecord;
}

test("cross-group search", () => {
  const hits = searchGroupMessages([group()], "视频");
  assert.equal(hits.length, 2);
  assert.equal(hits[0].messageId, "m2");
  assert.equal(searchGroupMessages([group()], "不存在").length, 0);
  assert.equal(searchGroupMessages([group()], " ").length, 0);
});

test("export strips local paths and data urls", () => {
  const json = exportGroupJson(group(), 123);
  assert.doesNotMatch(json, /secret/);
  assert.match(json, /clip\.mp4/);
  const md = exportGroupMarkdown(group());
  assert.match(md, /# 测试群/);
  assert.match(md, /团队共享简报 v2/);
  assert.match(md, /默认模型/);
});

test("prune requires both age and count when both set", () => {
  const now = 100 * 24 * 3600_000;
  const msgs = Array.from({ length: 10 }, (_, i) => ({
    id: `m${i}`, createdAtMs: i * 24 * 3600_000,
  }));
  // keep 90d (cutoff day10) + newest 3: only messages both old and beyond count
  const plan = prunePlan(msgs, 90, 3, now);
  assert.deepEqual(plan.keepIds, ["m7", "m8", "m9"]);
  assert.equal(plan.pruneIds.length, 7);
  assert.equal(prunePlan(msgs, 0, 0, now).pruneIds.length, 0);
  assert.equal(prunePlan(msgs, 0, 3, now).pruneIds.length, 7);
});
