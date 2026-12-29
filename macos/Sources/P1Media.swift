import AppKit
import CryptoKit
import Foundation
import UniformTypeIdentifiers

// P1: video / large-file attachments and artifact return (Mac).
// Large attachments are copied under artifacts/attachments/ with size +
// sha256 recorded; the protocol sidecar streams them in fs/write chunks.
// Member-generated video/file artifacts are previewed on demand (data URL
// read from the verified local file) and saved via a save panel with a
// post-copy hash check. Failures are explicit, never silent drops.

let P1_ATTACH_INLINE_MAX_BYTES = 2 * 1024 * 1024
let P1_ATTACH_TOTAL_MAX_BYTES = 200 * 1024 * 1024
let P1_ATTACH_MAX_COUNT = 4
let P1_ARTIFACT_BODY_MAX_BYTES = 64 * 1024 * 1024

func p1MimeForFileName(_ name: String) -> String {
  let ext = (name as NSString).pathExtension.lowercased()
  switch ext {
  case "png": return "image/png"
  case "jpg", "jpeg": return "image/jpeg"
  case "webp": return "image/webp"
  case "gif": return "image/gif"
  case "mp4": return "video/mp4"
  case "mov": return "video/quicktime"
  case "webm": return "video/webm"
  case "mkv": return "video/x-matroska"
  case "m4v": return "video/x-m4v"
  case "mp3": return "audio/mpeg"
  case "wav": return "audio/wav"
  case "pdf": return "application/pdf"
  case "txt": return "text/plain"
  case "md": return "text/markdown"
  case "json": return "application/json"
  case "zip": return "application/zip"
  case "csv": return "text/csv"
  default: return "application/octet-stream"
  }
}

func p1ClassifyKind(mimeType: String, name: String) -> String {
  let mime = mimeType.lowercased()
  if mime.hasPrefix("image/") { return "image" }
  if mime.hasPrefix("video/") { return "video" }
  let ext = (name as NSString).pathExtension.lowercased()
  if ["mp4", "mov", "webm", "mkv", "m4v"].contains(ext) { return "video" }
  if ["png", "jpg", "jpeg", "webp", "gif"].contains(ext) { return "image" }
  return "file"
}

func p1Sha256Hex(_ data: Data) -> String {
  SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
}

func p1Sha256HexOfFile(_ url: URL) -> String? {
  guard let handle = try? FileHandle(forReadingFrom: url) else { return nil }
  defer { try? handle.close() }
  var hasher = SHA256()
  while true {
    let chunk = (try? handle.read(upToCount: 1024 * 1024)) ?? nil
    guard let chunk, !chunk.isEmpty else { break }
    hasher.update(data: chunk)
  }
  return hasher.finalize().map { String(format: "%02x", $0) }.joined()
}

/// Verify a saved artifact body; nil = ok, otherwise explicit error.
/// Mirror of src/shared/p1-media.ts verifyArtifactBody.
func p1VerifyArtifactBody(
  actualSize: Int, actualSha256: String,
  reportedSize: Int?, reportedSha256: String?
) -> String? {
  if actualSize <= 0 { return "产物文件为空，保存失败" }
  if actualSize > P1_ARTIFACT_BODY_MAX_BYTES { return "产物超过 64MB 上限，未保存" }
  if let reportedSize, reportedSize > 0, reportedSize != actualSize {
    return "产物大小校验失败（报告 \(reportedSize)B，实际 \(actualSize)B）"
  }
  if let reportedSha256, !actualSha256.isEmpty,
     reportedSha256.lowercased() != actualSha256.lowercased() {
    return "产物哈希校验失败，文件可能损坏"
  }
  return nil
}

@MainActor
private var p1ChunkUploads: [String: URL] = [:]

