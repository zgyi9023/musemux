import Foundation

/// AppController side of the dispatch API: resolves member/group names,
/// reuses sendGroupMessage (protocol-first named session, DOM fallback
/// pre-send, approval cards suspend), and reports reply/file status.
/// 1.13.0 adds read-only single-chat sessions/messages (see
/// dispatchReadSessions/dispatchReadMessages in AppController.swift,
/// reusing the phone relay listThreads/getChat read path; no sending,
/// no approving, loopback + token only).
struct DispatchRecord {
  var id: String
  var groupId: String
  var groupName: String
  var targets: [MemberKey]
  var targetNames: [String]
  var userMessageId: String?
  var createdAtMs: Int64
  var nudges: Int = 0
}

extension AppController {
  func setupDispatchApi() {
    if dispatchApi == nil {
      let server = DispatchApiServer(userDataDir: userDataDir)
      server.onMembers = { [weak self] in
        await MainActor.run { self?.dispatchMembersPayload() ?? ["members": []] }
      }
      server.onGroups = { [weak self] in
        await MainActor.run { self?.dispatchGroupsPayload() ?? ["groups": []] }
      }
      server.onCreateGroup = { [weak self] body in
        guard let self else { throw AppError("app unavailable") }
        return try await MainActor.run { try self.dispatchApiCreateGroup(body) }
      }
      server.onDispatch = { [weak self] body in
        guard let self else { throw AppError("app unavailable") }
        return try await self.dispatchApiDispatch(body)
      }
      server.onStatus = { [weak self] id in
        await MainActor.run { self?.dispatchStatusPayload(id) }
      }
      server.onNudge = { [weak self] id, text in
        guard let self else { throw AppError("app unavailable") }
        return try await self.dispatchApiNudge(id, text: text)
      }
      server.onSessions = { [weak self] query in
        guard let self else { throw AppError("app unavailable") }
        return try await self.dispatchReadSessions(query)
      }
      server.onMessages = { [weak self] query in
        guard let self else { throw AppError("app unavailable") }
        return try await self.dispatchReadMessages(query)
      }
      dispatchApi = server
    }
    if store.settings.dispatchApiEnabled { dispatchApi?.start() } else { dispatchApi?.stop() }
  }

  @MainActor
  func dispatchMembersPayload() -> [String: Any] {
    let members: [[String: Any]] = store.accounts.map { acc in
      var m: [String: Any] = [
        "name": acc.alias, "kind": "muse", "authState": acc.authState,
      ]
      if let q = acc.quotaPercent { m["quotaRemainingPercent"] = q }
      if let t = acc.quotaText { m["quotaText"] = t }
      return m
    }
    let groups: [[String: Any]] = store.groupChats.filter(\.syncToOtherDevices).map { g in
      ["name": g.name, "memberCount": g.members.count]
    }
    return ["members": members, "groups": groups]
  }

  @MainActor
  func dispatchGroupPayload(_ g: GroupChatRecord) -> [String: Any] {
    let names = g.members.compactMap { key in
      store.accounts.first(where: { $0.id == key.id })?.alias
    }
    return ["id": g.id, "name": g.name, "memberCount": g.members.count, "members": names]
  }

  @MainActor
  func dispatchGroupsPayload() -> [String: Any] {
    // Local-only groups are invisible outside this Mac's UI (1.13.8).
    ["groups": store.groupChats.filter(\.syncToOtherDevices).map { dispatchGroupPayload($0) }]
  }

  /// Create a group via API, mirroring the UI createGroupChat path
  /// (same record defaults). Duplicate name returns the existing group
  /// with created=false instead of making a second one. Does not steal
  /// UI focus (activeGroupId untouched).
  @MainActor
  func dispatchApiCreateGroup(_ body: [String: Any]) throws -> [String: Any] {
    let name = String(((body["name"] as? String) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines).prefix(32))
    guard !name.isEmpty else { throw AppError("name required") }
    if let existing = store.groupChats.first(where: { $0.name == name }) {
      var payload = dispatchGroupPayload(existing)
      payload["created"] = false
      return payload
    }
    var members: [MemberKey] = []
    if let names = body["members"] as? [String], !names.isEmpty {
      for raw in names {
        let alias = raw.trimmingCharacters(in: .whitespaces)
        guard let acc = store.accounts.first(where: { $0.alias == alias }) else {
          throw AppError("member not found: \(alias)")
        }
        let key = MemberKey(kind: "muse", id: acc.id)
        if !members.contains(key) { members.append(key) }
      }
    } else {
      members = store.accounts.map { MemberKey(kind: "muse", id: $0.id) }
    }
    guard !members.isEmpty else { throw AppError("no members available") }
    let record = GroupChatRecord(
      id: UUID().uuidString.lowercased(), name: name, members: members,
      createdAtMs: nowMs(), messages: [], sharedContext: "", sharedSkills: [],
      memberRoles: [], workflowMode: "parallel", maxRelayHops: 2, threadBindings: [])
    store.groupChats.append(record)
    _ = persistAndEmit()
    var payload = dispatchGroupPayload(record)
    payload["created"] = true
    return payload
  }

