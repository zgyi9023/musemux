import CryptoKit
import Foundation

// Phase-5: protocol channel for group dispatch (sidecar + DOM fallback).
//
// Group turns for Muse members prefer the bundled protocol sidecar
// (protocol-sidecar/, extracted from ldjx7/multi-agent-account-manager,
// Apache-2.0; see NOTICE). Cookies are read in-app from the account's
// WKWebsiteDataStore and piped to the sidecar over stdin only — never
// argv/env/disk/log. The prompt also travels over stdin (JSON envelope).
//
// Fallback policy mirrors src/shared/protocol-channel.ts (unit-tested):
// - needs_auth: surface login-expired, no DOM fallback, no member swap.
// - needs_approval: persist the whole approval object, suspend the turn,
//   never auto-approve; the user's decision must come from its options.
// - pre-submit failure (last checkpoint != submitted): retry once, then
//   fall back to the DOM channel.
// - submitted-unconfirmed (last checkpoint submitted=true): NEVER resend
//   via DOM; reconcile through history-check by node_id instead.
// - per-account circuit breaker: consecutive pre-submit failures open the
//   circuit for 10 minutes, during which turns go straight to DOM.

struct SidecarCheckpointEvent {
  var submitted: Bool
  var nodeId: String?
  var sessionId: String?
}

struct SidecarResult {
  var kind: String // ok | needs_approval | needs_auth | fallback | spawn_error
  var json: [String: Any]
  var checkpoints: [SidecarCheckpointEvent]
  var exitCode: Int32
  var cancelled: Bool

  var submittedUnconfirmed: Bool {
    checkpoints.last?.submitted == true
  }
  var lastNodeId: String? {
    checkpoints.last(where: { $0.submitted })?.nodeId
  }
  var lastSessionId: String? {
    checkpoints.last(where: { $0.submitted })?.sessionId
  }
}

enum ProtocolTurnResult {
  case reply(String)
  case handled(failKind: String?)
  /// Pre-submit failure; reason carries the sidecar/platform error
  /// so a platform-side size rejection is reported as-is instead of
  /// a generic failure when DOM cannot take the attachments.
  case fallbackDom(reason: String?)
}

let PROTOCOL_CIRCUIT_THRESHOLD = 3
let PROTOCOL_CIRCUIT_OPEN_MS: Int64 = 600_000
let PROTOCOL_ATTACH_INLINE_MAX_BYTES = 2 * 1024 * 1024

extension AppController {
  // MARK: - Sidecar process

  func protocolSidecarURL() -> URL? {
    if let override = ProcessInfo.processInfo.environment["MUSE_SWITCHER_SIDECAR_PATH"],
       !override.isEmpty {
      return URL(fileURLWithPath: override)
    }
    guard let exe = Bundle.main.executableURL else { return nil }
    return exe.deletingLastPathComponent().appendingPathComponent("switcher-protocol-sidecar")
  }

