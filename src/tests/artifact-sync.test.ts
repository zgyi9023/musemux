import { test } from "node:test";
import assert from "node:assert/strict";
import {
  artifactChunkRecordId,
  parseArtifactChunkRecordId,
  planArtifactChunks,
  selectArtifactBodies,
  verifyChunkSet,
} from "../shared/artifact-sync";

test("chunk plan splits at 512KB", () => {
  assert.equal(planArtifactChunks("aa", 1).chunkCount, 1);
  assert.equal(planArtifactChunks("aa", 512 * 1024).chunkCount, 1);
  assert.equal(planArtifactChunks("aa", 512 * 1024 + 1).chunkCount, 2);
  assert.equal(artifactChunkRecordId("aa", 3), "artifactChunk:aa:3");
  assert.deepEqual(parseArtifactChunkRecordId("artifactChunk:aa:3"), { sha256: "aa", index: 3 });
  assert.equal(parseArtifactChunkRecordId("artifact:aa"), null);
});

test("body selection dedupes by hash and enforces caps", () => {
  const { selected, skipped } = selectArtifactBodies(
    [
      { sha256: "a", sizeBytes: 10 },
      { sha256: "a", sizeBytes: 10 },
      { sha256: "b", sizeBytes: 100 },
      { sha256: "c", sizeBytes: 10 },
    ],
    50,
    15
  );
  assert.deepEqual(selected.map((s) => s.sha256), ["a"]);
  assert.deepEqual(skipped.map((s) => s.reason), ["over-file-cap", "over-total-cap"]);
});

test("chunk set verification", () => {
  const ok = verifyChunkSet({
    sha256: "aa", sizeBytes: 10, chunkCount: 2,
    chunks: [
      { index: 0, sizeBytes: 6, chunkCount: 2 },
      { index: 1, sizeBytes: 4, chunkCount: 2 },
    ],
    reassembledSha256: "AA",
  });
  assert.equal(ok, null);
  assert.match(verifyChunkSet({
    sha256: "aa", sizeBytes: 10, chunkCount: 2,
    chunks: [{ index: 0, sizeBytes: 6, chunkCount: 2 }],
  }) || "", /不完整/);
  assert.match(verifyChunkSet({
    sha256: "aa", sizeBytes: 10, chunkCount: 1,
    chunks: [{ index: 0, sizeBytes: 9, chunkCount: 1 }],
  }) || "", /不一致/);
  assert.match(verifyChunkSet({
    sha256: "aa", sizeBytes: 10, chunkCount: 1,
    chunks: [{ index: 0, sizeBytes: 10, chunkCount: 1 }],
    reassembledSha256: "bb",
  }) || "", /哈希校验失败/);
});