extension AppController {
  func p1AttachmentsDir() -> URL {
    let dir = userDataDir.appendingPathComponent("artifacts/attachments", isDirectory: true)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  /// Copy a user-picked file into artifacts/attachments/ (0600) and
  /// return the attachment record with verified size + sha256.
  func p1StoreAttachmentFile(source: URL, displayName: String) throws -> GroupChatAttachment {
    let attrs = try FileManager.default.attributesOfItem(atPath: source.path)
    let size = (attrs[.size] as? NSNumber)?.intValue ?? 0
    guard size > 0 else { throw AppError("附件文件为空：\(displayName)") }
    guard size <= P1_ATTACH_TOTAL_MAX_BYTES else {
      throw AppError("附件超过 200MB 上限：\(displayName)")
    }
    let safeName = String(displayName.prefix(120))
    let id = "att_\(UUID().uuidString.lowercased().prefix(12))"
    let ext = (safeName as NSString).pathExtension
    let dest = p1AttachmentsDir().appendingPathComponent(
      ext.isEmpty ? id : "\(id).\(ext)")
    try? FileManager.default.removeItem(at: dest)
    try FileManager.default.copyItem(at: source, to: dest)
    try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
    guard let sha = p1Sha256HexOfFile(dest) else {
      try? FileManager.default.removeItem(at: dest)
      throw AppError("附件哈希校验失败，未添加：\(displayName)")
    }
    let mime = p1MimeForFileName(safeName)
    return GroupChatAttachment(
      id: id, name: safeName, mimeType: mime, dataUrl: "", sizeBytes: size,
      kind: p1ClassifyKind(mimeType: mime, name: safeName),
      localPath: dest.path, sha256: sha)
  }

  /// Native open panel for video/file attachments (any type, multi).
  func p1PickAttachments() throws -> [String: Any] {
    let panel = NSOpenPanel()
    panel.allowsMultipleSelection = true
    panel.canChooseFiles = true
    panel.canChooseDirectories = false
    panel.message = "选择要发送给群成员的图片、视频或文件（单个总计不超过 200MB）"
    guard panel.runModal() == .OK else { return ["canceled": true, "attachments": [Any]()] }
    var out: [GroupChatAttachment] = []
    for url in panel.urls.prefix(P1_ATTACH_MAX_COUNT) {
      out.append(try p1StoreAttachmentFile(source: url, displayName: url.lastPathComponent))
    }
    let data = try JSONEncoder().encode(out)
    let obj = (try? JSONSerialization.jsonObject(with: data)) ?? []
    return ["canceled": false, "attachments": obj]
  }

  /// Chunked bridge upload for drag/drop files from the renderer:
  /// begin(name) -> chunk(base64)* -> finish. Each chunk is appended to
  /// a temp file; finish verifies size/sha and stores the attachment.
  func p1UploadAttachmentChunk(_ p: [String: Any]) throws -> [String: Any] {
    let phase = (p["phase"] as? String) ?? ""
    switch phase {
    case "begin":
      let name = String(((p["name"] as? String) ?? "file").prefix(120))
      let uploadId = "up_\(UUID().uuidString.lowercased().prefix(12))"
      let ext = (name as NSString).pathExtension
      let tmp = p1AttachmentsDir().appendingPathComponent(
        ext.isEmpty ? "\(uploadId).part" : "\(uploadId).\(ext).part")
      FileManager.default.createFile(atPath: tmp.path, contents: nil)
      try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: tmp.path)
      p1ChunkUploads[uploadId] = tmp
      return ["uploadId": uploadId]
    case "chunk":
      guard let uploadId = p["uploadId"] as? String,
            let tmp = p1ChunkUploads[uploadId],
            let b64 = p["dataBase64"] as? String,
            let data = Data(base64Encoded: b64) else {
        throw AppError("附件分片上传参数无效")
      }
      let attrs = try? FileManager.default.attributesOfItem(atPath: tmp.path)
      let current = (attrs?[.size] as? NSNumber)?.intValue ?? 0
      guard current + data.count <= P1_ATTACH_TOTAL_MAX_BYTES else {
        try? FileManager.default.removeItem(at: tmp)
        p1ChunkUploads.removeValue(forKey: uploadId)
        throw AppError("附件超过 200MB 上限，已取消上传")
      }
      let handle = try FileHandle(forWritingTo: tmp)
      defer { try? handle.close() }
      try handle.seekToEnd()
      try handle.write(contentsOf: data)
      return ["receivedBytes": current + data.count]
    case "finish":
      guard let uploadId = p["uploadId"] as? String,
            let tmp = p1ChunkUploads.removeValue(forKey: uploadId) else {
        throw AppError("附件上传会话不存在或已过期")
      }
      let name = String(((p["name"] as? String) ?? "file").prefix(120))
      let expectedSize = (p["sizeBytes"] as? NSNumber)?.intValue
      let attrs = try? FileManager.default.attributesOfItem(atPath: tmp.path)
      let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
      if let expectedSize, expectedSize != size {
        try? FileManager.default.removeItem(at: tmp)
        throw AppError("附件大小校验失败（期望 \(expectedSize)B，实际 \(size)B），未添加")
      }
      // Rename .part -> final name then reuse the store path checks.
      let ext = (name as NSString).pathExtension
      let staged = p1AttachmentsDir().appendingPathComponent(
        ext.isEmpty ? uploadId : "\(uploadId).\(ext)")
      try? FileManager.default.removeItem(at: staged)
      try FileManager.default.moveItem(at: tmp, to: staged)
      let att = try p1StoreAttachmentFile(source: staged, displayName: name)
      try? FileManager.default.removeItem(at: staged)
      let data = try JSONEncoder().encode(att)
      let obj = (try? JSONSerialization.jsonObject(with: data)) ?? [:]
      return ["attachment": obj]
    case "abort":
      if let uploadId = p["uploadId"] as? String,
         let tmp = p1ChunkUploads.removeValue(forKey: uploadId) {
        try? FileManager.default.removeItem(at: tmp)
      }
      return ["aborted": true]
    default:
      throw AppError("附件上传 phase 无效")
    }
  }

  /// Find an artifact in group or direct chats by message id + index.
  func p1FindArtifact(messageId: String, index: Int) -> GroupArtifact? {
    for g in store.groupChats {
      if let msg = g.messages.first(where: { $0.id == messageId }),
         let arts = msg.artifacts, index >= 0, index < arts.count {
        return arts[index]
      }
    }
    // P1 direct chats share artifact preview/save.
    for chat in store.directChats {
      if let msg = chat.messages.first(where: { $0.id == messageId }),
         let arts = msg.artifacts, index >= 0, index < arts.count {
        return arts[index]
      }
    }
    return nil
  }

  /// On-demand preview data URL from the verified local artifact file.
  func p1ArtifactPreview(messageId: String, index: Int) throws -> [String: Any] {
    guard let art = p1FindArtifact(messageId: messageId, index: index) else {
      throw AppError("未找到该产物")
    }
    if let err = art.saveError, !err.isEmpty { throw AppError(err) }
    if let dataUrl = art.dataUrl, !dataUrl.isEmpty {
      return ["dataUrl": dataUrl, "kind": art.kind, "mimeType": art.mimeType ?? "",
              "name": art.name ?? ""]
    }
    guard let localPath = art.localPath,
          FileManager.default.fileExists(atPath: localPath) else {
      throw AppError("产物文件不在本机（可能尚未同步本体），无法预览")
    }
    let data = try Data(contentsOf: URL(fileURLWithPath: localPath))
    guard data.count <= P1_ARTIFACT_BODY_MAX_BYTES else {
      throw AppError("产物超过 64MB，无法内嵌预览，请保存到本地查看")
    }
    if let sha = art.sha256, p1Sha256Hex(data).lowercased() != sha.lowercased() {
      throw AppError("产物哈希校验失败，文件可能损坏")
    }
    let mime = art.mimeType ?? p1MimeForFileName(art.name ?? localPath)
    return [
      "dataUrl": "data:\(mime);base64,\(data.base64EncodedString())",
      "kind": art.kind, "mimeType": mime, "name": art.name ?? "",
    ]
  }

