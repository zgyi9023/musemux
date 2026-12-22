/**
 * P1 artifact-body incremental sync (pure logic, mirrored in Swift/Kotlin).
 * Bodies are split into 512KB chunks, each an encrypted WebDAV shard
 * `artifactChunk:<sha256>:<index>`; the `artifact:<sha256>` record carries
 * metadata only (legacy records with inline dataBase64 still apply).
 * Hash dedupe: identical bodies share one chunk set.
 */

export const ARTIFACT_CHUNK_BYTES = 512 * 1024;
export const ARTIFACT_SYNC_DEFAULT_MAX_FILE_BYTES = 25 * 1024 * 1024;
export const ARTIFACT_SYNC_DEFAULT_MAX_TOTAL_BYTES = 200 * 1024 * 1024;

export interface ArtifactChunkPlan {
  sha256: string;
  sizeBytes: number;
  chunkCount: number;
  chunkBytes: number;
}

export function planArtifactChunks(sha256: string, sizeBytes: number): ArtifactChunkPlan {
  const chunkCount = Math.max(1, Math.ceil(sizeBytes / ARTIFACT_CHUNK_BYTES));
  return { sha256, sizeBytes, chunkCount, chunkBytes: ARTIFACT_CHUNK_BYTES };
}

export function artifactChunkRecordId(sha256: string, index: number): string {
  return `artifactChunk:${sha256}:${index}`;
}

export function parseArtifactChunkRecordId(
  recordId: string
): { sha256: string; index: number } | null {
  const parts = recordId.split(":");
  if (parts.length !== 3 || parts[0] !== "artifactChunk") return null;
  const index = Number(parts[2]);
  if (!parts[1] || !Number.isInteger(index) || index < 0) return null;
  return { sha256: parts[1], index };
}

/** Select bodies to sync under caps, deduped by sha256, stable order. */
export function selectArtifactBodies<T extends { sha256: string; sizeBytes: number }>(
  bodies: T[],
  maxFileBytes: number,
  maxTotalBytes: number
): { selected: T[]; skipped: Array<{ sha256: string; reason: string }> } {
  const seen = new Set<string>();
  const selected: T[] = [];
  const skipped: Array<{ sha256: string; reason: string }> = [];
  let total = 0;
  for (const b of bodies) {
    if (!b.sha256 || seen.has(b.sha256)) continue;
    seen.add(b.sha256);
    if (b.sizeBytes <= 0) {
      skipped.push({ sha256: b.sha256, reason: "empty" });
    } else if (b.sizeBytes > maxFileBytes) {
      skipped.push({ sha256: b.sha256, reason: "over-file-cap" });
    } else if (total + b.sizeBytes > maxTotalBytes) {
      skipped.push({ sha256: b.sha256, reason: "over-total-cap" });
    } else {
      total += b.sizeBytes;
      selected.push(b);
    }
  }
  return { selected, skipped };
}

/**
 * Metadata consistency: chunk set must cover [0, chunkCount), sizes must
 * add up, and the reassembled hash must equal the artifact sha256.
 */
export function verifyChunkSet(input: {
  sha256: string;
  sizeBytes: number;
  chunkCount: number;
  chunks: Array<{ index: number; sizeBytes: number; chunkCount: number }>;
  reassembledSha256?: string | null;
}): string | null {
  if (input.chunkCount <= 0) return "产物分片数无效";
  const byIndex = new Map<number, { sizeBytes: number; chunkCount: number }>();
  for (const c of input.chunks) {
    if (c.chunkCount !== input.chunkCount) return "产物分片元数据不一致（chunkCount）";
    if (c.index < 0 || c.index >= input.chunkCount) return "产物分片序号越界";
    byIndex.set(c.index, c);
  }
  if (byIndex.size !== input.chunkCount) {
    return `产物分片不完整（${byIndex.size}/${input.chunkCount}）`;
  }
  const total = [...byIndex.values()].reduce((s, c) => s + c.sizeBytes, 0);
  if (total !== input.sizeBytes) return "产物分片大小与元数据不一致";
  if (
    input.reassembledSha256 &&
    input.reassembledSha256.toLowerCase() !== input.sha256.toLowerCase()
  ) {
    return "产物重组后哈希校验失败";
  }
  return null;
}
