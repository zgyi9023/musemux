/**
 * Memory backup （记忆备份） shared spec mirror.
 *
 * Native (Mac Swift / Android Kotlin) owns encryption and the protocol
 * channel; this module mirrors the pure snapshot logic so the format is
 * unit-tested on the TS side too and stays byte-identical across ends:
 *
 * - Sync record kind "memoryBackup", recordId "memoryBackup:<backupId>",
 *   payload fields: id, accountId, accountAlias, createdAtMs, deviceId,
 *   sectionCount, sizeBytes, sha256, encryptedSnapshot (base64),
 *   kdfSalt (base64), formatVersion=1.
 * - Snapshot text: <<<SWITCHER-MEMORY-SNAPSHOT v1>>> then fixed
 *   sections <<<SECTION:NAME>>> (MEMORY, USER, IDENTITY, SOUL, TOPICS,
 *   PEOPLE, GROUPS, GOALS, NOTES; empty = "（无）"), ending
 *   <<<END-SNAPSHOT sha256=<hex>>> where hex is SHA-256 of the UTF-8
 *   concatenation of "<NAME>\n<content>\n" in fixed section order.
 * - Long replies split into <<<SNAPSHOT-PART i/n>>> parts that
 *   concatenate verbatim; collector tolerates out-of-order/duplicates.
 * - Encryption (native): sync/backup passphrase -> PBKDF2-HMAC-SHA256
 *   600k -> AES-256-GCM; encryptedSnapshot = base64(nonce‖ct‖tag).
 *   Passphrase-derived (not device-key) so both ends can restore each
 *   other's backups with the same passphrase.
 */

export const MEMORY_BACKUP_SECTIONS = [
  "MEMORY",
  "USER",
  "IDENTITY",
  "SOUL",
  "TOPICS",
  "PEOPLE",
  "GROUPS",
  "GOALS",
  "NOTES",
] as const;

export const MEMORY_BACKUP_EMPTY_SECTION = "（无）";
export const MEMORY_BACKUP_MAX_PARTS = 50;
export const MEMORY_BACKUP_RESTORE_CHUNK_MAX_CHARS = 6000;

export interface MemorySnapshotSection {
  name: string;
  content: string;
}

export interface MemorySnapshot {
  sections: MemorySnapshotSection[];
  sha256: string;
}

function trimSectionContent(raw: string): string {
  return raw.replace(/\r\n/g, "\n").replace(/^\n+/, "").replace(/\n+$/, "");
}

/** Canonical hash input: "<NAME>\n<content>\n" per section, fixed order. */
export function snapshotHashInput(sections: MemorySnapshotSection[]): string {
  let acc = "";
  for (const name of MEMORY_BACKUP_SECTIONS) {
    const content = sections.find((s) => s.name === name)?.content ?? "";
    acc += `${name}\n${content}\n`;
  }
  return acc;
}

export function canonicalSnapshotText(snapshot: MemorySnapshot): string {
  let out = "<<<SWITCHER-MEMORY-SNAPSHOT v1>>>\n";
  for (const s of snapshot.sections) {
    out += `<<<SECTION:${s.name}>>>\n${s.content}\n`;
  }
  out += `<<<END-SNAPSHOT sha256=${snapshot.sha256}>>>\n`;
  return out;
}

export function nonEmptySectionCount(sections: MemorySnapshotSection[]): number {
  return sections.filter((s) => {
    const t = s.content.trim();
    return t.length > 0 && t !== MEMORY_BACKUP_EMPTY_SECTION;
  }).length;
}

/**
 * Parse a complete snapshot. `sha256Hex` is injected (node:crypto in
 * tests) so this module stays environment-agnostic. Incomplete or
 * hash-mismatched snapshots throw; nothing partial is accepted.
 */
