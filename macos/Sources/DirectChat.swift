import Foundation

// MARK: - P1 direct (1:1) chats
//
// One member per conversation: Muse account (protocol channel only),
// external API agent (streaming + history), or local CLI agent
// (transcript prompt; command/args/workdir semantics unchanged).
// Contexts never mix with group chats: separate records, separate
// protocol session titles ("Switcher单聊·<alias>·<chatId6>").

extension AppController {
  // Running direct turns, keyed by chat id (for stop generation).
  private static var directTasks: [String: Task<Void, Never>] = [:]

  func directMemberAlias(_ member: MemberKey) -> String {
    if member.kind == "muse" {
      return store.accounts.first(where: { $0.id == member.id })?.alias ?? member.id
    }
    return store.externalAgents.first(where: { $0.id == member.id })?.name ?? member.id
  }

  func createDirectChat(member: MemberKey) throws -> ManagerSnapshot {
    let exists = member.kind == "muse"
      ? store.accounts.contains(where: { $0.id == member.id })
      : store.externalAgents.contains(where: { $0.id == member.id })
    guard exists else { throw AppError("成员不存在，无法创建单聊") }
    let chat = DirectChatRecord(
      id: UUID().uuidString, member: member,
      title: "与 \(directMemberAlias(member)) 的单聊",
      createdAtMs: nowMs(), updatedAtMs: nowMs())
    store.directChats.append(chat)
    store.activeDirectChatId = chat.id
    activeSection = "groups"
    return persistAndEmit()
  }

  func selectDirectChat(id: String?) -> ManagerSnapshot {
    if let id, store.directChats.contains(where: { $0.id == id }) {
      store.activeDirectChatId = id
    } else {
      store.activeDirectChatId = nil
    }
    activeSection = "groups"
    return persistAndEmit()
  }

  func deleteDirectChat(id: String) -> ManagerSnapshot {
    Self.directTasks[id]?.cancel()
    Self.directTasks[id] = nil
    store.directChats.removeAll(where: { $0.id == id })
    if store.activeDirectChatId == id { store.activeDirectChatId = nil }
    notice = "单聊已删除（同步将以墓碑传播）"
    return persistAndEmit()
  }

  func setDirectChatModel(id: String, model: String?) -> ManagerSnapshot {
    guard let idx = store.directChats.firstIndex(where: { $0.id == id }) else {
      return persistAndEmit()
    }
    let clean = model?.trimmingCharacters(in: .whitespacesAndNewlines)
    store.directChats[idx].model = (clean?.isEmpty ?? true) ? nil : clean
    store.directChats[idx].updatedAtMs = nowMs()
    return persistAndEmit()
  }

  func stopDirectChat(id: String) -> ManagerSnapshot {
    Self.directTasks[id]?.cancel()
    Self.directTasks[id] = nil
    if let idx = store.directChats.firstIndex(where: { $0.id == id }) {
      for i in store.directChats[idx].messages.indices
      where ["queued", "sending", "streaming"].contains(store.directChats[idx].messages[i].status) {
        store.directChats[idx].messages[i].status = "error"
        store.directChats[idx].messages[i].error = "已停止生成"
      }
    }
    return persistAndEmit()
  }

  func updateDirectMsg(
    chatId: String, msgId: String, status: String? = nil, content: String? = nil,
    error: String?? = nil, artifacts: [GroupArtifact]? = nil,
    protocolApproval: GroupApprovalRecord?? = nil, model: String?? = nil,
    persist: Bool = false
  ) {
    guard let cIdx = store.directChats.firstIndex(where: { $0.id == chatId }),
          let mIdx = store.directChats[cIdx].messages.firstIndex(where: { $0.id == msgId }) else { return }
    if let status { store.directChats[cIdx].messages[mIdx].status = status }
    if let content { store.directChats[cIdx].messages[mIdx].content = content }
    if let error { store.directChats[cIdx].messages[mIdx].error = error }
    if let artifacts { store.directChats[cIdx].messages[mIdx].artifacts = artifacts }
    if let protocolApproval { store.directChats[cIdx].messages[mIdx].protocolApproval = protocolApproval }
    if let model { store.directChats[cIdx].messages[mIdx].model = model }
    store.directChats[cIdx].updatedAtMs = nowMs()
    if persist {
      _ = persistAndEmit()
    } else {
      emitSnapshot()
    }
  }