  /// Save an artifact to a user-chosen location; verify hash after copy.
  func p1SaveArtifact(messageId: String, index: Int) throws -> [String: Any] {
    guard let art = p1FindArtifact(messageId: messageId, index: index) else {
      throw AppError("未找到该产物")
    }
    if let err = art.saveError, !err.isEmpty { throw AppError(err) }
    guard let localPath = art.localPath,
          FileManager.default.fileExists(atPath: localPath) else {
      throw AppError("产物文件不在本机（可能尚未同步本体），无法保存")
    }
    let panel = NSSavePanel()
    panel.canCreateDirectories = true
    let fallbackExt = (localPath as NSString).pathExtension
    panel.nameFieldStringValue = art.name
      ?? (fallbackExt.isEmpty ? "artifact" : "artifact.\(fallbackExt)")
    guard panel.runModal() == .OK, let dest = panel.url else {
      return ["canceled": true]
    }
    try? FileManager.default.removeItem(at: dest)
    try FileManager.default.copyItem(atPath: localPath, toPath: dest.path)
    if let sha = art.sha256,
       p1Sha256HexOfFile(dest)?.lowercased() != sha.lowercased() {
      throw AppError("保存后哈希校验失败，文件可能损坏：\(dest.lastPathComponent)")
    }
    notice = "产物已保存至 \(dest.lastPathComponent)"
    emitSnapshot()
    return ["savedPath": dest.path]
  }
}

// MARK: - P1 group export / archive prune

extension AppController {
  func p1ExportGroupChat(groupId: String, format: String) throws -> [String: Any] {
    guard let g = store.groupChats.first(where: { $0.id == groupId }) else {
      throw AppError("群聊不存在")
    }
    let isJson = format.lowercased() == "json"
    let content = isJson ? p1ExportGroupJson(g) : p1ExportGroupMarkdown(g)
    let panel = NSSavePanel()
    panel.canCreateDirectories = true
    panel.nameFieldStringValue = "\(g.name)-\(isJson ? "export.json" : "export.md")"
    guard panel.runModal() == .OK, let dest = panel.url else {
      return ["canceled": true]
    }
    try Data(content.utf8).write(to: dest, options: .atomic)
    notice = "群聊已导出至 \(dest.lastPathComponent)（\(g.messages.count) 条）"
    emitSnapshot()
    return ["savedPath": dest.path, "messageCount": g.messages.count]
  }

  func p1ExportGroupJson(_ g: GroupChatRecord) -> String {
    // Strip dataUrl/localPath: exports carry metadata only.
    var copy = g
    copy.messages = g.messages.map { m in
      var m = m
      m.attachments = m.attachments?.map { a in
        var a = a; a.dataUrl = ""; a.localPath = nil; return a
      }
      m.artifacts = m.artifacts?.map { a in
        var a = a; a.dataUrl = nil; a.localPath = nil; a.url = nil; return a
      }
      m.protocolApproval = nil
      return m
    }
    copy.contextDelivery = []
    copy.threadBindings = []
    copy.protocolSessions = []
    let enc = JSONEncoder()
    enc.outputFormatting = [.prettyPrinted, .sortedKeys]
    let obj: [String: Any] = [
      "format": "muse-switcher-group-export-v1",
      "exportedAtMs": nowMs(),
    ]
    guard let groupData = try? enc.encode(copy),
          let groupObj = try? JSONSerialization.jsonObject(with: groupData) else {
      return "{}"
    }
    var root = obj
    root["group"] = groupObj
    guard let data = try? JSONSerialization.data(
      withJSONObject: root, options: [.prettyPrinted, .sortedKeys]) else { return "{}" }
    return String(data: data, encoding: .utf8) ?? "{}"
  }

  func p1ExportGroupMarkdown(_ g: GroupChatRecord) -> String {
    var lines: [String] = ["# \(g.name)", ""]
    if let brief = g.brief, !brief.text.isEmpty {
      lines.append("> 团队共享简报 v\(brief.version)")
      lines.append(">")
      lines.append("> " + brief.text.replacingOccurrences(of: "\n", with: "\n> "))
      lines.append("")
    }
    let fmt = ISO8601DateFormatter()
    for m in g.messages {
      let time = fmt.string(from: Date(timeIntervalSince1970: Double(m.createdAtMs) / 1000))
      lines.append("## \(m.senderName) · \(time)\(m.model.map { " · \($0)" } ?? "")")
      lines.append("")
      if !m.content.isEmpty { lines.append(m.content); lines.append("") }
      for a in m.attachments ?? [] {
        lines.append("- 附件：\(a.name)（\(a.mimeType)，\(a.sizeBytes.map(String.init) ?? "?")B）")
      }
      for a in m.artifacts ?? [] {
        lines.append("- 产物：\(a.name ?? a.kind)（\(a.mimeType ?? a.kind)，\(a.sizeBytes.map(String.init) ?? "?")B\(a.saveError.map { "，失败：\($0)" } ?? "")）")
      }
      if let err = m.error, !err.isEmpty {
        lines.append("> 错误：\(err)")
        lines.append("")
      }
    }
    return lines.joined(separator: "\n")
  }

