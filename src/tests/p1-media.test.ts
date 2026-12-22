import { test } from "node:test";
import assert from "node:assert/strict";
import {
  attachmentNeedsProtocol,
  classifyAttachmentKind,
  mimeForFileName,
  validateAttachmentSet,
  verifyArtifactBody,
} from "../shared/p1-media";

test("classify attachment kind by mime then extension", () => {
  assert.equal(classifyAttachmentKind("video/mp4", "a.bin"), "video");
  assert.equal(classifyAttachmentKind("application/octet-stream", "clip.MOV"), "video");
  assert.equal(classifyAttachmentKind("image/png"), "image");
  assert.equal(classifyAttachmentKind("application/pdf", "x.pdf"), "file");
  assert.equal(mimeForFileName("a.webm"), "video/webm");
  assert.equal(mimeForFileName("a.unknownext"), "application/octet-stream");
});

test("large/non-image attachments need protocol channel", () => {
  assert.equal(attachmentNeedsProtocol({ kind: "image", sizeBytes: 100, dataUrl: "data:image/png;base64,AA" }), false);
  assert.equal(attachmentNeedsProtocol({ kind: "image", sizeBytes: 3 * 1024 * 1024, dataUrl: "data:image/png;base64,AA" }), true);
  assert.equal(attachmentNeedsProtocol({ kind: "video", sizeBytes: 10, dataUrl: "" }), true);
  assert.equal(attachmentNeedsProtocol({ kind: "file", localPath: "/tmp/x", dataUrl: "" }), true);
});

test("attachment set caps", () => {
  assert.equal(validateAttachmentSet([{ sizeBytes: 1 }]), null);
  assert.match(validateAttachmentSet(Array(5).fill({ sizeBytes: 1 })) || "", /最多/);
  assert.match(validateAttachmentSet([{ sizeBytes: 201 * 1024 * 1024 }]) || "", /200MB/);
});

test("artifact body verification is explicit on mismatch", () => {
  assert.equal(verifyArtifactBody({ actualSize: 10, actualSha256: "ab", reportedSize: 10, reportedSha256: "AB" }), null);
  assert.match(verifyArtifactBody({ actualSize: 9, actualSha256: "ab", reportedSize: 10 }) || "", /大小校验失败/);
  assert.match(verifyArtifactBody({ actualSize: 10, actualSha256: "ab", reportedSha256: "cd" }) || "", /哈希校验失败/);
  assert.match(verifyArtifactBody({ actualSize: 0, actualSha256: "" }) || "", /为空/);
});