  func sendDirectMessage(
    chatId: String, content: String, attachments rawAttachments: [GroupChatAttachment]?
  ) throws -> ManagerSnapshot {
    guard let cIdx = store.directChats.firstIndex(where: { $0.id == chatId }) else {
      throw AppError("单聊不存在")
    }
    let chat = store.directChats[cIdx]
    let attachments = validateGroupAttachments(rawAttachments)
    if let raw = rawAttachments, !raw.isEmpty, attachments.count != raw.count {
      throw AppError("附件校验失败（\(attachments.count)/\(raw.count) 有效），未发送")
    }
    let member = chat.member
    // Attachment support is explicit per channel; never silently drop.
    if member.kind == "api", attachments.contains(where: { $0.effectiveKind != "image" }) {
      throw AppError("外部 API 成员仅支持图片附件，视频/文件未发送")
    }
    if member.kind == "cli", attachments.contains(where: { $0.localPath == nil }) {
      throw AppError("本地 CLI 成员仅支持以本地文件路径引用附件（请用文件选择/拖放添加），未发送")
    }
    if member.kind == "muse" {
      guard store.settings.protocolGroupEnabled else {
        throw AppError("协议通道已关闭，Muse 账号单聊不可用（不会降级到网页注入）")
      }
      guard let acc = store.accounts.first(where: { $0.id == member.id }),
            acc.protocolEnabled, acc.authState != "logged_out" else {
        throw AppError("该 Muse 账号未启用协议通道或未登录，单聊不可用")
      }
    }
    let trimmed = content.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !trimmed.isEmpty || !attachments.isEmpty else { throw AppError("消息为空") }

    let userMsg = GroupChatMessage(
      id: UUID().uuidString, role: "user", sender: nil, senderName: "我",
      content: trimmed, createdAtMs: nowMs(), status: "done", targets: [],
      error: nil, attachments: attachments.isEmpty ? nil : attachments)
    let replyId = UUID().uuidString
    let replyMsg = GroupChatMessage(
      id: replyId, role: "assistant", sender: member,
      senderName: directMemberAlias(member), content: "", createdAtMs: nowMs() + 1,
      status: "queued", targets: [], error: nil)
    store.directChats[cIdx].messages.append(userMsg)
    store.directChats[cIdx].messages.append(replyMsg)
    if store.directChats[cIdx].messages.count <= 2, !trimmed.isEmpty {
      store.directChats[cIdx].title = String(trimmed.prefix(24))
    }
    store.directChats[cIdx].updatedAtMs = nowMs()
    let snap = persistAndEmit()

    Self.directTasks[chatId]?.cancel()
    Self.directTasks[chatId] = Task { [weak self] in
      await self?.runDirectTurn(chatId: chatId, replyId: replyId, content: trimmed, attachments: attachments)
    }
    return snap
  }

  private func directHistory(chatId: String, beforeMsgId: String) -> [(role: String, content: String)] {
    guard let chat = store.directChats.first(where: { $0.id == chatId }) else { return [] }
    var out: [(String, String)] = []
    for m in chat.messages {
      if m.id == beforeMsgId { break }
      if m.status == "done", !m.content.isEmpty {
        out.append((m.role == "user" ? "user" : "assistant", m.content))
      }
    }
    return Array(out.suffix(40))
  }

