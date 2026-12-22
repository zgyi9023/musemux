import { createHash } from "node:crypto";
import { test } from "node:test";
import assert from "node:assert/strict";
import {
  MEMORY_BACKUP_SECTIONS,
  SnapshotPartCollector,
  canonicalSnapshotText,
  extractVerifyQuestions,
  isMemoryBackupDue,
  nonEmptySectionCount,
  parseSnapshot,
  pruneMemoryBackups,
  restoreChunkPieces,
  scoreVerifyAnswer,
  snapshotHashInput,
  type MemorySnapshot,
} from "../shared/memory-backup";

const sha256Hex = (utf8: string) =>
  createHash("sha256").update(utf8, "utf8").digest("hex");

function makeSnapshot(overrides: Record<string, string> = {}): MemorySnapshot {
  const sections = MEMORY_BACKUP_SECTIONS.map((name) => ({
    name,
    content: overrides[name] ?? "（无）",
  }));
  return { sections, sha256: sha256Hex(snapshotHashInput(sections)) };
}

const sample = () =>
  makeSnapshot({
    MEMORY: "- 用户喜欢喝手冲咖啡。\n- 正在做《示例项目》项目，版本 6.2.1。",
    USER: "- 名字是 zhang，时区 Asia/Shanghai。\n- 喜欢直接实用的中文回复。",
    SOUL: "温柔治愈型。",
  });

test("parse single-part snapshot + canonical round-trip", () => {
  const snap = sample();
  const text = canonicalSnapshotText(snap);
  const parsed = parseSnapshot(text, sha256Hex);
  assert.equal(parsed.sha256, snap.sha256);
  assert.equal(parsed.sections.length, 9);
  assert.equal(nonEmptySectionCount(parsed.sections), 3);
  assert.equal(canonicalSnapshotText(parsed), text);
});

test("multi-part reassembly: out-of-order + duplicate dedupe", () => {
  const text = canonicalSnapshotText(sample());
  const third = Math.ceil(text.length / 3);
  const pieces = [text.slice(0, third), text.slice(third, third * 2), text.slice(third * 2)];
  const c = new SnapshotPartCollector();
  let out = c.add(`<<<SNAPSHOT-PART 2/3>>>\n${pieces[1]}`);
  assert.deepEqual(out, { kind: "incomplete", nextNeeded: 1, total: 3 });
  out = c.add(`<<<SNAPSHOT-PART 2/3>>>\n${pieces[1]}`); // duplicate
  assert.deepEqual(out, { kind: "incomplete", nextNeeded: 1, total: 3 });
  out = c.add(`<<<SNAPSHOT-PART 3/3>>>\n${pieces[2]}`);
  assert.deepEqual(out, { kind: "incomplete", nextNeeded: 1, total: 3 });
  out = c.add(`<<<SNAPSHOT-PART 1/3>>>\n${pieces[0]}`);
  assert.equal(out.kind, "complete");
  if (out.kind === "complete") {
    // Part bodies join verbatim; the header line's newline belongs to
    // the framing, so reassembly equals the original text.
    assert.equal(parseSnapshot(out.text, sha256Hex).sha256, sample().sha256);
  }
});

test("incomplete / tampered snapshots are rejected", () => {
  const text = canonicalSnapshotText(sample());
  assert.throws(() => parseSnapshot(text.replace("<<<SECTION:GOALS>>>", "<<<SECTION:GOALX>>>"), sha256Hex));
  assert.throws(() => parseSnapshot(text.slice(0, text.length - 80), sha256Hex));
  assert.throws(() => parseSnapshot(text.replace("手冲咖啡", "速溶咖啡"), sha256Hex), /sha256/);
  assert.throws(() => parseSnapshot("没有标记的普通回复", sha256Hex));
  const c = new SnapshotPartCollector();
  c.add("<<<SNAPSHOT-PART 1/2>>>\nabc");
  assert.throws(() => c.add("<<<SNAPSHOT-PART 2/3>>>\ndef"), /不一致/);
  const c2 = new SnapshotPartCollector();
  c2.add("<<<SNAPSHOT-PART 1/2>>>\nabc");
  assert.throws(() => c2.add("无标记回复"), /无标记/);
});

test("prune keeps newest N per account", () => {
  const mk = (id: string, accountId: string, createdAtMs: number) => ({
    id,
    accountId,
    createdAtMs,
  });
  const all = [
    mk("a1", "acc-a", 100),
    mk("a2", "acc-a", 300),
    mk("a3", "acc-a", 200),
    mk("b1", "acc-b", 50),
    mk("b2", "acc-b", 60),
  ];
  const { kept, removed } = pruneMemoryBackups(all, 2);
  assert.deepEqual(kept.map((k) => k.id).sort(), ["a2", "a3", "b1", "b2"]);
  assert.deepEqual(removed.map((r) => r.id), ["a1"]);
  assert.equal(pruneMemoryBackups(all, 0).kept.length, 2); // clamp to >=1 each
});

test("schedule due / catch-up判定", () => {
  const now = 1_000_000_000_000;
  assert.equal(isMemoryBackupDue(true, "daily", null, now), true);
  assert.equal(isMemoryBackupDue(true, "daily", now - 23 * 3600e3, now), false);
  assert.equal(isMemoryBackupDue(true, "daily", now - 24 * 3600e3, now), true);
  assert.equal(isMemoryBackupDue(true, "6h", now - 7 * 3600e3, now), true);
  assert.equal(isMemoryBackupDue(true, "weekly", now - 6 * 24 * 3600e3, now), false);
  assert.equal(isMemoryBackupDue(true, "off", null, now), false);
  assert.equal(isMemoryBackupDue(false, "daily", null, now), false);
});

test("restore chunks stay within 6000 chars with header budget", () => {
  const big = makeSnapshot({ MEMORY: "记忆内容。".repeat(4000) });
  const text = canonicalSnapshotText(big);
  const pieces = restoreChunkPieces(text);
  assert.ok(pieces.length > 2);
  assert.equal(pieces.join(""), text);
  for (const piece of pieces) {
    // Native adds header/instructions (<800 chars) around each piece.
    assert.ok(Array.from(piece).length + 800 <= 6000);
  }
});

test("verify questions extract facts and scoring verdicts", () => {
  const questions = extractVerifyQuestions(sample());
  assert.ok(questions.length >= 2 && questions.length <= 3);
  assert.ok(questions.every((q) => q.question.includes("____")));
  const allRight = questions.map((q, i) => `${i + 1}. ${q.keyword}`).join("\n");
  assert.equal(scoreVerifyAnswer(allRight, questions).verdict, "success");
  assert.equal(scoreVerifyAnswer(questions[0].keyword, questions).verdict, "partial");
  assert.equal(scoreVerifyAnswer("不知道", questions).verdict, "failed");
  assert.equal(scoreVerifyAnswer("", []).verdict, "partial");
});