  /// Run the sidecar once. Cookies + prompt go over stdin as a JSON
  /// envelope; argv carries only ids/titles/paths. stderr carries
  /// CHECKPOINT / PROGRESS markers (progress is base64 partial reply
  /// text, consumed in-memory only, never logged or persisted raw).
  func runSidecar(
    args: [String],
    cookies: [CookieSpec],
    prompt: String? = nil,
    marker: String? = nil,
    timeoutSeconds: Double = 600,
    onCheckpoint: ((SidecarCheckpointEvent) -> Void)? = nil,
    onProgress: ((String) -> Void)? = nil
  ) async -> SidecarResult {
    guard let url = protocolSidecarURL(),
          FileManager.default.isExecutableFile(atPath: url.path) else {
      return SidecarResult(kind: "spawn_error", json: ["error": "协议 sidecar 不可用"], checkpoints: [], exitCode: -1, cancelled: false)
    }
    let proc = Process()
    proc.executableURL = url
    proc.arguments = args
    let stdinPipe = Pipe()
    let stdoutPipe = Pipe()
    let stderrPipe = Pipe()
    proc.standardInput = stdinPipe
    proc.standardOutput = stdoutPipe
    proc.standardError = stderrPipe

    let cookieObjs: [[String: Any]] = cookies.map {
      ["name": $0.name, "value": $0.value, "domain": $0.domain, "path": $0.path]
    }
    var envelope: [String: Any] = ["cookies": cookieObjs]
    if let prompt { envelope["prompt"] = prompt }
    if let marker { envelope["marker"] = marker }
    let stdinData = (try? JSONSerialization.data(withJSONObject: envelope)) ?? Data()

    // Shared mutable state touched from pipe callbacks (background queues).
    final class Box: @unchecked Sendable {
      var stdout = Data()
      var stderrLine = Data()
      var checkpoints: [SidecarCheckpointEvent] = []
      let lock = NSLock()
      func snapshot() -> (Data, [SidecarCheckpointEvent]) {
        lock.lock(); defer { lock.unlock() }
        return (stdout, checkpoints)
      }
      func appendStdout(_ data: Data) {
        lock.lock(); stdout.append(data); lock.unlock()
      }
    }
    let box = Box()
    stdoutPipe.fileHandleForReading.readabilityHandler = { fh in
      let data = fh.availableData
      if data.isEmpty { fh.readabilityHandler = nil; return }
      box.lock.lock(); box.stdout.append(data); box.lock.unlock()
    }
    stderrPipe.fileHandleForReading.readabilityHandler = { fh in
      let data = fh.availableData
      if data.isEmpty { fh.readabilityHandler = nil; return }
      box.lock.lock()
      box.stderrLine.append(data)
      var lines: [String] = []
      while let nl = box.stderrLine.firstIndex(of: 0x0A) {
        let lineData = box.stderrLine[..<nl]
        box.stderrLine.removeSubrange(...nl)
        if let s = String(data: Data(lineData), encoding: .utf8) { lines.append(s) }
      }
      box.lock.unlock()
      for line in lines {
        if line.hasPrefix("CHECKPOINT ") {
          let payload = String(line.dropFirst("CHECKPOINT ".count))
          var ev = SidecarCheckpointEvent(submitted: payload.contains("true"), nodeId: nil, sessionId: nil)
          if let obj = try? JSONSerialization.jsonObject(with: Data(payload.utf8)) as? [String: Any] {
            ev.submitted = (obj["submitted"] as? Bool) ?? ev.submitted
            ev.nodeId = obj["node_id"] as? String
            ev.sessionId = obj["session_id"] as? String
          }
          box.lock.lock(); box.checkpoints.append(ev); box.lock.unlock()
          if let onCheckpoint {
            Task { @MainActor in onCheckpoint(ev) }
          }
        } else if line.hasPrefix("PROGRESS "), let onProgress {
          let b64 = String(line.dropFirst("PROGRESS ".count))
          if let data = Data(base64Encoded: b64), let text = String(data: data, encoding: .utf8) {
            Task { @MainActor in onProgress(text) }
          }
        }
        // Other stderr lines are structural diagnostics; not logged here
        // to keep chat content and credentials out of every log.
      }
    }

    do {
      try proc.run()
    } catch {
      return SidecarResult(kind: "spawn_error", json: ["error": "协议 sidecar 启动失败"], checkpoints: [], exitCode: -1, cancelled: false)
    }
    DispatchQueue.global(qos: .userInitiated).async {
      try? stdinPipe.fileHandleForWriting.write(contentsOf: stdinData)
      try? stdinPipe.fileHandleForWriting.close()
    }

    let deadline = Date().addingTimeInterval(timeoutSeconds)
    var cancelled = false
    while proc.isRunning {
      if Task.isCancelled || Date() > deadline {
        cancelled = Task.isCancelled
        proc.terminate()
        let killDeadline = Date().addingTimeInterval(2)
        while proc.isRunning && Date() < killDeadline {
          try? await Task.sleep(nanoseconds: 100_000_000)
        }
        if proc.isRunning { kill(proc.processIdentifier, SIGKILL) }
        break
      }
      try? await Task.sleep(nanoseconds: 120_000_000)
    }
    proc.waitUntilExit()
    // Drain any trailing pipe data.
    try? await Task.sleep(nanoseconds: 60_000_000)
    stdoutPipe.fileHandleForReading.readabilityHandler = nil
    stderrPipe.fileHandleForReading.readabilityHandler = nil
    if let rest = try? stdoutPipe.fileHandleForReading.readToEnd(), !rest.isEmpty {
      box.appendStdout(rest)
    }

    let (stdoutData, checkpoints) = box.snapshot()

    var json: [String: Any] = [:]
    if let text = String(data: stdoutData, encoding: .utf8) {
      // stdout is a single JSON line; take the last non-empty line.
      for line in text.split(separator: "\n").reversed() {
        if let obj = try? JSONSerialization.jsonObject(with: Data(line.utf8)) as? [String: Any] {
          json = obj
          break
        }
      }
    }
    let kind: String
    if cancelled {
      kind = "fallback"
    } else if let k = json["kind"] as? String {
      kind = k
    } else if (json["ok"] as? Bool) == true {
      kind = "ok"
    } else {
      kind = "fallback"
    }
    // stdout checkpoint_events are authoritative if stderr raced.
    var finalCheckpoints = checkpoints
    if let events = json["checkpoint_events"] as? [[String: Any]], !events.isEmpty {
      finalCheckpoints = events.map {
        SidecarCheckpointEvent(
          submitted: ($0["submitted"] as? Bool) ?? false,
          nodeId: $0["node_id"] as? String,
          sessionId: $0["session_id"] as? String)
      }
    }
    return SidecarResult(kind: kind, json: json, checkpoints: finalCheckpoints, exitCode: proc.terminationStatus, cancelled: cancelled)
  }

  // MARK: - Checkpoint persistence (submitted-unconfirmed)