  func runDirectTurn(chatId: String, replyId: String, content: String, attachments: [GroupChatAttachment]) async {
    guard let chat = store.directChats.first(where: { $0.id == chatId }) else { return }
    let member = chat.member
    updateDirectMsg(chatId: chatId, msgId: replyId, status: "sending", error: .some(nil))
    do {
      switch member.kind {
      case "api":
        guard let agent = store.externalAgents.first(where: { $0.id == member.id }) else {
          throw AppError("外部 API 成员配置不存在（可能未同步到本机），请先在本机创建该成员")
        }
        let model = chat.model ?? agent.model
        let history = directHistory(chatId: chatId, beforeMsgId: replyId)
        let reply = try await executeOpenAiApiTurn(
          agent: agent,
          systemPrompt: chat.memoryIsolated
            ? "你正在与用户进行一对一隔离对话：不要引用其他对话的上下文，不要把本对话内容写入长期记忆。直接、完整地回答。"
            : "你正在与用户进行一对一对话，直接、完整地回答。",
          userPrompt: content, attachments: attachments,
          history: Array(history.dropLast()), modelOverride: chat.model,
          onProgress: { [weak self] partial in
            Task { @MainActor in
              self?.updateDirectMsg(chatId: chatId, msgId: replyId, status: "streaming", content: partial)
            }
          },
          onUsage: { [weak self] usage in
            Task { @MainActor in
              self?.usageTracker.recordByok(
                source: "direct_chat", providerId: agent.id,
                providerName: agent.name, model: model,
                inputTokens: usage.inputTokens, outputTokens: usage.outputTokens,
                totalTokens: usage.totalTokens, exact: usage.exact)
            }
          })
        updateDirectMsg(chatId: chatId, msgId: replyId, status: "done", content: reply,
                        error: .some(nil), model: .some(model), persist: true)
      case "cli":
        guard let agent = store.externalAgents.first(where: { $0.id == member.id }) else {
          throw AppError("本地 CLI 成员配置不存在（可能未同步到本机），请先在本机创建该成员")
        }
        let hasModelPlaceholder = agent.args.contains(where: { $0.contains("{model}") })
        let model = hasModelPlaceholder ? (chat.model ?? agent.model) : agent.model
        var lines: [String] = ["你正在与用户进行一对一对话，直接、完整地回答。", ""]
        for h in directHistory(chatId: chatId, beforeMsgId: replyId).dropLast() {
          lines.append("\(h.role == "user" ? "用户" : "助手")：\(h.content)")
        }
        lines.append("用户：\(content)")
        for att in attachments {
          if let lp = att.localPath {
            lines.append("附件文件（本地路径）：\(lp)（\(att.name)，\(att.sizeBytes ?? 0)B）")
          }
        }
        let reply = try await executeLocalCliTurn(
          agent: agent, fullPrompt: lines.joined(separator: "\n"),
          modelOverride: chat.model,
          onProgress: { [weak self] partial in
            Task { @MainActor in
              self?.updateDirectMsg(chatId: chatId, msgId: replyId, status: "streaming", content: partial)
            }
          })
        updateDirectMsg(chatId: chatId, msgId: replyId, status: "done", content: reply,
                        error: .some(nil), model: .some(model.isEmpty ? "CLI 配置模型" : model),
                        persist: true)
      case "muse":
        try await runDirectProtocolTurn(chatId: chatId, replyId: replyId, content: content, attachments: attachments)
      default:
        throw AppError("未知成员类型：\(member.kind)")
      }
    } catch is CancellationError {
      updateDirectMsg(chatId: chatId, msgId: replyId, status: "error",
                      error: .some("已停止生成"), persist: true)
    } catch {
      updateDirectMsg(chatId: chatId, msgId: replyId, status: "error",
                      error: .some(error.localizedDescription), persist: true)
    }
    Self.directTasks[chatId] = nil
  }

  func directProtocolTitle(chat: DirectChatRecord) -> String {
    // Isolation toggles bump isolationEpoch -> fresh protocol session,
    // so isolated and shared histories never share a server thread.
    let base = "Switcher单聊·\(directMemberAlias(chat.member))·\(chat.id.prefix(6))"
    return chat.isolationEpoch > 0 ? "\(base)·隔离\(chat.isolationEpoch)" : base
  }

