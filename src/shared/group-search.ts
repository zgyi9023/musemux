/**
 * P1 group message search / export / archive-prune (pure logic).
 * Exports never include inline data URLs, local paths, or credentials.
 */
import type { GroupChatMessage, GroupChatRecord } from "./types";

export interface GroupSearchHit {
  groupId: string;
  groupName: string;
  messageId: string;
  senderName: string;
  createdAtMs: number;
  snippet: string;
}

export function searchGroupMessages(
  groups: GroupChatRecord[],
  query: string,
  limit = 100
): GroupSearchHit[] {
  const q = query.trim().toLowerCase();
  if (!q) return [];
  const hits: GroupSearchHit[] = [];
  for (const g of groups) {
    for (const m of g.messages) {
      const hay = `${m.senderName}\n${m.content}`.toLowerCase();
      const idx = hay.indexOf(q);
      if (idx < 0) continue;
      const start = Math.max(0, idx - 40);
      hits.push({
        groupId: g.id,
        groupName: g.name,
        messageId: m.id,
        senderName: m.senderName,
        createdAtMs: m.createdAtMs,
        snippet: m.content.replace(/\s+/g, " ").slice(start, start + 140),
      });
      if (hits.length >= limit) return hits;
    }
  }
  return hits.sort((a, b) => b.createdAtMs - a.createdAtMs);
}

function exportMessage(m: GroupChatMessage): Record<string, unknown> {
  return {
    id: m.id,
    role: m.role,
    sender: m.sender,
    senderName: m.senderName,
    content: m.content,
    createdAtMs: m.createdAtMs,
    status: m.status,
    channel: m.channel ?? null,
    model: m.model ?? null,
    error: m.error,
    attachments: (m.attachments || []).map((a) => ({
      id: a.id, kind: a.kind || "image", name: a.name ?? null,
      mimeType: a.mimeType, sizeBytes: a.sizeBytes ?? null, sha256: a.sha256 ?? null,
    })),
    artifacts: (m.artifacts || []).map((a) => ({
      id: a.id, kind: a.kind, name: a.name ?? null, mimeType: a.mimeType ?? null,
      sizeBytes: a.sizeBytes ?? null, sha256: a.sha256 ?? null,
      saveError: a.saveError ?? null, createdAtMs: a.createdAtMs,
    })),
  };
}

export function exportGroupJson(group: GroupChatRecord, exportedAtMs: number): string {
  return JSON.stringify(
    {
      format: "muse-switcher-group-export-v1",
      exportedAtMs,
      group: {
        id: group.id, name: group.name, members: group.members,
        createdAtMs: group.createdAtMs, workflowMode: group.workflowMode,
        brief: group.brief ?? null,
      },
      messages: group.messages.map(exportMessage),
    },
    null,
    2
  );
}

export function exportGroupMarkdown(group: GroupChatRecord): string {
  const lines: string[] = [`# ${group.name}`, ""];
  if (group.brief?.text) {
    lines.push(`> 团队共享简报 v${group.brief.version}`, ">", `> ${group.brief.text.replace(/\n/g, "\n> ")}`, "");
  }
  for (const m of group.messages) {
    const time = new Date(m.createdAtMs).toISOString();
    lines.push(`## ${m.senderName} · ${time}${m.model ? ` · ${m.model}` : ""}`, "");
    if (m.content) lines.push(m.content, "");
    for (const a of m.attachments || []) {
      lines.push(`- 附件：${a.name || a.kind || "image"}（${a.mimeType}，${a.sizeBytes ?? "?"}B）`);
    }
    for (const a of m.artifacts || []) {
      lines.push(
        `- 产物：${a.name || a.kind}（${a.mimeType || a.kind}，${a.sizeBytes ?? "?"}B${a.saveError ? `，失败：${a.saveError}` : ""}）`
      );
    }
    if (m.error) lines.push(`> 错误：${m.error}`, "");
  }
  return lines.join("\n");
}

/**
 * Retention: a message is pruned only when it is BOTH older than
 * keepDays AND beyond the newest keepCount (safer of the two rules).
 * keepDays<=0 or keepCount<=0 disables that rule; both disabled = no-op.
 */
export function prunePlan(
  messages: Array<{ id: string; createdAtMs: number }>,
  keepDays: number,
  keepCount: number,
  nowMs: number
): { keepIds: string[]; pruneIds: string[] } {
  const sorted = [...messages].sort((a, b) => a.createdAtMs - b.createdAtMs);
  const cutoff = keepDays > 0 ? nowMs - keepDays * 24 * 3600_000 : -Infinity;
  const keepFromIndex = keepCount > 0 ? Math.max(0, sorted.length - keepCount) : 0;
  const keepIds: string[] = [];
  const pruneIds: string[] = [];
  sorted.forEach((m, i) => {
    const oldEnough = keepDays > 0 && m.createdAtMs < cutoff;
    const beyondCount = keepCount > 0 && i < keepFromIndex;
    const prune =
      keepDays > 0 && keepCount > 0 ? oldEnough && beyondCount :
      keepDays > 0 ? oldEnough :
      keepCount > 0 ? beyondCount : false;
    (prune ? pruneIds : keepIds).push(m.id);
  });
  return { keepIds, pruneIds };
}
