import AppKit
import Foundation

// MARK: - Memory backup service (AppController extension)
//
// Backup/restore run as jobs over the protocol channel in dedicated
// sessions ("Switcher记忆备份·<账号名>" / "Switcher记忆恢复·<账号名>"),
// reusing ProtocolChannel semantics: pre-submit failure retries once,
// submitted-unconfirmed reconciles via history-check and never blindly
// resends, approval cards suspend the job and resume only from the
// user's decision in the memory-backup page (never auto-approved).
// The passphrase lives in memory only; snapshot plaintext is never
// logged, persisted, or sent to the renderer (metadata + desensitized
// section counts only).

final class MemoryJob {
  let id: String
  let kind: String // "backup" | "restore"
  let accountId: String
  let accountAlias: String
  let title: String
  let passphrase: String
  var collector = MemoryBackupCore.PartCollector()
  var chunks: [String] = []
  var chunkIndex: Int = 0
  var backupId: String = ""
  var mode: String = "merge"
  var phase: String = "sending" // restore: sending | verifying
  var questions: [MemoryBackupCore.VerifyQuestion] = []
  var approval: GroupApprovalRecord? = nil
  var turnCount: Int = 0

  init(
    id: String, kind: String, accountId: String, accountAlias: String,
    title: String, passphrase: String
  ) {
    self.id = id; self.kind = kind; self.accountId = accountId
    self.accountAlias = accountAlias; self.title = title
    self.passphrase = passphrase
  }
}

enum MemoryTurnOutcome {
  case reply(String)
  case approval(GroupApprovalRecord)
  case failed(String)
}

enum MemoryJobStep {
  case nextPrompt(String)
  case done
  case failed(String)
}

extension AppController {
  // MARK: state for renderer

  func memoryBackupStateInfo() -> MemoryBackupStateInfo {
    MemoryBackupStateInfo(
      passphraseArmed: memoryBackupPassphraseInMemory != nil,
      runningAccountIds: Array(Set(memoryJobs.values.map(\.accountId))).sorted(),
      pendingApprovals: memoryJobs.values.compactMap { job in
        guard let approval = job.approval else { return nil }
        return MemoryBackupPendingApproval(
          jobId: job.id, accountId: job.accountId,
          accountAlias: job.accountAlias, kind: job.kind,
          approval: approval)
      }.sorted { $0.jobId < $1.jobId },
      lastRestoreResult: memoryRestoreLastResult
    )
  }