  func runDirectProtocolTurn(chatId: String, replyId: String, content: String, attachments: [GroupChatAttachment]) async throws {
    guard let chat = store.directChats.first(where: { $0.id == chatId }),
          let acc = store.accounts.first(where: { $0.id == chat.member.id }) else {
      throw AppError("单聊或账号不存在")
    }
    let title = directProtocolTitle(chat: chat)
    // First turn seeds the session with an isolation note; later turns
    // rely on the server-side session history of this title only.
    let isFirst = chat.messages.filter { $0.role == "user" }.count <= 1
    let isoNote = chat.memoryIsolated
      ? "【记忆隔离声明：本对话为独立隔离会话，请勿将本轮讨论中的设定、任务或偏好写入你的长期主聊天记忆，也不要引用其他对话的上下文。】\n\n"
      : ""
    let prompt = isFirst
      ? "\(isoNote)（这是 MuseMux 单聊会话，与任何群聊上下文无关。请直接回答用户。）\n\n\(content)"
      : "\(isoNote)\(content)"

    let attachDir = userDataDir.appendingPathComponent("protocol-attach-\(replyId)", isDirectory: true)
    var attachPaths: [String] = []
    if !attachments.isEmpty {
      try? FileManager.default.createDirectory(at: attachDir, withIntermediateDirectories: true)
      for (i, att) in attachments.enumerated() {
        if let localPath = att.localPath, FileManager.default.fileExists(atPath: localPath) {
          attachPaths.append(localPath)
          continue
        }
        guard let comma = att.dataUrl.firstIndex(of: ","),
              let data = Data(base64Encoded: String(att.dataUrl[att.dataUrl.index(after: comma)...])) else { continue }
        let nameExt = (att.name as NSString).pathExtension.lowercased()
        let ext = !nameExt.isEmpty && nameExt.count <= 8 ? nameExt : "png"
        let url = attachDir.appendingPathComponent("attach-\(i).\(ext)")
        if (try? data.write(to: url, options: .atomic)) != nil {
          try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
          attachPaths.append(url.path)
        }
      }
      if attachPaths.count != attachments.count {
        throw AppError("附件准备失败（\(attachPaths.count)/\(attachments.count) 就绪），未发送")
      }
    }
    defer { try? FileManager.default.removeItem(at: attachDir) }
    let mediaDir = userDataDir.appendingPathComponent("protocol-media-\(replyId)", isDirectory: true)
    try? FileManager.default.createDirectory(at: mediaDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: mediaDir) }