  /// Prune only messages both older than keepDays AND beyond newest
  /// keepCount. Caller must have confirmed a backup export first.
  func p1ArchiveGroupMessages(groupId: String, keepDays: Int, keepCount: Int) throws -> ManagerSnapshot {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else {
      throw AppError("群聊不存在")
    }
    let messages = store.groupChats[gIdx].messages
    let cutoff = keepDays > 0 ? nowMs() - Int64(keepDays) * 24 * 3600 * 1000 : Int64.min
    let keepFrom = keepCount > 0 ? max(0, messages.count - keepCount) : 0
    var kept: [GroupChatMessage] = []
    var pruned = 0
    for (i, m) in messages.enumerated() {
      let oldEnough = keepDays > 0 && m.createdAtMs < cutoff
      let beyondCount = keepCount > 0 && i < keepFrom
      let prune = (keepDays > 0 && keepCount > 0) ? (oldEnough && beyondCount)
        : keepDays > 0 ? oldEnough
        : keepCount > 0 ? beyondCount : false
      if prune { pruned += 1 } else { kept.append(m) }
    }
    store.groupChats[gIdx].messages = kept
    // Drop delivery cursors for pruned messages.
    let keptIds = Set(kept.map(\.id))
    for i in store.groupChats[gIdx].contextDelivery.indices {
      store.groupChats[gIdx].contextDelivery[i].deliveredMessageIds =
        store.groupChats[gIdx].contextDelivery[i].deliveredMessageIds.filter { keptIds.contains($0) }
    }
    notice = pruned > 0
      ? "已归档修剪 \(pruned) 条旧消息（保留 \(kept.count) 条；同步将以墓碑传播删除）"
      : "没有符合保留策略的旧消息，未修剪"
    return persistAndEmit()
  }
}

// MARK: - Remote (phone -> Mac) chunked attachment uploads (1.13.9+, channel-aware limits 1.13.10)
//
// Bound-device only (enforced by the RPC router): the phone uploads
// in 192KiB chunks over the E2E relay / LAN-E2E channel, the Mac
// reassembles into a 0600 temp file, verifies size + sha256 + magic
// bytes, then stores it under artifacts/attachments/ like a Mac-
// picked P1 attachment. Sessions are memory-only with a 30-minute
// TTL; temp files are removed on abort/expiry, and a finished but
// never-sent attachment file is removed when its session expires.
// Logs carry counts/kind/size only — never names or content.

struct RemoteUploadSession {
  var deviceId: String
  /// Channel the upload began on (frame source, Mac-decided).
  /// Chunks/finish arriving on a stricter channel are re-checked
  /// against that channel, so a LAN-started large file cannot be
  /// pushed through the relay by switching transport mid-upload.
  var channel: RemoteAttachmentCore.Channel = .relay
  var uploadId: String
  var name: String
  var mimeType: String
  var sizeBytes: Int
  var sha256: String
  var tempPath: String
  var receivedChunks: Set<Int> = []
  var chunkHashes: [Int: String] = [:]
  var readyAttachment: GroupChatAttachment? = nil
  var consumed = false
  var expiresAtMs: Int64

  var totalChunks: Int { RemoteAttachmentCore.chunkCount(sizeBytes: sizeBytes) }
  var receivedBytes: Int {
    receivedChunks.reduce(0) {
      $0 + (RemoteAttachmentCore.expectedChunkBytes(
        sizeBytes: sizeBytes, index: $1) ?? 0)
    }
  }
}

extension AppController {
  func remoteUploadsDir() -> URL {
    let dir = userDataDir.appendingPathComponent(
      "artifacts/remote-uploads", isDirectory: true)
    try? FileManager.default.createDirectory(
      at: dir, withIntermediateDirectories: true)
    try? FileManager.default.setAttributes(
      [.posixPermissions: 0o700], ofItemAtPath: dir.path)
    return dir
  }

  private func remoteUploadKey(deviceId: String, uploadId: String) -> String {
    "\(deviceId)|\(uploadId)"
  }

  private func validRemoteUploadId(_ raw: String) -> Bool {
    raw.count >= 8 && raw.count <= 64 && raw.allSatisfy {
      $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_"
    }
  }

  /// Drop expired sessions and their temp/orphan files. Called on
  /// every begin so no timer is needed.
  func pruneRemoteUploadSessions() {
    let now = nowMs()
    let expired = remoteUploadSessions.filter { $0.value.expiresAtMs <= now }
    guard !expired.isEmpty else { return }
    for (key, session) in expired {
      remoteUploadSessions.removeValue(forKey: key)
      try? FileManager.default.removeItem(atPath: session.tempPath)
      if let att = session.readyAttachment, !session.consumed,
         let path = att.localPath,
         !remoteUploadSessions.values.contains(where: {
           $0.readyAttachment?.localPath == path
         }) {
        try? FileManager.default.removeItem(atPath: path)
      }
    }
    phase2Log("remote-attachment prune expired=\(expired.count)")
  }

  private func remoteUploadStatusPayload(
    _ session: RemoteUploadSession, deduped: Bool = false
  ) -> [String: Any] {
    [
      "uploadId": session.uploadId,
      "state": session.readyAttachment != nil ? "ready" : "uploading",
      "receivedChunks": session.receivedChunks.sorted(),
      "totalChunks": session.totalChunks,
      "receivedBytes": session.receivedBytes,
      "sizeBytes": session.sizeBytes,
      "chunkBytes": RemoteAttachmentCore.chunkBytes,
      "deduped": deduped,
    ]
  }