export function parseSnapshot(
  text: string,
  sha256Hex: (utf8: string) => string
): MemorySnapshot {
  const lines = text.split("\n");
  const startIdx = lines.findIndex(
    (l) => l.trim() === "<<<SWITCHER-MEMORY-SNAPSHOT v1>>>"
  );
  if (startIdx < 0) throw new Error("快照缺少起始标记，已拒绝保存");
  let declared: string | null = null;
  let endIdx = -1;
  for (let i = startIdx + 1; i < lines.length; i++) {
    const t = lines[i].trim();
    if (t.startsWith("<<<END-SNAPSHOT")) {
      endIdx = i;
      const m = t.match(/sha256=([0-9a-fA-F]+)/);
      declared = m ? m[1].toLowerCase() : null;
      break;
    }
  }
  if (endIdx < 0 || !declared || declared.length !== 64) {
    throw new Error("快照缺少结束标记或 sha256，已拒绝保存（可能被截断）");
  }
  const byName = new Map<string, string>();
  let lastSectionIndex = -1;
  let current: string | null = null;
  let buf: string[] = [];
  const flush = () => {
    if (current !== null) byName.set(current, trimSectionContent(buf.join("\n")));
    buf = [];
  };
  for (let i = startIdx + 1; i < endIdx; i++) {
    const t = lines[i].trim();
    if (t.startsWith("<<<SECTION:") && t.endsWith(">>>")) {
      flush();
      const name = t.slice("<<<SECTION:".length, -3).trim().toUpperCase();
      if (!(MEMORY_BACKUP_SECTIONS as readonly string[]).includes(name)) {
        throw new Error(`快照包含未知段落 ${name}，已拒绝保存`);
      }
      if (byName.has(name)) throw new Error(`快照段落 ${name} 重复，已拒绝保存`);
      const order = (MEMORY_BACKUP_SECTIONS as readonly string[]).indexOf(name);
      if (order <= lastSectionIndex) throw new Error("快照段落顺序错误，已拒绝保存");
      lastSectionIndex = order;
      current = name;
    } else if (current !== null) {
      buf.push(lines[i]);
    }
  }
  flush();
  const missing = MEMORY_BACKUP_SECTIONS.filter((n) => !byName.has(n));
  if (missing.length > 0) {
    throw new Error(`快照残缺，缺少段落 ${missing.join("/")}，已拒绝保存`);
  }
  const sections = MEMORY_BACKUP_SECTIONS.map((name) => ({
    name,
    content: byName.get(name) ?? MEMORY_BACKUP_EMPTY_SECTION,
  }));
  const computed = sha256Hex(snapshotHashInput(sections)).toLowerCase();
  if (computed !== declared) {
    throw new Error("快照 sha256 校验失败（内容可能被截断或改写），已拒绝保存");
  }
  return { sections, sha256: computed };
}

export type PartOutcome =
  | { kind: "complete"; text: string }
  | { kind: "incomplete"; nextNeeded: number; total: number };

export class SnapshotPartCollector {
  private parts = new Map<number, string>();
  private total: number | null = null;

  get nextNeeded(): number | null {
    if (this.total === null) return null;
    for (let i = 1; i <= this.total; i++) {
      if (!this.parts.has(i)) return i;
    }
    return null;
  }

  add(reply: string): PartOutcome {
    const lines = reply.split("\n");
    let headerIdx = -1;
    let partIndex = 0;
    let partTotal = 0;
    for (let i = 0; i < lines.length; i++) {
      const t = lines[i].trim();
      if (!t) continue;
      if (t.startsWith("<<<SNAPSHOT-PART ") && t.endsWith(">>>")) {
        const inner = t.slice("<<<SNAPSHOT-PART ".length, -3);
        const bits = inner.split("/").map((x) => parseInt(x.trim(), 10));
        if (
          bits.length !== 2 ||
          !(bits[0] >= 1) ||
          !(bits[1] >= 1) ||
          bits[0] > bits[1] ||
          bits[1] > MEMORY_BACKUP_MAX_PARTS
        ) {
          throw new Error("快照分片标记无效，已拒绝保存");
        }
        headerIdx = i;
        partIndex = bits[0];
        partTotal = bits[1];
      }
      break;
    }
    if (headerIdx < 0) {
      if (this.total !== null) {
        throw new Error("快照分片中途出现无标记回复，已拒绝保存");
      }
      return { kind: "complete", text: reply };
    }
    if (this.total !== null && this.total !== partTotal) {
      throw new Error(
        `快照分片总数前后不一致（${this.total} vs ${partTotal}），已拒绝保存`
      );
    }
    this.total = partTotal;
    const body = lines.slice(headerIdx + 1).join("\n");
    const existing = this.parts.get(partIndex);
    if (existing !== undefined && existing !== body) {
      throw new Error(`快照分片 ${partIndex} 内容冲突，已拒绝保存`);
    }
    this.parts.set(partIndex, body);
    const next = this.nextNeeded;
    if (next !== null) return { kind: "incomplete", nextNeeded: next, total: partTotal };
    let joined = "";
    for (let i = 1; i <= partTotal; i++) joined += this.parts.get(i) ?? "";
    return { kind: "complete", text: joined };
  }
}

export type MemoryBackupInterval = "off" | "6h" | "daily" | "weekly";

export function memoryBackupIntervalMs(interval: string): number | null {
  switch (interval) {
    case "6h":
      return 6 * 3600 * 1000;
    case "daily":
      return 24 * 3600 * 1000;
    case "weekly":
      return 7 * 24 * 3600 * 1000;
    default:
      return null;
  }
}

export function isMemoryBackupDue(
  enabled: boolean,
  interval: string,
  lastBackupAtMs: number | null | undefined,
  nowMs: number
): boolean {
  const span = memoryBackupIntervalMs(interval);
  if (!enabled || span === null) return false;
  if (!lastBackupAtMs || lastBackupAtMs <= 0) return true;
  return nowMs - lastBackupAtMs >= span;
}

export interface PrunableBackup {
  id: string;
  accountId: string;
  createdAtMs: number;
}