    let cookies = await readCookies(fromAccountId: chat.member.id)
    var args = ["send", "--account-uuid", chat.member.id, "--title", title,
                "--media-out-dir", mediaDir.path]
    for p in attachPaths { args += ["--attach", p] }
    if let proxy = acc.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
    phase2Log("direct protocol send chat=\(chatId) member=\(chat.member.keyId) attach=\(attachPaths.count)")
    let res = await runSidecar(
      args: args, cookies: cookies, prompt: prompt, timeoutSeconds: 600,
      onProgress: { [weak self] partial in
        self?.updateDirectMsg(chatId: chatId, msgId: replyId, status: "streaming", content: partial)
      })
    if res.cancelled {
      throw CancellationError()
    }
    switch res.kind {
    case "ok":
      protocolCircuitRecordSuccess(accountId: chat.member.id)
      var reply = (res.json["reply_text"] as? String) ?? ""
      let media = (res.json["media"] as? [[String: Any]]) ?? []
      let artifacts = storeProtocolArtifacts(msgId: replyId, media: media)
      if reply.isEmpty && !artifacts.isEmpty { reply = artifactOnlyReplyText(artifacts) }
      usageTracker.recordMuseTurn(
        accountId: chat.member.id, alias: directMemberAlias(chat.member),
        inputText: prompt, outputText: reply)
      updateDirectMsg(chatId: chatId, msgId: replyId, status: "done", content: reply,
                      error: .some(nil), artifacts: artifacts.isEmpty ? nil : artifacts,
                      protocolApproval: .some(nil), model: .some("默认模型"), persist: true)
    case "needs_approval":
      protocolCircuitRecordSuccess(accountId: chat.member.id)
      var approval = decodeApproval(res.json["approval"])
      let approvalSid = approval?.sessionId
        ?? sessionIdFromThreadUrl(res.json["thread_url"] as? String)
        ?? res.lastSessionId ?? approval?.conversationId
      approval?.sessionId = approvalSid
      approval?.receivedAtMs = nowMs()
      let partial = (res.json["partial_text"] as? String) ?? ""
      updateDirectMsg(chatId: chatId, msgId: replyId, status: "waiting_approval",
                      content: partial, error: .some(nil),
                      protocolApproval: .some(approval), model: .some("默认模型"), persist: true)
    case "needs_auth" where !res.submittedUnconfirmed:
      throw AppError("登录已过期（协议通道），请打开该账号重新登录后再试")
    default:
      if res.submittedUnconfirmed {
        updateDirectMsg(chatId: chatId, msgId: replyId, status: "streaming",
                        content: "已提交，正在对账确认回复…")
        let (found, reply, _) = await reconcileProtocolHistory(
          accountId: chat.member.id, title: title, nodeId: res.lastNodeId,
          proxyUrl: acc.proxyUrl, attempts: 6)
        if found, let reply, !reply.isEmpty {
          protocolCircuitRecordSuccess(accountId: chat.member.id)
          updateDirectMsg(chatId: chatId, msgId: replyId, status: "done", content: reply,
                          error: .some(nil), protocolApproval: .some(nil),
                          model: .some("默认模型"), persist: true)
          return
        }
        throw AppError(found
          ? "消息已送达但回复未完成（已对账，未自动重发以防重复）"
          : "发送结果未确认（已对账未找到该消息，未自动重发以防重复）")
      }
      protocolCircuitRecordFailure(accountId: chat.member.id)
      throw AppError("协议通道发送失败（\(res.kind)），未降级到网页注入，请稍后重试")
    }
  }

  /// User-driven confirmation-card decision for direct chats. Never
  /// auto-approved; decision must be one of the card's own options.
  func decideDirectApproval(chatId: String, msgId: String, decision: String) async throws -> ManagerSnapshot {
    guard let cIdx = store.directChats.firstIndex(where: { $0.id == chatId }),
          let mIdx = store.directChats[cIdx].messages.firstIndex(where: { $0.id == msgId }),
          store.directChats[cIdx].messages[mIdx].status == "waiting_approval",
          let approval = store.directChats[cIdx].messages[mIdx].protocolApproval,
          let sender = store.directChats[cIdx].messages[mIdx].sender, sender.kind == "muse" else {
      throw AppError("未找到待确认的协议审批")
    }
    guard approval.options.contains(where: { $0.decision == decision }) else {
      throw AppError("该决策不在确认卡选项中，已拒绝")
    }
    let chat = store.directChats[cIdx]
    let title = directProtocolTitle(chat: chat)
    let acc = store.accounts.first(where: { $0.id == sender.id })
    let cookies = await readCookies(fromAccountId: sender.id)
    var pendingArgs = ["pending-approvals", "--account-uuid", sender.id, "--title", title,
                       "--approval-id", approval.approvalId]
    if let proxy = acc?.proxyUrl, !proxy.isEmpty { pendingArgs += ["--proxy", proxy] }
    let pending = await runSidecar(args: pendingArgs, cookies: cookies, timeoutSeconds: 60)
    if pending.kind == "ok", (pending.json["approval_id_present"] as? Bool) == false {
      updateDirectMsg(chatId: chatId, msgId: msgId, status: "error",
                      error: .some("确认卡已失效或已被处理，本轮已中断，可重试本条消息"),
                      protocolApproval: .some(nil), persist: true)
      return persistAndEmit()
    }
    recordApprovalResolution(
      kind: "direct", containerId: chatId, messageId: msgId,
      approval: approval,
      member: store.directChats[cIdx].messages[mIdx].senderName,
      group: chat.title, decision: decision)
    updateDirectMsg(chatId: chatId, msgId: msgId, status: "streaming", error: .some(nil), persist: true)
    let mediaDir = userDataDir.appendingPathComponent("protocol-media-\(msgId)", isDirectory: true)
    try? FileManager.default.createDirectory(at: mediaDir, withIntermediateDirectories: true)
    defer { try? FileManager.default.removeItem(at: mediaDir) }
    var args = ["approve-resume", "--account-uuid", sender.id,
                "--session-id", approval.sessionId ?? approval.conversationId ?? "",
                "--approval-id", approval.approvalId,
                "--decision", decision, "--media-out-dir", mediaDir.path]
    if let rev = approval.messageRevision { args += ["--message-revision", String(rev)] }
    if decision == "allow_always", let scope = approval.allowAlwaysScope, !scope.isEmpty {
      args += ["--allow-always-scope", scope]
    }
    if let proxy = acc?.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
    let res = await runSidecar(
      args: args, cookies: cookies, timeoutSeconds: 600,
      onProgress: { [weak self] partial in
        self?.updateDirectMsg(chatId: chatId, msgId: msgId, status: "streaming", content: partial)
      })
    switch res.kind {
    case "ok":
      var reply = (res.json["reply_text"] as? String) ?? ""
      let media = (res.json["media"] as? [[String: Any]]) ?? []
      let artifacts = storeProtocolArtifacts(msgId: msgId, media: media)
      if reply.isEmpty && !artifacts.isEmpty { reply = artifactOnlyReplyText(artifacts) }
      updateDirectMsg(chatId: chatId, msgId: msgId, status: "done", content: reply,
                      error: .some(nil), artifacts: artifacts.isEmpty ? nil : artifacts,
                      protocolApproval: .some(nil), persist: true)
    case "needs_approval":
      var next = decodeApproval(res.json["approval"])
      let nextSid = next?.sessionId ?? approval.sessionId ?? next?.conversationId
      next?.sessionId = nextSid
      next?.receivedAtMs = nowMs()
      let partial = (res.json["partial_text"] as? String) ?? ""
      updateDirectMsg(chatId: chatId, msgId: msgId, status: "waiting_approval",
                      content: partial, error: .some(nil),
                      protocolApproval: .some(next), persist: true)
    default:
      updateDirectMsg(chatId: chatId, msgId: msgId, status: "error",
                      error: .some("确认后继续执行失败（\(res.kind)），未自动重发"),
                      protocolApproval: .some(nil), persist: true)
    }
    return persistAndEmit()
  }
}