  func protocolCheckpointDir() -> URL {
    let dir = userDataDir.appendingPathComponent("protocol-checkpoints", isDirectory: true)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
  }

  /// Persist submitted-unconfirmed state for crash reconciliation.
  /// Contains ids + prompt hash only — no credentials, no message text.
  func writeProtocolCheckpoint(msgId: String, groupId: String, accountId: String, title: String, nodeId: String?, sessionId: String?, prompt: String) {
    let hash = SHA256.hash(data: Data(prompt.utf8)).map { String(format: "%02x", $0) }.joined()
    let obj: [String: Any] = [
      "msgId": msgId, "groupId": groupId, "accountId": accountId, "title": title,
      "nodeId": nodeId ?? NSNull(), "sessionId": sessionId ?? NSNull(),
      "promptSha256": hash, "state": "submitted-unconfirmed", "submittedAtMs": nowMs(),
    ]
    guard let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]) else { return }
    let url = protocolCheckpointDir().appendingPathComponent("\(msgId).json")
    try? data.write(to: url, options: .atomic)
    try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
  }

  func deleteProtocolCheckpoint(msgId: String) {
    try? FileManager.default.removeItem(at: protocolCheckpointDir().appendingPathComponent("\(msgId).json"))
  }

  // MARK: - Circuit breaker (per account, in-memory)

  func protocolCircuitOpen(accountId: String) -> Bool {
    (protocolCircuits[accountId]?.openUntilMs ?? 0) > nowMs()
  }

  func protocolCircuitRecordFailure(accountId: String) {
    var st = protocolCircuits[accountId] ?? (failures: 0, openUntilMs: 0)
    st.failures += 1
    if st.failures >= PROTOCOL_CIRCUIT_THRESHOLD {
      st.openUntilMs = nowMs() + PROTOCOL_CIRCUIT_OPEN_MS
      phase2Log("protocol circuit OPEN account=\(accountId) failures=\(st.failures)")
    }
    protocolCircuits[accountId] = st
  }

  func protocolCircuitRecordSuccess(accountId: String) {
    protocolCircuits.removeValue(forKey: accountId)
  }

  // MARK: - Session title / binding

  func protocolSessionTitle(for group: GroupChatRecord) -> String {
    let collision = store.groupChats.contains { $0.id != group.id && $0.name == group.name }
    var base = "Switcher群聊·\(group.name)"
    if collision { base += "·\(group.id.prefix(6))" }
    if group.protocolTopicEpoch > 0 { base += "·话题\(group.protocolTopicEpoch)" }
    return base
  }

  func recordProtocolSession(groupId: String, member: MemberKey, sessionId: String, title: String) {
    guard !sessionId.isEmpty,
          let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { return }
    var sessions = store.groupChats[gIdx].protocolSessions
    if let idx = sessions.firstIndex(where: { $0.member == member }) {
      sessions[idx].sessionId = sessionId
      sessions[idx].title = title
      sessions[idx].updatedAtMs = nowMs()
    } else {
      sessions.append(GroupProtocolSession(member: member, sessionId: sessionId, title: title, updatedAtMs: nowMs()))
    }
    store.groupChats[gIdx].protocolSessions = sessions
  }

  func sessionIdFromThreadUrl(_ threadUrl: String?) -> String? {
    guard let threadUrl, let url = URL(string: threadUrl) else { return nil }
    let parts = url.path.split(separator: "/").map(String.init)
    // /thread/<id> or /chat/<id> style paths; fall back to last component.
    if let idx = parts.firstIndex(where: { $0 == "thread" || $0 == "chat" || $0 == "session" }),
       idx + 1 < parts.count {
      return parts[idx + 1]
    }
    return parts.last
  }

  // MARK: - Artifacts from protocol media

  /// Move sidecar-saved media into the artifacts dir and build records
  /// carrying only localPath + sha256 + size + mime (never a raw URL).
  func storeProtocolArtifacts(msgId: String, media: [[String: Any]]) -> [GroupArtifact] {
    let artifactsDir = userDataDir.appendingPathComponent("artifacts", isDirectory: true)
    try? FileManager.default.createDirectory(at: artifactsDir, withIntermediateDirectories: true)
    var out: [GroupArtifact] = []
    for item in media.prefix(8) {
      let mime = item["mime_type"] as? String
      let rawKind = (item["kind"] as? String) ?? ""
      let kind = ["image", "video", "file"].contains(rawKind) ? rawKind
        : (mime ?? "").hasPrefix("video/") ? "video"
        : (mime ?? "").hasPrefix("image/") ? "image" : "file"
      let name = (item["name"] as? String).flatMap { $0.isEmpty ? nil : String($0.prefix(120)) }
      // Explicit failure record: a generated artifact that could not be
      // saved must be visible in the group, never silently dropped.
      guard let savedPath = item["saved_path"] as? String, !savedPath.isEmpty else {
        let err = (item["save_error"] as? String) ?? "产物取回失败（sidecar 未保存文件）"
        out.append(GroupArtifact(
          id: "art_\(UUID().uuidString.prefix(8))", kind: kind,
          url: nil, localPath: nil, dataUrl: nil, mimeType: mime,
          sizeBytes: item["size_bytes_reported"] as? Int, sha256: nil,
          createdAtMs: nowMs(), name: name, saveError: err))
        continue
      }
      let ext = (savedPath as NSString).pathExtension.isEmpty ? "bin" : (savedPath as NSString).pathExtension
      let dest = artifactsDir.appendingPathComponent("\(msgId)-\(out.count).\(ext)")
      try? FileManager.default.removeItem(at: dest)
      guard (try? FileManager.default.moveItem(atPath: savedPath, toPath: dest.path)) != nil else {
        out.append(GroupArtifact(
          id: "art_\(UUID().uuidString.prefix(8))", kind: kind,
          url: nil, localPath: nil, dataUrl: nil, mimeType: mime,
          sizeBytes: item["saved_size"] as? Int, sha256: item["sha256"] as? String,
          createdAtMs: nowMs(), name: name, saveError: "产物落盘失败（移动文件出错）"))
        continue
      }
      try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
      let data = try? Data(contentsOf: dest)
      let sha = data.map { SHA256.hash(data: $0).map { String(format: "%02x", $0) }.joined() }
      let size = data?.count ?? (item["saved_size"] as? Int)
      // Size + hash verification against sidecar-reported metadata.
      var saveError: String? = nil
      if let data {
        if data.isEmpty {
          saveError = "产物文件为空，保存失败"
        } else if data.count > 64 * 1024 * 1024 {
          saveError = "产物超过 64MB 上限，未保存"
          try? FileManager.default.removeItem(at: dest)
        } else if let reported = item["saved_size"] as? Int, reported > 0, reported != data.count {
          saveError = "产物大小校验失败（报告 \(reported)B，实际 \(data.count)B）"
        } else if let reportedSha = item["sha256"] as? String, let sha,
                  reportedSha.lowercased() != sha.lowercased() {
          saveError = "产物哈希校验失败，文件可能损坏"
        }
      } else {
        saveError = "产物落盘后无法读取"
      }
      var dataUrl: String? = nil
      if saveError == nil, let data, data.count <= 1_500_000, (mime ?? "").hasPrefix("image/") {
        dataUrl = "data:\(mime ?? "image/png");base64,\(data.base64EncodedString())"
      }
      out.append(GroupArtifact(
        id: "art_\(UUID().uuidString.prefix(8))",
        kind: kind,
        url: nil, localPath: saveError == nil ? dest.path : nil, dataUrl: dataUrl, mimeType: mime,
        sizeBytes: size, sha256: sha ?? (item["sha256"] as? String), createdAtMs: nowMs(),
        name: name, saveError: saveError))
    }
    return out
  }

  /// Placeholder reply text when a member returned only artifacts.
  func artifactOnlyReplyText(_ artifacts: [GroupArtifact]) -> String {
    let ok = artifacts.filter { $0.saveError == nil }
    if ok.contains(where: { $0.kind == "video" }) { return "（已生成视频，见下方）" }
    if ok.contains(where: { $0.kind == "file" }) { return "（已生成文件，见下方）" }
    if !ok.isEmpty { return "（已生成图片，见下方）" }
    return "（产物取回失败，见下方说明）"
  }

  // MARK: - History reconciliation

  /// Poll history-check by node_id until the reply completes or attempts
  /// run out. Returns (foundUserNode, replyText, replyStatus).
  func reconcileProtocolHistory(accountId: String, title: String, nodeId: String?, proxyUrl: String?, attempts: Int) async -> (Bool, String?, String?) {
    let cookies = await readCookies(fromAccountId: accountId)
    var found = false
    var reply: String? = nil
    var status: String? = nil
    for i in 0..<max(1, attempts) {
      var args = ["history-check", "--account-uuid", accountId, "--title", title]
      if let nodeId, !nodeId.isEmpty { args += ["--node-id", nodeId] }
      if let proxyUrl, !proxyUrl.isEmpty { args += ["--proxy", proxyUrl] }
      let res = await runSidecar(args: args, cookies: cookies, marker: nodeId ?? " ", timeoutSeconds: 60)
      if res.kind == "ok" {
        let nodeCount = (res.json["node_user_count"] as? Int) ?? 0
        let markerCount = (res.json["marker_user_count"] as? Int) ?? 0
        found = nodeCount > 0 || (nodeId == nil && markerCount > 0)
        reply = res.json["reply_text"] as? String
        status = res.json["reply_status"] as? String
        if found, let reply, !reply.isEmpty, status == "completed" || status == nil {
          return (true, reply, status)
        }
      }
      if i + 1 < attempts {
        try? await Task.sleep(nanoseconds: 10_000_000_000)
        if Task.isCancelled { break }
      }
    }
    return (found, reply, status)
  }

  // MARK: - Main protocol turn

  func protocolEligible(member: EligibleMember, attachments: [GroupChatAttachment]) -> Bool {
    guard member.key.kind == "muse", store.settings.protocolGroupEnabled else { return false }
    guard let acc = store.accounts.first(where: { $0.id == member.key.id }),
          acc.protocolEnabled, acc.authState != "logged_out" else { return false }
    if protocolCircuitOpen(accountId: member.key.id) {
      phase2Log("protocol circuit open, DOM direct account=\(member.key.id)")
      return false
    }
    // P1: >2MB / video / file attachments go through the sidecar's
    // chunked fs/write upload (local-path streaming on desktop).
    // 1.13.10: no downstream total-size cap here — LAN remote
    // attachments are size-unlimited and phone-local ones too; if
    // the official platform itself rejects a file, that error is
    // surfaced to the user (see fallbackDom reason).
    _ = attachments
    return true
  }

  func runProtocolMemberTurn(
    groupId: String, member: EligibleMember, msgId: String, rawContent: String,
    stageInstr: String?, hopDepth: Int, attachments: [GroupChatAttachment],
    incremental: (text: String, ids: [String]), expectedGen: Int
  ) async -> ProtocolTurnResult {
    guard let g = store.groupChats.first(where: { $0.id == groupId }),
          let acc = store.accounts.first(where: { $0.id == member.key.id }) else {
      return .fallbackDom(reason: nil)
    }
    let title = protocolSessionTitle(for: g)
    let syncKey = "\(groupId)|\(member.key.keyId)"
    let fp = "\(g.sharedContext)|\(g.sharedSkills.filter(\.enabled).map(\.name).joined(separator: ","))|\(g.memberRoles.first(where: { $0.member == member.key })?.role ?? "")|brief:\(g.brief?.version ?? 0)|protocol:\(title)"
    let prompts = buildGroupMemberPrompt(
      group: g, memberKey: member.key, memberAlias: member.alias,
      eligible: eligibleMembers(for: g), rawUserContent: rawContent,
      stageInstruction: stageInstr,
      includeKnowledge: groupContextSynced[syncKey] != fp,
      hopDepth: hopDepth, incrementalContext: incremental.text,
      briefSegment: briefSegmentFor(group: g, member: member.key))
    let prompt = prompts.combinedWebPrompt

    // Attachment temp files (0600, deleted after the turn).
    let attachDir = userDataDir.appendingPathComponent("protocol-attach-\(msgId)", isDirectory: true)
    var attachPaths: [String] = []
    if !attachments.isEmpty {
      try? FileManager.default.createDirectory(at: attachDir, withIntermediateDirectories: true)
      for (i, att) in attachments.enumerated() {
        // Large files already live under artifacts/; pass the path so the
        // sidecar streams it in chunks instead of base64 through stdin.
        if let localPath = att.localPath, FileManager.default.fileExists(atPath: localPath) {
          attachPaths.append(localPath)
          continue
        }
        guard let comma = att.dataUrl.firstIndex(of: ","),
              let data = Data(base64Encoded: String(att.dataUrl[att.dataUrl.index(after: comma)...])) else { continue }
        let nameExt = (att.name as NSString).pathExtension.lowercased()
        let ext = !nameExt.isEmpty && nameExt.count <= 8 ? nameExt
          : att.mimeType.contains("jpeg") || att.mimeType.contains("jpg") ? "jpg"
          : att.mimeType.contains("webp") ? "webp" : att.mimeType.contains("gif") ? "gif"
          : att.mimeType.contains("mp4") ? "mp4" : att.mimeType.contains("quicktime") ? "mov"
          : att.mimeType.contains("webm") ? "webm" : att.mimeType.contains("pdf") ? "pdf" : "png"
        let url = attachDir.appendingPathComponent("attach-\(i).\(ext)")
        if (try? data.write(to: url, options: .atomic)) != nil {
          try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
          attachPaths.append(url.path)
        }
      }
      // Never silently drop an attachment: count mismatch fails the turn
      // explicitly instead of sending text-only.
      if attachPaths.count != attachments.count {
        updateMsg(groupId: groupId, msgId: msgId, status: "error",
                  error: .some("附件准备失败（\(attachPaths.count)/\(attachments.count) 就绪），未发送，请重新添加附件后重试"),
                  channel: "protocol", persist: true)
        return .handled(failKind: nil)
      }
    }
    defer { try? FileManager.default.removeItem(at: attachDir) }

    let mediaDir = userDataDir.appendingPathComponent("protocol-media-\(msgId)", isDirectory: true)
    try? FileManager.default.createDirectory(at: mediaDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: mediaDir) }

    let cookies = await readCookies(fromAccountId: member.key.id)
    updateMsg(groupId: groupId, msgId: msgId, status: "sending", error: .some(nil), channel: "protocol")

    for attempt in 1...2 {
      if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return .handled(failKind: nil) }
      var args = ["send", "--account-uuid", member.key.id, "--title", title,
                  "--media-out-dir", mediaDir.path]
      for p in attachPaths { args += ["--attach", p] }
      if let proxy = acc.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
      phase2Log("protocol send attempt=\(attempt) group=\(groupId) member=\(member.key.keyId) title=\(title) attach=\(attachPaths.count)")
      let res = await runSidecar(
        args: args, cookies: cookies, prompt: prompt, timeoutSeconds: 600,
        onCheckpoint: { [weak self] ev in
          guard let self else { return }
          if ev.submitted {
            self.writeProtocolCheckpoint(msgId: msgId, groupId: groupId, accountId: member.key.id,
                                         title: title, nodeId: ev.nodeId, sessionId: ev.sessionId, prompt: prompt)
            self.updateMsg(groupId: groupId, msgId: msgId, status: "streaming", channel: "protocol")
          }
        },
        onProgress: { [weak self] partial in
          guard let self, !self.isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return }
          self.updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: partial, channel: "protocol")
        })
      phase2Log("protocol outcome kind=\(res.kind) exit=\(res.exitCode) checkpoints=\(res.checkpoints.map { $0.submitted ? "T" : "F" }.joined()) group=\(groupId) member=\(member.key.keyId)")

      if res.cancelled {
        // Stopped by user: if submitted, checkpoint stays for reconciliation.
        if !res.submittedUnconfirmed { deleteProtocolCheckpoint(msgId: msgId) }
        return .handled(failKind: nil)
      }

      switch res.kind {
      case "ok":
        protocolCircuitRecordSuccess(accountId: member.key.id)
        deleteProtocolCheckpoint(msgId: msgId)
        groupContextSynced[syncKey] = fp
        markContextDelivered(groupId: groupId, member: member.key, ids: incremental.ids, fingerprint: fp)
        if let sid = sessionIdFromThreadUrl(res.json["thread_url"] as? String) ?? res.lastSessionId {
          recordProtocolSession(groupId: groupId, member: member.key, sessionId: sid, title: title)
        }
        var reply = (res.json["reply_text"] as? String) ?? ""
        let media = (res.json["media"] as? [[String: Any]]) ?? []
        let artifacts = storeProtocolArtifacts(msgId: msgId, media: media)
        if reply.isEmpty && !artifacts.isEmpty { reply = artifactOnlyReplyText(artifacts) }
        usageTracker.recordMuseTurn(accountId: member.key.id, alias: member.alias, inputText: prompt, outputText: reply)
        updateMsg(groupId: groupId, msgId: msgId, status: "done", content: reply, error: .some(nil),
                  artifacts: artifacts.isEmpty ? nil : artifacts, channel: "protocol",
                  protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
        return .reply(reply)

      case "needs_approval":
        protocolCircuitRecordSuccess(accountId: member.key.id)
        deleteProtocolCheckpoint(msgId: msgId)
        groupContextSynced[syncKey] = fp
        markContextDelivered(groupId: groupId, member: member.key, ids: incremental.ids, fingerprint: fp)
        let sid = sessionIdFromThreadUrl(res.json["thread_url"] as? String) ?? res.lastSessionId
        if let sid { recordProtocolSession(groupId: groupId, member: member.key, sessionId: sid, title: title) }
        var approval = decodeApproval(res.json["approval"])
        let approvalConvId = approval?.conversationId
        approval?.sessionId = sid ?? approvalConvId
        approval?.receivedAtMs = nowMs()
        let partial = (res.json["partial_text"] as? String) ?? ""
        updateMsg(groupId: groupId, msgId: msgId, status: "waiting_approval", content: partial,
                  error: .some(nil), channel: "protocol", protocolApproval: .some(approval), persist: true)
        phase2Log("protocol approval suspended group=\(groupId) member=\(member.key.keyId) options=\(approval?.options.count ?? 0)")
        return .handled(failKind: "waiting_approval")

      case "needs_auth" where !res.submittedUnconfirmed:
        deleteProtocolCheckpoint(msgId: msgId)
        updateMsg(groupId: groupId, msgId: msgId, status: "needs_auth",
                  error: .some("登录已过期（协议通道），请打开该账号重新登录后再试"), channel: "protocol", persist: true)
        return .handled(failKind: "needs_auth")

      default:
        if res.submittedUnconfirmed {
          // Submitted but unconfirmed: reconcile, never DOM-resend.
          updateMsg(groupId: groupId, msgId: msgId, status: "streaming",
                    content: "已提交，正在对账确认回复…", channel: "protocol")
          let (found, reply, _) = await reconcileProtocolHistory(
            accountId: member.key.id, title: title, nodeId: res.lastNodeId,
            proxyUrl: acc.proxyUrl, attempts: 6)
          if found, let reply, !reply.isEmpty {
            protocolCircuitRecordSuccess(accountId: member.key.id)
            deleteProtocolCheckpoint(msgId: msgId)
            groupContextSynced[syncKey] = fp
            markContextDelivered(groupId: groupId, member: member.key, ids: incremental.ids, fingerprint: fp)
            if let sid = res.lastSessionId { recordProtocolSession(groupId: groupId, member: member.key, sessionId: sid, title: title) }
            updateMsg(groupId: groupId, msgId: msgId, status: "done", content: reply, error: .some(nil),
                      channel: "protocol", protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
            phase2Log("protocol reconcile recovered reply group=\(groupId) member=\(member.key.keyId)")
            return .reply(reply)
          }
          updateMsg(groupId: groupId, msgId: msgId, status: "error",
                    error: .some(found
                      ? "消息已送达但回复未完成（已对账，未自动重发以防重复），请稍后重试本条或前往该账号页确认"
                      : "发送结果未确认（已对账未找到该消息，未自动重发以防重复），请前往该账号页确认后再重试"),
                    channel: "protocol", persist: true)
          phase2Log("protocol reconcile unresolved found=\(found) group=\(groupId) member=\(member.key.keyId)")
          return .handled(failKind: nil)
        }
        // Pre-submit failure: count toward circuit, retry once, then DOM.
        protocolCircuitRecordFailure(accountId: member.key.id)
        deleteProtocolCheckpoint(msgId: msgId)
        if attempt == 1 {
          phase2Log("protocol pre-submit failure, retrying once group=\(groupId) member=\(member.key.keyId) kind=\(res.kind)")
          continue
        }
        phase2Log("protocol pre-submit failure x2, DOM fallback group=\(groupId) member=\(member.key.keyId) kind=\(res.kind)")
        let reason = (res.json["error"] as? String)
          .map { String($0.prefix(300)) }
        return .fallbackDom(reason: reason)
      }
    }
    return .fallbackDom(reason: nil)
  }

  func decodeApproval(_ raw: Any?) -> GroupApprovalRecord? {
    guard let raw,
          let data = try? JSONSerialization.data(withJSONObject: raw),
          let approval = try? JSONDecoder().decode(GroupApprovalRecord.self, from: data) else {
      return nil
    }
    return approval
  }

  // MARK: - Approval decision (user-driven, multi-round)

  func decideGroupApproval(groupId: String, msgId: String, decision: String) async throws -> ManagerSnapshot {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }),
          let mIdx = store.groupChats[gIdx].messages.firstIndex(where: { $0.id == msgId }),
          store.groupChats[gIdx].messages[mIdx].status == "waiting_approval",
          let approval = store.groupChats[gIdx].messages[mIdx].protocolApproval,
          let sender = store.groupChats[gIdx].messages[mIdx].sender, sender.kind == "muse" else {
      throw AppError("未找到待确认的协议审批")
    }
    guard approval.options.contains(where: { $0.decision == decision }) else {
      throw AppError("该决策不在确认卡选项中，已拒绝")
    }
    // Self-test only: seeded cards (provider musemux-selftest) resume
    // locally without a sidecar/account. The flag is set solely by
    // --remote-selftest, which must run on a throwaway data dir; a
    // normal launch can never take this branch.
    if remoteSelfTestAutoConfirm, approval.provider == "musemux-selftest" {
      recordApprovalResolution(
        kind: "group", containerId: groupId, messageId: msgId,
        approval: approval,
        member: store.groupChats[gIdx].messages[mIdx].senderName,
        group: store.groupChats[gIdx].name, decision: decision)
      let approved = decision != "deny" && decision != "reject"
      updateMsg(groupId: groupId, msgId: msgId,
                status: approved ? "done" : "error",
                content: approved ? "（自测）已批准，任务继续完成。" : "",
                error: .some(approved ? nil : "（自测）已拒绝，任务取消。"),
                channel: "protocol", protocolApproval: .some(nil),
                model: .some("默认模型"), persist: true)
      return persistAndEmit()
    }
    let group = store.groupChats[gIdx]
    let title = protocolSessionTitle(for: group)
    let acc = store.accounts.first(where: { $0.id == sender.id })
    let cookies = await readCookies(fromAccountId: sender.id)
    let sessionId = approval.sessionId ?? approval.conversationId ?? ""

    // Confirm the card is still pending before deciding it.
    var pendingArgs = ["pending-approvals", "--account-uuid", sender.id, "--title", title,
                       "--approval-id", approval.approvalId]
    if let proxy = acc?.proxyUrl, !proxy.isEmpty { pendingArgs += ["--proxy", proxy] }
    let pending = await runSidecar(args: pendingArgs, cookies: cookies, timeoutSeconds: 60)
    if pending.kind == "ok", (pending.json["approval_id_present"] as? Bool) == false {
      updateMsg(groupId: groupId, msgId: msgId, status: "error",
                error: .some("确认卡已失效或已被处理，本轮已中断，可重试本条消息"),
                channel: "protocol", protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
      return persistAndEmit()
    }

    recordApprovalResolution(
      kind: "group", containerId: groupId, messageId: msgId,
      approval: approval,
      member: store.groupChats[gIdx].messages[mIdx].senderName,
      group: store.groupChats[gIdx].name, decision: decision)
    updateMsg(groupId: groupId, msgId: msgId, status: "streaming", error: .some(nil), channel: "protocol", persist: true)
    let mediaDir = userDataDir.appendingPathComponent("protocol-media-\(msgId)", isDirectory: true)
    try? FileManager.default.createDirectory(at: mediaDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: mediaDir) }

    var args = ["approve-resume", "--account-uuid", sender.id,
                "--session-id", sessionId, "--approval-id", approval.approvalId,
                "--decision", decision, "--media-out-dir", mediaDir.path]
    if let rev = approval.messageRevision { args += ["--message-revision", String(rev)] }
    if decision == "allow_always", let scope = approval.allowAlwaysScope, !scope.isEmpty {
      args += ["--allow-always-scope", scope]
    }
    if let proxy = acc?.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
    phase2Log("protocol approve-resume group=\(groupId) member=\(sender.keyId) decision=\(decision)")
    let res = await runSidecar(
      args: args, cookies: cookies, timeoutSeconds: 600,
      onProgress: { [weak self] partial in
        self?.updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: partial, channel: "protocol")
      })
    phase2Log("protocol approve-resume outcome kind=\(res.kind) exit=\(res.exitCode) group=\(groupId)")

    switch res.kind {
    case "ok":
      var reply = (res.json["reply_text"] as? String) ?? ""
      let media = (res.json["media"] as? [[String: Any]]) ?? []
      let artifacts = storeProtocolArtifacts(msgId: msgId, media: media)
      if reply.isEmpty && !artifacts.isEmpty { reply = artifactOnlyReplyText(artifacts) }
      updateMsg(groupId: groupId, msgId: msgId, status: "done", content: reply, error: .some(nil),
                artifacts: artifacts.isEmpty ? nil : artifacts, channel: "protocol",
                protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
    case "needs_approval":
      // Another card in the same turn: persist and suspend again.
      var next = decodeApproval(res.json["approval"])
      next?.sessionId = sessionIdFromThreadUrl(res.json["thread_url"] as? String) ?? sessionId
      next?.receivedAtMs = nowMs()
      let partial = (res.json["partial_text"] as? String) ?? ""
      updateMsg(groupId: groupId, msgId: msgId, status: "waiting_approval", content: partial,
                error: .some(nil), channel: "protocol", protocolApproval: .some(next), persist: true)
    case "needs_auth":
      updateMsg(groupId: groupId, msgId: msgId, status: "needs_auth",
                error: .some("登录已过期（协议通道），请打开该账号重新登录后再试"),
                channel: "protocol", persist: true)
    default:
      updateMsg(groupId: groupId, msgId: msgId, status: "error",
                error: .some("审批恢复失败（未自动重发），可重试本条消息"),
                channel: "protocol", protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
    }
    return persistAndEmit()
  }

  // MARK: - Crash reconciliation on launch

  func reconcileProtocolCheckpointsOnLaunch() {
    let dir = protocolCheckpointDir()
    guard let files = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil),
          !files.isEmpty else { return }
    Task { @MainActor [weak self] in
      guard let self else { return }
      for file in files where file.pathExtension == "json" {
        guard let data = try? Data(contentsOf: file),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let msgId = obj["msgId"] as? String,
              let groupId = obj["groupId"] as? String,
              let accountId = obj["accountId"] as? String,
              let title = obj["title"] as? String else { continue }
        let msg = self.store.groupChats.first(where: { $0.id == groupId })?
          .messages.first(where: { $0.id == msgId })
        guard let msg, ["sending", "streaming", "queued"].contains(msg.status) else {
          // Already resolved in the store; checkpoint is stale.
          try? FileManager.default.removeItem(at: file)
          continue
        }
        self.phase2Log("protocol launch reconcile msg=\(msgId) group=\(groupId)")
        let proxy = self.store.accounts.first(where: { $0.id == accountId })?.proxyUrl
        let (found, reply, _) = await self.reconcileProtocolHistory(
          accountId: accountId, title: title, nodeId: obj["nodeId"] as? String,
          proxyUrl: proxy, attempts: 3)
        if found, let reply, !reply.isEmpty {
          self.updateMsg(groupId: groupId, msgId: msgId, status: "done", content: reply,
                         error: .some(nil), channel: "protocol", protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
          try? FileManager.default.removeItem(at: file)
        } else {
          self.updateMsg(groupId: groupId, msgId: msgId, status: "error",
                         error: .some("上次发送结果未确认（已对账，未自动重发以防重复），请前往该账号页确认后再重试"),
                         channel: "protocol", persist: true)
          // Keep the checkpoint file for manual follow-up.
        }
      }
    }
  }
}