  @MainActor
  func dispatchApiDispatch(
    _ body: [String: Any],
    resolvedAttachments: [GroupChatAttachment] = []
  ) async throws -> [String: Any] {
    let text = ((body["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { throw AppError("text required") }
    let memberName = (body["member"] as? String)?.trimmingCharacters(in: .whitespaces)
    let groupName = (body["group"] as? String)?.trimmingCharacters(in: .whitespaces)

    var target: MemberKey? = nil
    var targetName: String? = nil
    if let memberName, !memberName.isEmpty {
      guard let acc = store.accounts.first(where: { $0.alias == memberName }) else {
        throw AppError("member not found: \(memberName)")
      }
      target = MemberKey(kind: "muse", id: acc.id)
      targetName = acc.alias
    }

    let group: GroupChatRecord
    if let groupName, !groupName.isEmpty {
      guard let g = store.groupChats.first(where: { $0.name == groupName && $0.syncToOtherDevices }) else {
        throw AppError("group not found: \(groupName)")
      }
      group = g
    } else if let target {
      guard let g = store.groupChats.first(where: { $0.syncToOtherDevices && $0.members.contains(target) }) else {
        throw AppError("member is not in any group")
      }
      group = g
    } else {
      guard let g = store.groupChats.first(where: { $0.syncToOtherDevices }) else { throw AppError("no group chats") }
      group = g
    }
    if let target, !group.members.contains(target) {
      throw AppError("member not in group \(group.name)")
    }

    // 1.13.9: phone-uploaded attachments arrive pre-resolved (bound
    // E2E upload); the Mac-local path form below stays loopback-only.
    var attachments: [GroupChatAttachment] = resolvedAttachments
    if attachments.isEmpty, let paths = body["attachments"] as? [String] {
      for path in paths.prefix(4) {
        let url = URL(fileURLWithPath: path)
        guard let data = try? Data(contentsOf: url), data.count <= 8 * 1024 * 1024 else {
          throw AppError("attachment unreadable or too large: \(url.lastPathComponent)")
        }
        let ext = url.pathExtension.lowercased()
        let mime = ["png": "image/png", "jpg": "image/jpeg", "jpeg": "image/jpeg",
                    "webp": "image/webp", "gif": "image/gif"][ext] ?? "image/png"
        attachments.append(GroupChatAttachment(
          id: UUID().uuidString.lowercased(), name: url.lastPathComponent,
          mimeType: mime,
          dataUrl: "data:\(mime);base64,\(data.base64EncodedString())",
          sizeBytes: data.count))
      }
    }

    // Remote self-test: dispatching to the seeded demo group must
    // never reach real members — append the user message (with
    // attachment metadata) plus a canned reply locally instead.
    if remoteSelfTestAutoConfirm, group.id == "selftest-ui-group" {
      let t = nowMs()
      if let idx = store.groupChats.firstIndex(where: { $0.id == group.id }) {
        store.groupChats[idx].messages.append(GroupChatMessage(
          id: UUID().uuidString.lowercased(), role: "user", sender: nil,
          senderName: "我", content: text, createdAtMs: t, status: "done",
          targets: target.map { [$0] } ?? group.members, error: nil,
          attachments: attachments.isEmpty ? nil : attachments))
        store.groupChats[idx].messages.append(GroupChatMessage(
          id: UUID().uuidString.lowercased(), role: "assistant",
          sender: target ?? group.members.first,
          senderName: targetName ?? "成员甲（自测）",
          content: "（自测回复）已收到派活\(attachments.isEmpty ? "" : "与 \(attachments.count) 个附件")，这是模拟器验收的演示回复，未发送给真实成员。",
          createdAtMs: t + 1, status: "done", targets: [], error: nil))
        _ = persistAndEmit()
      }
      let id = UUID().uuidString.lowercased()
      dispatchRecords[id] = DispatchRecord(
        id: id, groupId: group.id, groupName: group.name,
        targets: target.map { [$0] } ?? group.members,
        targetNames: targetName.map { [$0] } ?? [],
        userMessageId: nil, createdAtMs: t)
      return ["dispatchId": id, "group": group.name,
              "member": targetName ?? NSNull(), "status": "running"]
    }

    let beforeIds = Set(group.messages.map(\.id))
    _ = try await sendGroupMessage(
      groupId: group.id, content: text,
      targetMembers: target.map { [$0] }, autoChannels: nil,
      attachments: attachments.isEmpty ? nil : attachments,
      // Phone-uploaded attachments were channel-validated at upload
      // and resolve time; exempt them from the Mac-local P1 caps so
      // LAN large files are not re-blocked downstream.
      remoteAttachments: !resolvedAttachments.isEmpty)
    let after = store.groupChats.first(where: { $0.id == group.id })?.messages ?? []
    let newUser = after.last(where: { !beforeIds.contains($0.id) && $0.role == "user" })
    let id = UUID().uuidString.lowercased()
    dispatchRecords[id] = DispatchRecord(
      id: id, groupId: group.id, groupName: group.name,
      targets: target.map { [$0] } ?? group.members,
      targetNames: targetName.map { [$0] } ?? [],
      userMessageId: newUser?.id, createdAtMs: nowMs())
    return ["dispatchId": id, "group": group.name,
            "member": targetName ?? NSNull(), "status": "running"]
  }

  @MainActor
  func dispatchStatusPayload(_ id: String) -> [String: Any]? {
    guard let rec = dispatchRecords[id],
          let group = store.groupChats.first(where: { $0.id == rec.groupId }) else { return nil }
    let replies = group.messages.filter {
      $0.role == "assistant" && $0.createdAtMs >= rec.createdAtMs - 5000 &&
      (rec.targets.isEmpty || ($0.sender.map { rec.targets.contains($0) } ?? false))
    }
    var status = "running"
    if replies.contains(where: { $0.status == "waiting_approval" }) {
      status = "waiting_confirmation"
    } else if !replies.isEmpty, replies.allSatisfy({ ["done", "error", "needs_auth", "stopped"].contains($0.status) }) {
      status = replies.contains(where: { $0.status == "done" }) ? "done" : "error"
    }
    let replyPayload: [[String: Any]] = replies.map { m in
      // 1.13.11: download reference included; bound callers get
      // localPath stripped by stripLocalPaths, local Dispatch API
      // callers keep it (same machine).
      var files = remoteMediaFilesPayload(
        containerKind: "group", containerId: group.id, message: m)
      let localPaths = Dictionary(
        ((m.artifacts ?? []).map { ($0.id, $0.localPath) }
          + (m.attachments ?? []).map { ($0.id, $0.localPath) })
          .compactMap { id, p in p.map { (id, $0) } },
        uniquingKeysWith: { first, _ in first })
      for i in files.indices {
        if let fid = files[i]["fileId"] as? String,
           let p = localPaths[fid] {
          files[i]["localPath"] = p
        }
      }
      return [
        "id": m.id,
        "sender": m.senderName,
        "status": m.status == "waiting_approval" ? "waiting_confirmation" : m.status,
        "content": m.content,
        "error": m.error ?? NSNull(),
        "files": files,
      ]
    }
    return ["dispatchId": id, "group": rec.groupName, "status": status,
            "nudges": rec.nudges, "replies": replyPayload]
  }

  @MainActor
  func dispatchApiNudge(_ id: String, text: String?) async throws -> [String: Any] {
    guard var rec = dispatchRecords[id] else { throw AppError("unknown dispatch id") }
    let msg = (text?.trimmingCharacters(in: .whitespacesAndNewlines)).flatMap { $0.isEmpty ? nil : $0 }
      ?? "催一下：刚才的任务进度如何？卡住请说明原因（额度/确认卡/附件/离线），完成后回报文件名和时长。"
    _ = try await sendGroupMessage(
      groupId: rec.groupId, content: msg,
      targetMembers: rec.targets.isEmpty ? nil : rec.targets, autoChannels: nil)
    rec.nudges += 1
    dispatchRecords[id] = rec
    return ["dispatchId": id, "nudges": rec.nudges, "status": "nudged"]
  }
}