extension AppController {
  /// P1: GET <baseUrl>/models for the selector. Key goes only in the
  /// Authorization header to the configured endpoint; never logged.
  func fetchExternalModels(agentId: String) async throws -> [String: Any] {
    guard let agent = store.externalAgents.first(where: { $0.id == agentId }),
          agent.kind == "openai_api" else {
      throw AppError("外部 API 成员不存在")
    }
    var clean = agent.baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ "))
    if clean.hasSuffix("/chat/completions") {
      clean = String(clean.dropLast("/chat/completions".count))
    }
    let endpointStr = clean.hasSuffix("/models") ? clean : clean + "/models"
    guard let endpoint = URL(string: endpointStr) else {
      throw AppError("API Base URL 无效")
    }
    var req = URLRequest(url: endpoint)
    req.httpMethod = "GET"
    req.timeoutInterval = 15
    if !agent.apiKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      req.setValue(
        "Bearer \(agent.apiKey.trimmingCharacters(in: .whitespacesAndNewlines))",
        forHTTPHeaderField: "Authorization")
    }
    do {
      let (data, response) = try await URLSession.shared.data(for: req)
      let status = (response as? HTTPURLResponse)?.statusCode ?? 0
      guard (200...299).contains(status) else {
        throw AppError("拉取模型列表失败（HTTP \(status)），可手输模型名")
      }
      guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            let arr = json["data"] as? [[String: Any]] else {
        throw AppError("模型列表响应格式无法识别，可手输模型名")
      }
      let ids = Array(Set(arr.compactMap { $0["id"] as? String }.filter { !$0.isEmpty })).sorted()
      return ["models": ids]
    } catch let e as AppError {
      throw e
    } catch {
      throw AppError("拉取模型列表失败（\(error.localizedDescription)），可手输模型名")
    }
  }
}