export function clampMemoryBackupKeep(keep: number): number {
  return Math.max(1, Math.min(50, Number.isFinite(keep) ? Math.floor(keep) : 10));
}

/** Keep newest `keep` per account; removed ones become sync tombstones. */
export function pruneMemoryBackups<T extends PrunableBackup>(
  backups: T[],
  keep: number
): { kept: T[]; removed: T[] } {
  const limit = clampMemoryBackupKeep(keep);
  const byAccount = new Map<string, T[]>();
  for (const b of backups) {
    const list = byAccount.get(b.accountId) ?? [];
    list.push(b);
    byAccount.set(b.accountId, list);
  }
  const kept: T[] = [];
  const removed: T[] = [];
  for (const list of byAccount.values()) {
    const sorted = [...list].sort(
      (a, b) => b.createdAtMs - a.createdAtMs || (a.id < b.id ? 1 : -1)
    );
    kept.push(...sorted.slice(0, limit));
    removed.push(...sorted.slice(limit));
  }
  kept.sort((a, b) => b.createdAtMs - a.createdAtMs);
  return { kept, removed };
}

/** Restore chunk payload pieces (headers added natively); each full
 *  message must stay <= 6000 chars. */
export function restoreChunkPieces(snapshotText: string, pieceSize = 5200): string[] {
  const chars = Array.from(snapshotText);
  const pieces: string[] = [];
  for (let i = 0; i < chars.length; i += pieceSize) {
    pieces.push(chars.slice(i, i + pieceSize).join(""));
  }
  return pieces.length > 0 ? pieces : [""];
}

export interface VerifyQuestion {
  question: string;
  keyword: string;
  section: string;
}

const KEYWORD_PATTERNS: Array<{ re: RegExp; score: number }> = [
  { re: /(\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?)/, score: 4 },
  { re: /(\d+(?:\.\d+)?\s*(?:%|岁|年|月|日|天|元|万|亿|kg|cm|MB|GB))/, score: 3 },
  { re: /《([^》]{2,20})》/, score: 3 },
  { re: /[“"]([^”"]{2,20})[”"]/, score: 2 },
  { re: /([A-Z][A-Za-z0-9_-]{2,})/, score: 2 },
  { re: /(\d{2,})/, score: 2 },
];

/** Heuristic fact extraction from MEMORY/USER (mirror of Swift core). */
export function extractVerifyQuestions(
  snapshot: MemorySnapshot,
  maxCount = 3
): VerifyQuestion[] {
  const candidates: Array<{
    score: number;
    sentence: string;
    keyword: string;
    section: string;
  }> = [];
  for (const section of ["MEMORY", "USER"]) {
    const content =
      snapshot.sections.find((s) => s.name === section)?.content ?? "";
    if (content.trim() === MEMORY_BACKUP_EMPTY_SECTION) continue;
    const sentences: string[] = [];
    for (const rawLine of content.split("\n")) {
      let line = rawLine.trim();
      if (line.startsWith("#") || line.startsWith("```") || line.startsWith("|")) {
        continue;
      }
      for (const prefix of ["- ", "* ", "> "]) {
        if (line.startsWith(prefix)) line = line.slice(prefix.length);
      }
      for (const part of line.split(/[。；;.!?！？]/)) {
        const s = part.trim();
        if (s.length >= 8 && s.length <= 120) sentences.push(s);
      }
    }
    for (const s of sentences) {
      if (
        s.includes("[已省略凭据]") ||
        s.includes("http://") ||
        s.includes("https://") ||
        s.includes("<<<")
      ) {
        continue;
      }
      for (const { re, score } of KEYWORD_PATTERNS) {
        const m = s.match(re);
        if (m && m[1] && m[1].length >= 2) {
          candidates.push({ score, sentence: s, keyword: m[1], section });
          break;
        }
      }
    }
  }
  candidates.sort((a, b) => b.score - a.score);
  const out: VerifyQuestion[] = [];
  const used = new Set<string>();
  for (const c of candidates) {
    if (used.has(c.keyword)) continue;
    used.add(c.keyword);
    out.push({
      question: `请填空并简要说明依据：${c.sentence.replace(c.keyword, "____")}`,
      keyword: c.keyword,
      section: c.section,
    });
    if (out.length >= maxCount) break;
  }
  return out;
}

function normalizedForMatch(s: string): string {
  return s.toLowerCase().replace(/[^\p{L}\p{N}]/gu, "");
}

export function scoreVerifyAnswer(
  answer: string,
  questions: VerifyQuestion[]
): { passed: number; total: number; verdict: "success" | "partial" | "failed" } {
  const hay = normalizedForMatch(answer);
  let passed = 0;
  for (const q of questions) {
    const needle = normalizedForMatch(q.keyword);
    if (needle && hay.includes(needle)) passed++;
  }
  const total = questions.length;
  const verdict =
    total === 0 ? "partial" : passed === total ? "success" : passed > 0 ? "partial" : "failed";
  return { passed, total, verdict };
}
