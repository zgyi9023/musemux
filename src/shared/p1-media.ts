/**
 * P1 video / large-file helpers (pure logic, mirrored in Swift/Rust).
 * Attachments above the inline threshold travel as local files and are
 * uploaded by the protocol sidecar in fs/write chunks; member-generated
 * video/file artifacts are saved locally with size+sha256 verification.
 */

export const ATTACH_INLINE_MAX_BYTES = 2 * 1024 * 1024;
export const ATTACH_TOTAL_MAX_BYTES = 200 * 1024 * 1024;
export const ATTACH_MAX_COUNT = 4;
export const ARTIFACT_BODY_MAX_BYTES = 64 * 1024 * 1024;

export type AttachmentKind = "image" | "video" | "file";

export function classifyAttachmentKind(mimeType: string, name?: string | null): AttachmentKind {
  const mime = (mimeType || "").toLowerCase();
  if (mime.startsWith("image/")) return "image";
  if (mime.startsWith("video/")) return "video";
  const ext = (name || "").toLowerCase().split(".").pop() || "";
  if (["mp4", "mov", "webm", "mkv", "m4v"].includes(ext)) return "video";
  if (["png", "jpg", "jpeg", "webp", "gif"].includes(ext)) return "image";
  return "file";
}

export function mimeForFileName(name: string): string {
  const ext = (name || "").toLowerCase().split(".").pop() || "";
  const map: Record<string, string> = {
    png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", webp: "image/webp",
    gif: "image/gif", mp4: "video/mp4", mov: "video/quicktime", webm: "video/webm",
    mkv: "video/x-matroska", m4v: "video/x-m4v", mp3: "audio/mpeg", wav: "audio/wav",
    pdf: "application/pdf", txt: "text/plain", md: "text/markdown",
    json: "application/json", zip: "application/zip", csv: "text/csv",
  };
  return map[ext] || "application/octet-stream";
}

/** True when the attachment cannot go through the DOM channel. */
export function attachmentNeedsProtocol(att: {
  kind?: string;
  sizeBytes?: number | null;
  localPath?: string | null;
  dataUrl?: string;
}): boolean {
  if (att.localPath) return true;
  if ((att.kind || "image") !== "image") return true;
  if (typeof att.sizeBytes === "number" && att.sizeBytes > ATTACH_INLINE_MAX_BYTES) return true;
  return !(att.dataUrl || "").startsWith("data:image/");
}

export function validateAttachmentSet(
  atts: Array<{ sizeBytes?: number | null }>
): string | null {
  if (atts.length > ATTACH_MAX_COUNT) return `单条消息最多附带 ${ATTACH_MAX_COUNT} 个附件`;
  const total = atts.reduce((s, a) => s + (a.sizeBytes || 0), 0);
  if (total > ATTACH_TOTAL_MAX_BYTES) return "附件总大小超过 200MB 上限";
  return null;
}

/**
 * Verify a saved artifact body against sidecar-reported metadata.
 * Returns an explicit error string, or null when size+hash match
 * (absent reported values are not treated as failures).
 */
export function verifyArtifactBody(input: {
  actualSize: number;
  actualSha256: string;
  reportedSize?: number | null;
  reportedSha256?: string | null;
}): string | null {
  if (input.actualSize <= 0) return "产物文件为空，保存失败";
  if (input.actualSize > ARTIFACT_BODY_MAX_BYTES) return "产物超过 64MB 上限，未保存";
  if (
    typeof input.reportedSize === "number" &&
    input.reportedSize > 0 &&
    input.reportedSize !== input.actualSize
  ) {
    return `产物大小校验失败（报告 ${input.reportedSize}B，实际 ${input.actualSize}B）`;
  }
  if (
    input.reportedSha256 &&
    input.actualSha256 &&
    input.reportedSha256.toLowerCase() !== input.actualSha256.toLowerCase()
  ) {
    return "产物哈希校验失败，文件可能损坏";
  }
  return null;
}

export function artifactKindLabel(kind: string): string {
  return kind === "video" ? "视频" : kind === "image" ? "图片" : "文件";
}
