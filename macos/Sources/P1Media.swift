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