  func remoteAttachmentBegin(
    deviceId: String, params: [String: Any],
    channel: RemoteAttachmentCore.Channel
  ) throws -> [String: Any] {
    pruneRemoteUploadSessions()
    let uploadId = ((params["uploadId"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    guard validRemoteUploadId(uploadId) else {
      throw AppError("invalid_params: uploadId 无效")
    }
    let name = String(((params["name"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines).prefix(120))
    let size = (params["sizeBytes"] as? NSNumber)?.intValue ?? 0
    let sha = ((params["sha256"] as? String) ?? "").lowercased()
    guard sha.count == 64, sha.allSatisfy({ $0.isHexDigit }) else {
      throw AppError("invalid_params: sha256 必填（64 位十六进制）")
    }
    if let err = RemoteAttachmentCore.validateDeclaration(
      name: name, sizeBytes: size, channel: channel) {
      throw AppError("invalid_params: \(err)")
    }
    guard let mime = RemoteAttachmentCore.canonicalMime(name: name) else {
      throw AppError("invalid_params: 不支持的附件类型")
    }
    let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
    if let existing = remoteUploadSessions[key] {
      guard existing.sha256 == sha, existing.sizeBytes == size,
            existing.name == name else {
        throw AppError("upload_id_conflict: uploadId 已用于不同文件，请换新 uploadId 重试")
      }
      var session = existing
      session.channel = channel
      session.expiresAtMs = nowMs() + RemoteAttachmentCore.sessionTtlMs
      remoteUploadSessions[key] = session
      return remoteUploadStatusPayload(session, deduped: true)
    }
    // Per-device concurrency cap: at most maxCount live uploads.
    let live = remoteUploadSessions.values.filter {
      $0.deviceId == deviceId && $0.readyAttachment == nil
    }.count
    guard live < RemoteAttachmentCore.maxCount else {
      throw AppError("too_many_uploads: 同时上传的附件过多，请等当前附件完成或取消后重试")
    }
    let tempName = p1Sha256Hex(Data(key.utf8)) + ".part"
    let temp = remoteUploadsDir().appendingPathComponent(tempName)
    try? FileManager.default.removeItem(at: temp)
    FileManager.default.createFile(atPath: temp.path, contents: nil)
    try? FileManager.default.setAttributes(
      [.posixPermissions: 0o600], ofItemAtPath: temp.path)
    let session = RemoteUploadSession(
      deviceId: deviceId, channel: channel, uploadId: uploadId,
      name: name, mimeType: mime,
      sizeBytes: size, sha256: sha, tempPath: temp.path,
      expiresAtMs: nowMs() + RemoteAttachmentCore.sessionTtlMs)
    remoteUploadSessions[key] = session
    phase2Log(
      "remote-attachment begin channel=\(channel.rawValue) kind=\(RemoteAttachmentCore.kind(mimeType: mime)) size=\(size) chunks=\(session.totalChunks)")
    return remoteUploadStatusPayload(session)
  }

  func remoteAttachmentChunk(
    deviceId: String, params: [String: Any],
    channel: RemoteAttachmentCore.Channel
  ) throws -> [String: Any] {
    let uploadId = ((params["uploadId"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
    guard var session = remoteUploadSessions[key] else {
      throw AppError("upload_not_found: 上传会话不存在或已过期，请重新开始上传")
    }
    if session.readyAttachment != nil {
      return remoteUploadStatusPayload(session, deduped: true)
    }
    // Frame-source channel governs: relay chunks of a file over the
    // relay single-file cap are refused even if it began on LAN.
    if let err = RemoteAttachmentCore.validateSet(
      sizes: [session.sizeBytes], channel: channel) {
      throw AppError("invalid_params: \(err)")
    }
    let index = (params["index"] as? NSNumber)?.intValue ?? -1
    guard let expected = RemoteAttachmentCore.expectedChunkBytes(
      sizeBytes: session.sizeBytes, index: index) else {
      throw AppError("invalid_params: 分片序号超出范围")
    }
    guard let b64 = params["dataBase64"] as? String,
          let data = Data(base64Encoded: b64) else {
      throw AppError("invalid_params: 分片数据无效")
    }
    guard data.count == expected else {
      throw AppError(
        "invalid_params: 分片大小不符（期望 \(expected)B，实际 \(data.count)B）")
    }
    let chunkSha = p1Sha256Hex(data)
    if let declared = (params["chunkSha256"] as? String)?.lowercased(),
       !declared.isEmpty, declared != chunkSha {
      throw AppError("chunk_checksum: 分片校验失败，请重传该分片")
    }
    if let prior = session.chunkHashes[index] {
      guard prior == chunkSha else {
        throw AppError("chunk_conflict: 该分片已收到不同内容，请取消后重新上传")
      }
      return remoteUploadStatusPayload(session, deduped: true)
    }
    let handle = try FileHandle(forWritingTo: URL(fileURLWithPath: session.tempPath))
    defer { try? handle.close() }
    try handle.seek(toOffset: UInt64(index * RemoteAttachmentCore.chunkBytes))
    try handle.write(contentsOf: data)
    session.receivedChunks.insert(index)
    session.chunkHashes[index] = chunkSha
    session.expiresAtMs = nowMs() + RemoteAttachmentCore.sessionTtlMs
    remoteUploadSessions[key] = session
    return remoteUploadStatusPayload(session)
  }

  func remoteAttachmentStatus(
    deviceId: String, params: [String: Any]
  ) throws -> [String: Any] {
    let uploadId = ((params["uploadId"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
    guard let session = remoteUploadSessions[key] else {
      throw AppError("upload_not_found: 上传会话不存在或已过期，请重新开始上传")
    }
    return remoteUploadStatusPayload(session)
  }

  func remoteAttachmentFinish(
    deviceId: String, params: [String: Any],
    channel: RemoteAttachmentCore.Channel
  ) throws -> [String: Any] {
    let uploadId = ((params["uploadId"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
    guard var session = remoteUploadSessions[key] else {
      throw AppError("upload_not_found: 上传会话不存在或已过期，请重新开始上传")
    }
    if session.readyAttachment != nil {
      var payload = remoteUploadStatusPayload(session, deduped: true)
      payload["attachmentId"] = session.readyAttachment?.id ?? ""
      return payload
    }
    if let err = RemoteAttachmentCore.validateSet(
      sizes: [session.sizeBytes], channel: channel) {
      throw AppError("invalid_params: \(err)")
    }
    guard session.receivedChunks.count == session.totalChunks else {
      throw AppError(
        "upload_incomplete: 分片未收齐（\(session.receivedChunks.count)/\(session.totalChunks)），请续传缺失分片")
    }
    let tempUrl = URL(fileURLWithPath: session.tempPath)
    let attrs = try? FileManager.default.attributesOfItem(atPath: session.tempPath)
    let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
    guard size == session.sizeBytes else {
      throw AppError("upload_size_mismatch: 附件大小校验失败，未保存")
    }
    guard let sha = p1Sha256HexOfFile(tempUrl), sha == session.sha256 else {
      throw AppError("upload_checksum: 附件哈希校验失败，未保存，请重新上传")
    }
    let head = (try? FileHandle(forReadingFrom: tempUrl)).flatMap { handle -> Data? in
      defer { try? handle.close() }
      return try? handle.read(upToCount: 8192)
    } ?? Data()
    guard RemoteAttachmentCore.sniffMatches(name: session.name, head: head) else {
      try? FileManager.default.removeItem(at: tempUrl)
      remoteUploadSessions.removeValue(forKey: key)
      throw AppError("upload_type_mismatch: 文件内容与扩展名不符，已拒绝")
    }
    let ext = RemoteAttachmentCore.fileExtension(session.name)
    let dest = p1AttachmentsDir().appendingPathComponent(
      "remote-\(String(sha.prefix(16))).\(ext)")
    if !FileManager.default.fileExists(atPath: dest.path) {
      try FileManager.default.copyItem(at: tempUrl, to: dest)
    }
    try? FileManager.default.setAttributes(
      [.posixPermissions: 0o600], ofItemAtPath: dest.path)
    try? FileManager.default.removeItem(at: tempUrl)
    let att = GroupChatAttachment(
      id: "ratt-\(String(sha.prefix(16)))", name: session.name,
      mimeType: session.mimeType, dataUrl: "", sizeBytes: size,
      kind: RemoteAttachmentCore.kind(mimeType: session.mimeType),
      localPath: dest.path, sha256: sha)
    session.readyAttachment = att
    session.expiresAtMs = nowMs() + RemoteAttachmentCore.sessionTtlMs
    remoteUploadSessions[key] = session
    phase2Log(
      "remote-attachment finish kind=\(att.effectiveKind) size=\(size)")
    var payload = remoteUploadStatusPayload(session)
    payload["attachmentId"] = att.id
    return payload
  }

  func remoteAttachmentAbort(
    deviceId: String, params: [String: Any]
  ) -> [String: Any] {
    let uploadId = ((params["uploadId"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
    if let session = remoteUploadSessions.removeValue(forKey: key) {
      try? FileManager.default.removeItem(atPath: session.tempPath)
      if let att = session.readyAttachment, !session.consumed,
         let path = att.localPath,
         !remoteUploadSessions.values.contains(where: {
           $0.readyAttachment?.localPath == path
         }) {
        try? FileManager.default.removeItem(atPath: path)
      }
    }
    return ["aborted": true, "uploadId": uploadId]
  }

  /// Resolve finished uploads for a send. Small images become inline
  /// dataUrl attachments (DOM-capable, matching Mac-picked images);
  /// everything else stays a localPath P1 attachment (protocol
  /// channel). Throws with an explicit reason — never silently drops.
  func resolveRemoteAttachments(
    deviceId: String, uploadIds: [String],
    channel: RemoteAttachmentCore.Channel
  ) throws -> [GroupChatAttachment] {
    guard Set(uploadIds).count == uploadIds.count else {
      throw AppError("invalid_params: 附件重复")
    }
    var resolved: [GroupChatAttachment] = []
    for uploadId in uploadIds {
      let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
      guard let session = remoteUploadSessions[key],
            let att = session.readyAttachment else {
        throw AppError("attachment_not_ready: 附件尚未上传完成或已过期，请重新上传")
      }
      resolved.append(att)
    }
    // Whole-set check against the send frame's channel: LAN count
    // only; relay count + 50MB each + 100MB total. This also stops
    // LAN-uploaded large files being sent after switching to relay.
    if let err = RemoteAttachmentCore.validateSet(
      sizes: resolved.map { $0.sizeBytes ?? 0 }, channel: channel) {
      throw AppError("invalid_params: \(err)")
    }
    var out: [GroupChatAttachment] = []
    for att in resolved {
      if att.effectiveKind == "image",
         (att.sizeBytes ?? 0) <= P1_ATTACH_INLINE_MAX_BYTES,
         let path = att.localPath,
         let data = try? Data(contentsOf: URL(fileURLWithPath: path)) {
        var inline = att
        inline.dataUrl = "data:\(att.mimeType);base64,\(data.base64EncodedString())"
        inline.localPath = nil
        out.append(inline)
      } else {
        out.append(att)
      }
    }
    return out
  }

  /// DOM copy of a resolved attachment (account-page sendChat): bytes
  /// inline as dataUrl, Mac-local path stripped so it never reaches
  /// the web page.
  func remoteAttachmentDomCopy(
    _ att: GroupChatAttachment
  ) throws -> GroupChatAttachment {
    if !att.dataUrl.isEmpty {
      var copy = att
      copy.localPath = nil
      copy.sha256 = nil
      return copy
    }
    guard let path = att.localPath,
          let data = try? Data(contentsOf: URL(fileURLWithPath: path)) else {
      throw AppError("attachment_not_ready: 附件文件已失效，请重新上传")
    }
    var copy = att
    copy.dataUrl = "data:\(att.mimeType);base64,\(data.base64EncodedString())"
    copy.localPath = nil
    copy.sha256 = nil
    return copy
  }

  func markRemoteAttachmentsConsumed(deviceId: String, uploadIds: [String]) {
    for uploadId in uploadIds {
      let key = remoteUploadKey(deviceId: deviceId, uploadId: uploadId)
      remoteUploadSessions[key]?.consumed = true
    }
  }
}

// MARK: - Remote media download (1.13.11, Mac -> bound phone)
//
// Group/direct messages carry artifacts (member-generated) and
// attachments (user-sent). Until 1.13.10 the phone only received
// metadata plus a small inline image (<=180k chars): videos and
// files live under artifacts/ on the Mac with no URL, so the phone
// showed "仅在 Mac 上" and could neither preview nor download them.
// 1.13.11 adds bound-device-only mediaInfo/mediaChunk RPCs: the
// phone references a file by (containerKind, containerId,
// messageId, source, fileId) — never a Mac path — and pulls it in
// 192KiB chunks over the E2E channel (relay or LAN-bound), with
// per-chunk + whole-file sha256 so it can resume after a drop.
// Local paths are canonicalised and must stay under artifacts/;
// logs carry kind/size only, never names or content.

/// Whole-file sha cache keyed by path+size+mtime: mediaChunk
/// resolves per chunk and must not re-hash a 40MB video 200+ times.
@MainActor
private var remoteMediaShaCache: [String: String] = [:]

struct RemoteMediaResolved {
  var kind: String
  var name: String
  var mimeType: String
  var sizeBytes: Int
  var sha256: String
  /// Verified local file under artifacts/ (nil for inline bodies).
  var fileUrl: URL?
  /// Decoded inline body (small images stored as dataUrl).
  var inlineData: Data?
}

extension AppController {
  /// Phone-facing file list for one message: metadata + download
  /// reference for every artifact/attachment. Never localPath.
  func remoteMediaFilesPayload(
    containerKind: String, containerId: String, message m: GroupChatMessage
  ) -> [[String: Any]] {
    var files: [[String: Any]] = []
    for a in m.artifacts ?? [] {
      var f: [String: Any] = [
        "kind": a.kind, "source": "artifact", "fileId": a.id,
        "containerKind": containerKind, "containerId": containerId,
        "messageId": m.id,
      ]
      if let n = a.name { f["name"] = n }
      if let u = a.url { f["url"] = u }
      if let sz = a.sizeBytes { f["sizeBytes"] = sz }
      if let mime = a.mimeType { f["mimeType"] = mime }
      if let sha = a.sha256 { f["sha256"] = sha }
      if let e = a.saveError, !e.isEmpty { f["saveError"] = e }
      if a.kind == "image", let d = a.dataUrl,
         d.hasPrefix("data:image/"), d.count <= 180_000 {
        f["imageDataUrl"] = d
      }
      f["downloadable"] = (a.saveError ?? "").isEmpty
        && (a.localPath != nil || !(a.dataUrl ?? "").isEmpty)
      files.append(f)
    }
    for att in m.attachments ?? [] {
      var f: [String: Any] = [
        "kind": att.effectiveKind, "source": "attachment",
        "fileId": att.id, "name": att.name,
        "containerKind": containerKind, "containerId": containerId,
        "messageId": m.id, "mimeType": att.mimeType,
      ]
      if let sz = att.sizeBytes { f["sizeBytes"] = sz }
      if let sha = att.sha256 { f["sha256"] = sha }
      if att.effectiveKind == "image",
         att.dataUrl.hasPrefix("data:image/"),
         att.dataUrl.count <= 180_000 {
        f["imageDataUrl"] = att.dataUrl
      }
      f["downloadable"] = att.localPath != nil || !att.dataUrl.isEmpty
      files.append(f)
    }
    return Array(files.prefix(12))
  }

  private func remoteMediaMessage(
    containerKind: String, containerId: String, messageId: String
  ) throws -> GroupChatMessage {
    guard ["group", "direct"].contains(containerKind),
          !containerId.isEmpty, containerId.count <= 128,
          !messageId.isEmpty, messageId.count <= 128 else {
      throw AppError("invalid_params: 媒体引用无效")
    }
    // Local-only containers stay invisible to other devices (1.13.8).
    if containerKind == "group" {
      guard let g = store.groupChats.first(
        where: { $0.id == containerId && $0.syncToOtherDevices }),
        let m = g.messages.first(where: { $0.id == messageId }) else {
        throw AppError("not_found: 群聊或消息不存在（可能已关闭同步）")
      }
      return m
    }
    guard let c = store.directChats.first(
      where: { $0.id == containerId && $0.syncToOtherDevices }),
      let m = c.messages.first(where: { $0.id == messageId }) else {
      throw AppError("not_found: 单聊或消息不存在（可能已关闭同步）")
    }
    return m
  }

  /// Canonical path check: the stored localPath must resolve inside
  /// userDataDir/artifacts (symlinks resolved on both sides), so a
  /// tampered store record can never turn media download into an
  /// arbitrary-file read.
  private func remoteMediaSafeFileUrl(_ localPath: String) -> URL? {
    let root = userDataDir.appendingPathComponent("artifacts", isDirectory: true)
      .resolvingSymlinksInPath().standardizedFileURL
    let url = URL(fileURLWithPath: localPath)
      .resolvingSymlinksInPath().standardizedFileURL
    guard url.path.hasPrefix(root.path + "/") else { return nil }
    var isDir: ObjCBool = false
    guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir),
          !isDir.boolValue else { return nil }
    return url
  }

  private func remoteMediaResolve(
    params: [String: Any]
  ) throws -> RemoteMediaResolved {
    let containerKind = (params["containerKind"] as? String) ?? ""
    let containerId = (params["containerId"] as? String) ?? ""
    let messageId = (params["messageId"] as? String) ?? ""
    let source = (params["source"] as? String) ?? ""
    let fileId = (params["fileId"] as? String) ?? ""
    guard ["artifact", "attachment"].contains(source),
          !fileId.isEmpty, fileId.count <= 128 else {
      throw AppError("invalid_params: 媒体引用无效")
    }
    let m = try remoteMediaMessage(
      containerKind: containerKind, containerId: containerId,
      messageId: messageId)
    var kind = "file"
    var name = ""
    var mime = ""
    var localPath: String?
    var dataUrl: String?
    var declaredSha: String?
    if source == "artifact" {
      guard let a = (m.artifacts ?? []).first(where: { $0.id == fileId }) else {
        throw AppError("not_found: 该产物不存在")
      }
      if let e = a.saveError, !e.isEmpty {
        throw AppError("media_unavailable: 产物本体取回失败：\(e)")
      }
      kind = a.kind
      name = a.name ?? ""
      mime = a.mimeType ?? ""
      localPath = a.localPath
      dataUrl = a.dataUrl
      declaredSha = a.sha256
      if localPath == nil, (dataUrl ?? "").isEmpty, a.url != nil {
        throw AppError("media_remote_only: 该文件只有远程链接，Mac 上没有本体，请用链接下载")
      }
    } else {
      guard let att = (m.attachments ?? []).first(where: { $0.id == fileId }) else {
        throw AppError("not_found: 该附件不存在")
      }
      kind = att.effectiveKind
      name = att.name
      mime = att.mimeType
      localPath = att.localPath
      dataUrl = att.dataUrl.isEmpty ? nil : att.dataUrl
      declaredSha = att.sha256
    }
    if name.isEmpty {
      let ext = mime.split(separator: "/").last.map(String.init) ?? "bin"
      name = "musemux-\(kind).\(ext)"
    }
    name = String(name.prefix(120))
    if mime.isEmpty { mime = p1MimeForFileName(name) }
    if let localPath {
      guard let url = remoteMediaSafeFileUrl(localPath) else {
        throw AppError("media_unavailable: 文件本体不在 Mac 上（可能已清理或尚未同步），无法下载")
      }
      let attrs = try? FileManager.default.attributesOfItem(atPath: url.path)
      let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
      guard size > 0 else {
        throw AppError("media_unavailable: 文件本体为空，无法下载")
      }
      guard size <= P1_ATTACH_TOTAL_MAX_BYTES else {
        throw AppError("media_too_large: 文件超过 200MB，无法经手机通道下载，请回 Mac 保存")
      }
      let mtime = (attrs?[.modificationDate] as? Date)?
        .timeIntervalSince1970 ?? 0
      let cacheKey = "\(url.path)|\(size)|\(mtime)"
      let sha: String
      if let cached = remoteMediaShaCache[cacheKey] {
        sha = cached
      } else if let computed = p1Sha256HexOfFile(url) {
        if remoteMediaShaCache.count > 64 {
          remoteMediaShaCache.removeAll()
        }
        remoteMediaShaCache[cacheKey] = computed
        sha = computed
      } else {
        throw AppError("media_unavailable: 文件读取失败，无法下载")
      }
      if let declaredSha, !declaredSha.isEmpty,
         declaredSha.lowercased() != sha {
        throw AppError("media_checksum: Mac 上文件哈希与记录不一致，文件可能损坏，已拒绝下载")
      }
      return RemoteMediaResolved(
        kind: kind, name: name, mimeType: mime, sizeBytes: size,
        sha256: sha, fileUrl: url, inlineData: nil)
    }
    if let dataUrl, let comma = dataUrl.firstIndex(of: ",") {
      let b64 = String(dataUrl[dataUrl.index(after: comma)...])
      guard b64.count <= 90_000_000,
            let data = Data(base64Encoded: b64), !data.isEmpty else {
        throw AppError("media_unavailable: 内嵌文件数据损坏，无法下载")
      }
      let sha = p1Sha256Hex(data)
      if let declaredSha, !declaredSha.isEmpty,
         declaredSha.lowercased() != sha {
        throw AppError("media_checksum: 文件哈希与记录不一致，已拒绝下载")
      }
      return RemoteMediaResolved(
        kind: kind, name: name, mimeType: mime, sizeBytes: data.count,
        sha256: sha, fileUrl: nil, inlineData: data)
    }
    throw AppError("media_unavailable: 文件本体不在 Mac 上，无法下载")
  }

  func remoteMediaInfo(params: [String: Any]) throws -> [String: Any] {
    let r = try remoteMediaResolve(params: params)
    return [
      "kind": r.kind, "name": r.name, "mimeType": r.mimeType,
      "sizeBytes": r.sizeBytes, "sha256": r.sha256,
      "chunkBytes": RemoteAttachmentCore.chunkBytes,
      "totalChunks": RemoteAttachmentCore.chunkCount(sizeBytes: r.sizeBytes),
    ]
  }

  func remoteMediaChunk(params: [String: Any]) throws -> [String: Any] {
    let r = try remoteMediaResolve(params: params)
    let index = (params["index"] as? NSNumber)?.intValue ?? -1
    guard let expected = RemoteAttachmentCore.expectedChunkBytes(
      sizeBytes: r.sizeBytes, index: index) else {
      throw AppError("invalid_params: 分片序号超出范围")
    }
    let offset = index * RemoteAttachmentCore.chunkBytes
    let data: Data
    if let url = r.fileUrl {
      let handle = try FileHandle(forReadingFrom: url)
      defer { try? handle.close() }
      try handle.seek(toOffset: UInt64(offset))
      guard let chunk = try handle.read(upToCount: expected),
            chunk.count == expected else {
        throw AppError("media_unavailable: 文件读取中断，请重试（已下载分片可续传）")
      }
      data = chunk
    } else if let inline = r.inlineData {
      data = inline.subdata(in: offset..<(offset + expected))
    } else {
      throw AppError("media_unavailable: 文件本体不在 Mac 上，无法下载")
    }
    return [
      "index": index,
      "dataBase64": data.base64EncodedString(),
      "chunkSha256": p1Sha256Hex(data),
      "sizeBytes": r.sizeBytes,
      "sha256": r.sha256,
      "totalChunks": RemoteAttachmentCore.chunkCount(sizeBytes: r.sizeBytes),
    ]
  }
}