  func resolveMemoryPassphrase(_ provided: String?) throws -> String {
    if let provided, !provided.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      let pass = try MemoryBackupCore.requireBackupPassphrase(provided)
      memoryBackupPassphraseInMemory = pass
      return pass
    }
    if let armed = memoryBackupPassphraseInMemory {
      return armed
    }
    throw AppError("请先设置同步/备份口令（至少 \(SYNC_MIN_PASSPHRASE) 位，与增量同步同一口令；口令仅存内存，重启后需重新输入）")
  }

  private func setMemoryAccountStatus(
    _ accountId: String, status: String, atMs: Int64? = nil
  ) {
    guard let idx = store.accounts.firstIndex(where: { $0.id == accountId })
    else { return }
    store.accounts[idx].lastMemoryBackupStatus = status
    if let atMs { store.accounts[idx].lastMemoryBackupAtMs = atMs }
  }

  // MARK: single protocol turn (retry / reconcile / approval suspend)

  private func sendMemoryTurn(job: MemoryJob, prompt: String) async -> MemoryTurnOutcome {
    guard let acc = store.accounts.first(where: { $0.id == job.accountId }) else {
      return .failed("账号不存在")
    }
    let cookies = await readCookies(fromAccountId: job.accountId)
    job.turnCount += 1
    let checkpointId = "\(job.id)-\(job.turnCount)"
    for attempt in 1...2 {
      var args = ["send", "--account-uuid", job.accountId, "--title", job.title]
      if let proxy = acc.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
      phase2Log("memory \(job.kind) send attempt=\(attempt) account=\(job.accountId) turn=\(job.turnCount)")
      let res = await runSidecar(
        args: args, cookies: cookies, prompt: prompt, timeoutSeconds: 900,
        onCheckpoint: { [weak self] ev in
          guard let self, ev.submitted else { return }
          self.writeProtocolCheckpoint(
            msgId: checkpointId, groupId: "memory-backup",
            accountId: job.accountId, title: job.title,
            nodeId: ev.nodeId, sessionId: ev.sessionId, prompt: prompt)
        })
      phase2Log("memory \(job.kind) outcome kind=\(res.kind) exit=\(res.exitCode) account=\(job.accountId) turn=\(job.turnCount)")
      switch res.kind {
      case "ok":
        protocolCircuitRecordSuccess(accountId: job.accountId)
        deleteProtocolCheckpoint(msgId: checkpointId)
        let reply = (res.json["reply_text"] as? String) ?? ""
        usageTracker.recordMuseTurn(
          accountId: job.accountId, alias: job.accountAlias,
          inputText: prompt, outputText: reply)
        return .reply(reply)
      case "needs_approval":
        protocolCircuitRecordSuccess(accountId: job.accountId)
        deleteProtocolCheckpoint(msgId: checkpointId)
        guard var approval = decodeApproval(res.json["approval"]) else {
          return .failed("账号需要确认，但确认卡解析失败，已挂起中断（未自动批准）")
        }
        approval.sessionId = sessionIdFromThreadUrl(res.json["thread_url"] as? String)
          ?? res.lastSessionId ?? approval.conversationId
        approval.receivedAtMs = nowMs()
        return .approval(approval)
      case "needs_auth" where !res.submittedUnconfirmed:
        deleteProtocolCheckpoint(msgId: checkpointId)
        return .failed("登录已过期（协议通道），请打开该账号重新登录后再试")
      default:
        if res.submittedUnconfirmed {
          // Submitted but unconfirmed: reconcile, never blind-resend.
          let (found, reply, _) = await reconcileProtocolHistory(
            accountId: job.accountId, title: job.title,
            nodeId: res.lastNodeId, proxyUrl: acc.proxyUrl, attempts: 6)
          if found, let reply, !reply.isEmpty {
            protocolCircuitRecordSuccess(accountId: job.accountId)
            deleteProtocolCheckpoint(msgId: checkpointId)
            usageTracker.recordMuseTurn(
              accountId: job.accountId, alias: job.accountAlias,
              inputText: prompt, outputText: reply)
            return .reply(reply)
          }
          return .failed(found
            ? "消息已送达但回复未完成（已对账，未自动重发以防重复），请稍后重试"
            : "发送结果未确认（已对账未找到该消息，未自动重发以防重复），请前往该账号页确认后再重试")
        }
        protocolCircuitRecordFailure(accountId: job.accountId)
        deleteProtocolCheckpoint(msgId: checkpointId)
        if attempt == 1 { continue }
        return .failed("协议通道发送失败（发送前失败已重试一次），请检查登录状态与网络后重试")
      }
    }
    return .failed("协议通道发送失败")
  }

  // MARK: job loop

  private func runMemoryJob(job: MemoryJob, firstPrompt: String) async {
    var prompt: String? = firstPrompt
    while let current = prompt {
      if job.turnCount > 80 {
        finishMemoryJob(job, error: "轮次过多，已中止（未保存任何残缺快照）")
        return
      }
      switch await sendMemoryTurn(job: job, prompt: current) {
      case .reply(let reply):
        switch handleMemoryReply(job: job, reply: reply) {
        case .nextPrompt(let next): prompt = next
        case .done: return
        case .failed(let message):
          finishMemoryJob(job, error: message)
          return
        }
      case .approval(let approval):
        job.approval = approval
        if job.kind == "backup" {
          setMemoryAccountStatus(job.accountId, status: "waiting_approval")
        }
        notice = "「\(job.accountAlias)」记忆\(job.kind == "backup" ? "备份" : "恢复")已挂起：请在记忆备份页的确认卡上选择（不会自动批准）"
        _ = persistAndEmit()
        return
      case .failed(let message):
        finishMemoryJob(job, error: message)
        return
      }
    }
  }

  private func resumeMemoryJob(job: MemoryJob, reply: String) async {
    switch handleMemoryReply(job: job, reply: reply) {
    case .nextPrompt(let next):
      await runMemoryJob(job: job, firstPrompt: next)
    case .done:
      return
    case .failed(let message):
      finishMemoryJob(job, error: message)
    }
  }

  private func handleMemoryReply(job: MemoryJob, reply: String) -> MemoryJobStep {
    if job.kind == "backup" {
      do {
        switch try job.collector.add(reply: reply) {
        case .incomplete(let next, let total):
          setMemoryAccountStatus(job.accountId, status: "running")
          _ = persistAndEmit()
          return .nextPrompt(MemoryBackupCore.continuePrompt(nextPart: next, total: total))
        case .complete(let text):
          let snapshot = try MemoryBackupCore.parseSnapshot(text)
          store.syncState = SyncEngine.ensureDeviceId(store.syncState)
          let record = try MemoryBackupCore.makeRecord(
            snapshot: snapshot, accountId: job.accountId,
            accountAlias: job.accountAlias,
            deviceId: store.syncState.deviceId,
            passphrase: job.passphrase, nowMs: nowMs())
          store.memoryBackups.insert(record, at: 0)
          let pruned = MemoryBackupCore.prune(
            store.memoryBackups, keep: store.settings.memoryBackupKeep)
          store.memoryBackups = pruned.kept
          memoryJobs.removeValue(forKey: job.id)
          setMemoryAccountStatus(job.accountId, status: "ok", atMs: record.createdAtMs)
          notice = "「\(job.accountAlias)」记忆备份完成：\(record.sectionCount) 段有内容，\(record.sizeBytes) 字节（加密保存，同步时随增量同步上传）"
          _ = persistAndEmit()
          phase2Log("memory backup done account=\(job.accountId) sections=\(record.sectionCount) bytes=\(record.sizeBytes) pruned=\(pruned.removed.count)")
          scheduleMemoryTickSoon()
          return .done
        }
      } catch {
        return .failed((error as? AppError)?.message ?? error.localizedDescription)
      }
    }
    // restore
    if job.phase == "verifying" {
      let scored = MemoryBackupCore.scoreVerify(answer: reply, questions: job.questions)
      let verdictText = scored.verdict == "success" ? "成功"
        : scored.verdict == "partial" ? "部分成功" : "失败"
      memoryRestoreLastResult = MemoryRestoreResultInfo(
        backupId: job.backupId, targetAccountId: job.accountId,
        targetAlias: job.accountAlias, mode: job.mode,
        verdict: scored.verdict,
        detail: "抽查 \(scored.total) 题答对 \(scored.passed) 题，判定\(verdictText)",
        atMs: nowMs())
      memoryJobs.removeValue(forKey: job.id)
      notice = "「\(job.accountAlias)」记忆恢复抽查判定：\(verdictText)（\(scored.passed)/\(scored.total)）"
      _ = persistAndEmit()
      phase2Log("memory restore verify account=\(job.accountId) passed=\(scored.passed)/\(scored.total) verdict=\(scored.verdict)")
      scheduleMemoryTickSoon()
      return .done
    }
    if job.chunkIndex + 1 < job.chunks.count {
      job.chunkIndex += 1
      _ = persistAndEmit()
      return .nextPrompt(job.chunks[job.chunkIndex])
    }
    // Final chunk reply must confirm the write.
    guard reply.contains("<<<RESTORE-DONE") else {
      memoryRestoreLastResult = MemoryRestoreResultInfo(
        backupId: job.backupId, targetAccountId: job.accountId,
        targetAlias: job.accountAlias, mode: job.mode, verdict: "failed",
        detail: "账号未确认写入完成（无 RESTORE-DONE 标记），判定失败；请到该账号会话核对",
        atMs: nowMs())
      return .failed("账号未确认恢复写入完成（无 RESTORE-DONE 标记），已判定失败，未自动重发")
    }
    if job.questions.isEmpty {
      memoryRestoreLastResult = MemoryRestoreResultInfo(
        backupId: job.backupId, targetAccountId: job.accountId,
        targetAlias: job.accountAlias, mode: job.mode, verdict: "partial",
        detail: "账号已确认写入，但快照 MEMORY/USER 段无可抽查事实，判定部分成功（无法抽查）",
        atMs: nowMs())
      memoryJobs.removeValue(forKey: job.id)
      notice = "「\(job.accountAlias)」记忆恢复已确认写入（无可抽查事实，判定部分成功）"
      _ = persistAndEmit()
      scheduleMemoryTickSoon()
      return .done
    }
    job.phase = "verifying"
    _ = persistAndEmit()
    return .nextPrompt(MemoryBackupCore.verifyPrompt(questions: job.questions))
  }

  private func finishMemoryJob(_ job: MemoryJob, error: String) {
    memoryJobs.removeValue(forKey: job.id)
    if job.kind == "backup" {
      setMemoryAccountStatus(job.accountId, status: "error:\(error)")
      memoryBackupLastAttemptMs[job.accountId] = nowMs()
    } else if memoryRestoreLastResult?.backupId != job.backupId
      || (memoryRestoreLastResult?.atMs ?? 0) < nowMs() - 1000 {
      memoryRestoreLastResult = MemoryRestoreResultInfo(
        backupId: job.backupId, targetAccountId: job.accountId,
        targetAlias: job.accountAlias, mode: job.mode, verdict: "failed",
        detail: error, atMs: nowMs())
    }
    notice = "「\(job.accountAlias)」记忆\(job.kind == "backup" ? "备份" : "恢复")失败：\(error)"
    _ = persistAndEmit()
    phase2Log("memory \(job.kind) failed account=\(job.accountId)")
    scheduleMemoryTickSoon()
  }

  private func scheduleMemoryTickSoon() {
    Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: 2_000_000_000)
      self?.tickMemoryBackupScheduler()
    }
  }

  // MARK: start backup / restore

  private func validateMemoryAccount(_ accountId: String) throws -> MuseAccountRecord {
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else {
      throw AppError("账号不存在")
    }
    guard acc.protocolEnabled else {
      throw AppError("该账号已关闭协议通道，记忆备份需要协议通道，请先在账号设置中开启")
    }
    guard acc.authState != "logged_out" else {
      throw AppError("该账号登录已过期，请先重新登录")
    }
    guard !memoryJobs.values.contains(where: { $0.accountId == accountId }) else {
      throw AppError("该账号已有记忆备份/恢复任务进行中（同账号串行）")
    }
    guard memoryJobs.count < MEMORY_BACKUP_GLOBAL_CONCURRENCY else {
      throw AppError("记忆备份并发已满（上限 \(MEMORY_BACKUP_GLOBAL_CONCURRENCY)），请稍候")
    }
    return acc
  }

  @discardableResult
  func startMemoryBackup(accountId: String, passphrase: String?) throws -> ManagerSnapshot {
    let pass = try resolveMemoryPassphrase(passphrase)
    let acc = try validateMemoryAccount(accountId)
    let job = MemoryJob(
      id: "mb-\(UUID().uuidString.lowercased().prefix(8))", kind: "backup",
      accountId: acc.id, accountAlias: acc.alias,
      title: "Switcher记忆备份·\(acc.alias)", passphrase: pass)
    memoryJobs[job.id] = job
    setMemoryAccountStatus(acc.id, status: "running")
    notice = "正在备份「\(acc.alias)」的记忆（消耗该账号额度）…"
    let snap = persistAndEmit()
    Task { @MainActor [weak self] in
      guard let self else { return }
      await self.runMemoryJob(
        job: job,
        firstPrompt: MemoryBackupCore.backupPrompt(accountAlias: acc.alias))
    }
    return snap
  }

  @discardableResult
  func startMemoryRestore(
    backupId: String, targetAccountId: String, mode: String, passphrase: String?
  ) throws -> ManagerSnapshot {
    guard mode == "merge" || mode == "overwrite" else {
      throw AppError("恢复模式无效（merge/overwrite）")
    }
    guard let record = store.memoryBackups.first(where: { $0.id == backupId }) else {
      throw AppError("备份版本不存在（可能已被修剪或删除）")
    }
    let pass = try resolveMemoryPassphrase(passphrase)
    let acc = try validateMemoryAccount(targetAccountId)
    // Decrypt + integrity-check before sending anything.
    let snapshot = try MemoryBackupCore.decryptSnapshot(record: record, passphrase: pass)
    let job = MemoryJob(
      id: "mr-\(UUID().uuidString.lowercased().prefix(8))", kind: "restore",
      accountId: acc.id, accountAlias: acc.alias,
      title: "Switcher记忆恢复·\(acc.alias)", passphrase: pass)
    job.backupId = backupId
    job.mode = mode
    job.chunks = MemoryBackupCore.restoreChunks(
      snapshot: snapshot, backupId: backupId, mode: mode)
    job.questions = MemoryBackupCore.verifyQuestions(snapshot: snapshot)
    memoryJobs[job.id] = job
    notice = "正在把备份恢复到「\(acc.alias)」（\(mode == "overwrite" ? "覆盖" : "合并")模式，\(job.chunks.count) 片，消耗该账号额度）…"
    let snap = persistAndEmit()
    let first = job.chunks.first ?? ""
    Task { @MainActor [weak self] in
      guard let self else { return }
      await self.runMemoryJob(job: job, firstPrompt: first)
    }
    return snap
  }

  // MARK: approval decision (user-driven, resumes the parked job)

  func decideMemoryApproval(jobId: String, decision: String) async throws -> ManagerSnapshot {
    guard let job = memoryJobs[jobId], let approval = job.approval else {
      throw AppError("未找到待确认的记忆备份/恢复任务")
    }
    guard approval.options.contains(where: { $0.decision == decision }) else {
      throw AppError("该决策不在确认卡选项中，已拒绝")
    }
    guard let acc = store.accounts.first(where: { $0.id == job.accountId }) else {
      throw AppError("账号不存在")
    }
    // Claim the card before the long resume so a second decision
    // (Mac click vs phone) cannot double-resume the same approval.
    job.approval = nil
    let cookies = await readCookies(fromAccountId: job.accountId)
    var pendingArgs = ["pending-approvals", "--account-uuid", job.accountId,
                       "--title", job.title, "--approval-id", approval.approvalId]
    if let proxy = acc.proxyUrl, !proxy.isEmpty { pendingArgs += ["--proxy", proxy] }
    let pending = await runSidecar(args: pendingArgs, cookies: cookies, timeoutSeconds: 60)
    if pending.kind == "ok", (pending.json["approval_id_present"] as? Bool) == false {
      job.approval = nil
      finishMemoryJob(job, error: "确认卡已失效或已被处理，本轮已中断，可重新发起")
      return makeSnapshot()
    }
    recordApprovalResolution(
      kind: "memory", containerId: jobId, messageId: "-",
      approval: approval, member: job.accountAlias,
      group: job.kind == "restore" ? "记忆恢复" : "记忆备份",
      decision: decision)
    let sessionId = approval.sessionId ?? approval.conversationId ?? ""
    var args = ["approve-resume", "--account-uuid", job.accountId,
                "--session-id", sessionId, "--approval-id", approval.approvalId,
                "--decision", decision]
    if let rev = approval.messageRevision { args += ["--message-revision", String(rev)] }
    if decision == "allow_always", let scope = approval.allowAlwaysScope, !scope.isEmpty {
      args += ["--allow-always-scope", scope]
    }
    if let proxy = acc.proxyUrl, !proxy.isEmpty { args += ["--proxy", proxy] }
    phase2Log("memory approve-resume job=\(job.id) account=\(job.accountId) decision=\(decision)")
    let res = await runSidecar(args: args, cookies: cookies, timeoutSeconds: 900)
    phase2Log("memory approve-resume outcome kind=\(res.kind) job=\(job.id)")
    switch res.kind {
    case "ok":
      job.approval = nil
      if job.kind == "backup" { setMemoryAccountStatus(job.accountId, status: "running") }
      _ = persistAndEmit()
      let reply = (res.json["reply_text"] as? String) ?? ""
      usageTracker.recordMuseTurn(
        accountId: job.accountId, alias: job.accountAlias,
        inputText: "", outputText: reply)
      Task { @MainActor [weak self] in
        guard let self else { return }
        await self.resumeMemoryJob(job: job, reply: reply)
      }
    case "needs_approval":
      guard var next = decodeApproval(res.json["approval"]) else {
        job.approval = nil
        finishMemoryJob(job, error: "新的确认卡解析失败，已中断（未自动批准）")
        return makeSnapshot()
      }
      next.sessionId = sessionIdFromThreadUrl(res.json["thread_url"] as? String) ?? sessionId
      next.receivedAtMs = nowMs()
      job.approval = next
      _ = persistAndEmit()
    case "needs_auth":
      job.approval = nil
      finishMemoryJob(job, error: "登录已过期（协议通道），请重新登录后重试")
    default:
      job.approval = nil
      finishMemoryJob(job, error: "审批恢复失败（未自动重发），可重新发起")
    }
    return makeSnapshot()
  }

  // MARK: scheduler

  func restartMemoryBackupTimer() {
    memoryBackupTimer?.invalidate()
    memoryBackupTimer = nil
    guard MemoryBackupCore.intervalMs(store.settings.memoryBackupInterval) != nil
    else { return }
    memoryBackupTimer = Timer.scheduledTimer(withTimeInterval: 300.0, repeats: true) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, !self.isQuitting else { return }
        self.tickMemoryBackupScheduler()
      }
    }
  }

  /// Startup catch-up + periodic tick. Without an in-memory passphrase
  /// due accounts are marked waiting_passphrase instead of running
  /// (passphrase is never persisted). Failed accounts cool down 1h
  /// before the scheduler retries them (manual backup bypasses this).
  func tickMemoryBackupScheduler() {
    guard MemoryBackupCore.intervalMs(store.settings.memoryBackupInterval) != nil
    else { return }
    let now = nowMs()
    var changed = false
    for acc in store.accounts {
      let due = MemoryBackupCore.isDue(
        enabled: acc.memoryBackupEnabled,
        interval: store.settings.memoryBackupInterval,
        lastBackupAtMs: acc.lastMemoryBackupAtMs, nowMs: now)
      guard due else { continue }
      if memoryJobs.values.contains(where: { $0.accountId == acc.id }) { continue }
      if memoryBackupPassphraseInMemory == nil {
        if acc.lastMemoryBackupStatus != "waiting_passphrase" {
          setMemoryAccountStatus(acc.id, status: "waiting_passphrase")
          changed = true
        }
        continue
      }
      if let lastAttempt = memoryBackupLastAttemptMs[acc.id],
         now - lastAttempt < 3600_000 { continue }
      if acc.authState == "logged_out" || !acc.protocolEnabled { continue }
      if memoryJobs.count >= MEMORY_BACKUP_GLOBAL_CONCURRENCY { break }
      do {
        _ = try startMemoryBackup(accountId: acc.id, passphrase: nil)
      } catch {
        phase2Log("memory scheduler skip account=\(acc.id)")
      }
    }
    if changed { _ = persistAndEmit() }
  }

  // MARK: version management (delete / preview / export)

  func deleteMemoryBackup(backupId: String) throws -> ManagerSnapshot {
    guard store.memoryBackups.contains(where: { $0.id == backupId }) else {
      throw AppError("备份版本不存在")
    }
    store.memoryBackups.removeAll { $0.id == backupId }
    notice = "已删除该记忆备份版本（下次增量同步时同步删除到其他设备）"
    return persistAndEmit()
  }

  /// Desensitized preview: section names + character counts only.
  func previewMemoryBackup(backupId: String, passphrase: String?) throws -> [String: Any] {
    guard let record = store.memoryBackups.first(where: { $0.id == backupId }) else {
      throw AppError("备份版本不存在")
    }
    let pass = try resolveMemoryPassphrase(passphrase)
    let snapshot = try MemoryBackupCore.decryptSnapshot(record: record, passphrase: pass)
    return [
      "backupId": backupId,
      "sha256": record.sha256,
      "sections": snapshot.previewCounts.map {
        ["name": $0.name, "charCount": $0.charCount] as [String: Any]
      },
    ]
  }

  func exportMemoryBackup(backupId: String, passphrase: String?) throws -> [String: Any] {
    guard let record = store.memoryBackups.first(where: { $0.id == backupId }) else {
      throw AppError("备份版本不存在")
    }
    let pass = try resolveMemoryPassphrase(passphrase)
    let snapshot = try MemoryBackupCore.decryptSnapshot(record: record, passphrase: pass)
    let panel = NSSavePanel()
    let safeAlias = record.accountAlias
      .components(separatedBy: CharacterSet(charactersIn: "/\\:*?\"<>|"))
      .joined(separator: "-")
    panel.nameFieldStringValue = "memory-backup-\(safeAlias)-\(record.createdAtMs).txt"
    if panel.runModal() == .OK, let url = panel.url {
      try Data(snapshot.canonicalText.utf8).write(to: url, options: .atomic)
      try? FileManager.default.setAttributes(
        [.posixPermissions: 0o600], ofItemAtPath: url.path)
      notice = "已导出记忆快照明文到所选文件（请妥善保管，含账号记忆原文）"
      emitSnapshot()
      return ["savedPath": url.path]
    }
    return ["savedPath": NSNull()]
  }
}
