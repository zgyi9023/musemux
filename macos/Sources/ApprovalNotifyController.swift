import Foundation
import WebKit

/// AppController side of approval webhook notifications: aggregates
/// waiting_approval cards across group chats, direct chats and
/// memory-backup jobs (protocol cards and DOM cards alike) for the
/// Muse accounts in the store, then notifies each enabled channel
/// once per card plus one optional timeout reminder. Independent of
/// the relay/bound-device path — no bound phone required. Sending a
/// notification never decides a card.
///
/// 1.13.9: also monitors each logged-in account's own WebView page
/// (monitorAccountPageApprovals, default on) so a confirmation card
/// on an account that is in no group/direct chat still notifies.
/// Warm/suspended views are probed in place; cold (evicted) accounts
/// are woken one at a time round-robin in a short-lived off-screen
/// view that never enters the warm pool. Account-page cards are
/// suppressed while the same account has a structured waiting card
/// (same DOM card, already notified) and surface afterwards.
extension AppController {
  func approvalNotifyPublicState() -> ApprovalNotifyPublicState {
    ApprovalNotifyPublicState(
      wecomEnabled: approvalNotifyConfig.wecomEnabled,
      wecomConfigured: !approvalNotifyConfig.wecomWebhookUrl.isEmpty,
      qqEnabled: approvalNotifyConfig.qqEnabled,
      qqConfigured: !approvalNotifyConfig.qqWebhookUrl.isEmpty,
      qqSecretConfigured: !approvalNotifyConfig.qqSecret.isEmpty,
      qqMode: approvalNotifyConfig.qqModeNormalized,
      qqBotAppIdConfigured: !approvalNotifyConfig.qqBotAppId.isEmpty,
      qqBotSecretConfigured: !approvalNotifyConfig.qqBotAppSecret.isEmpty,
      qqBotOpenIdConfigured: !approvalNotifyConfig.qqBotOpenId.isEmpty,
      qqBotConfigured: approvalNotifyConfig.qqBotConfigured,
      qqCaptureState: qqBotCaptureState,
      qqCaptureMessage: qqBotCaptureMessage,
      qqBotAddLinkConfigured: !approvalNotifyConfig.qqBotAddLink.isEmpty,
      qqBotQrImageConfigured: !approvalNotifyConfig.qqBotQrImageDataUrl.isEmpty,
      reminderMinutes: approvalNotifyConfig.reminderMinutes,
      monitorAccountPageApprovals:
        approvalNotifyConfig.monitorAccountPageApprovals,
      accountPagePendingCount: accountApprovalObservations.count,
      lastResult: approvalNotifyLastResult,
      lastResultAtMs: approvalNotifyLastResultAtMs)
  }

  func setupApprovalNotify() {
    let loaded = ApprovalNotifyStore(userDataDir: userDataDir).load()
    approvalNotifyConfig = loaded.config
    approvalNotifySent = loaded.sent
    approvalNotifyTimer?.invalidate()
    approvalNotifyTimer = Timer.scheduledTimer(withTimeInterval: 5.0, repeats: true) {
      [weak self] _ in
      Task { @MainActor in self?.tickApprovalNotify() }
    }
    // First sweep shortly after launch so a card that was already
    // waiting (and never notified) is reported once.
    Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: 2_000_000_000)
      self?.tickApprovalNotify()
    }
  }

  private func persistApprovalNotify() {
    _ = ApprovalNotifyStore(userDataDir: userDataDir).save(
      ApprovalNotifyFile(config: approvalNotifyConfig, sent: approvalNotifySent))
  }

  /// All currently-waiting confirmation cards for store accounts.
  func collectApprovalCards() -> [ApprovalCardNotice] {
    let aliases = Set(store.accounts.map(\.alias))
    let accountIds = Set(store.accounts.map(\.id))
    func isMember(_ m: GroupChatMessage) -> Bool {
      if let sender = m.sender, sender.kind == "muse", accountIds.contains(sender.id) {
        return true
      }
      return aliases.contains(m.senderName)
    }
    func summary(messages: [GroupChatMessage], index: Int) -> String {
      let m = messages[index]
      if let approval = m.protocolApproval, !approval.summary.isEmpty {
        return approval.summary
      }
      // DOM card: describe the task that led here (sanitized later).
      for j in stride(from: index - 1, through: 0, by: -1)
      where messages[j].role == "user" {
        let text = messages[j].content.trimmingCharacters(in: .whitespacesAndNewlines)
        if !text.isEmpty { return "任务：\(text)" }
      }
      return "确认卡等待处理"
    }

    func accountId(for m: GroupChatMessage) -> String {
      if let sender = m.sender, sender.kind == "muse",
         accountIds.contains(sender.id) {
        return sender.id
      }
      return store.accounts.first(where: { $0.alias == m.senderName })?.id ?? ""
    }
    var cards: [ApprovalCardNotice] = []
    for group in store.groupChats {
      for (i, m) in group.messages.enumerated()
      where m.role == "assistant" && m.status == "waiting_approval" && isMember(m) {
        cards.append(ApprovalCardNotice(
          key: "group:\(group.id):\(m.id):\(m.protocolApproval?.approvalId ?? "dom")",
          account: m.senderName, kindLabel: "群聊", container: group.name,
          summary: summary(messages: group.messages, index: i),
          sinceMs: m.protocolApproval?.receivedAtMs ?? m.createdAtMs,
          accountId: accountId(for: m), sourceKind: "group"))
      }
    }
    for chat in store.directChats {
      for (i, m) in chat.messages.enumerated()
      where m.role == "assistant" && m.status == "waiting_approval" && isMember(m) {
        cards.append(ApprovalCardNotice(
          key: "direct:\(chat.id):\(m.id):\(m.protocolApproval?.approvalId ?? "dom")",
          account: m.senderName, kindLabel: "单聊", container: chat.title,
          summary: summary(messages: chat.messages, index: i),
          sinceMs: m.protocolApproval?.receivedAtMs ?? m.createdAtMs,
          accountId: accountId(for: m), sourceKind: "direct"))
      }
    }
    for job in memoryJobs.values {
      guard let approval = job.approval, aliases.contains(job.accountAlias)
      else { continue }
      cards.append(ApprovalCardNotice(
        key: "memory:\(job.id):-:\(approval.approvalId)",
        account: job.accountAlias,
        kindLabel: job.kind == "restore" ? "记忆恢复" : "记忆备份",
        container: job.kind == "restore" ? "记忆恢复" : "记忆备份",
        summary: approval.summary.isEmpty ? "确认卡等待处理" : approval.summary,
        sinceMs: approval.receivedAtMs ?? nowMs(),
        accountId: job.accountId, sourceKind: "memory"))
    }
    // 1.13.9 account-page cards, deduped against structured cards
    // of the same account (see AccountApprovalMonitorCore).
    if approvalNotifyConfig.monitorAccountPageApprovals {
      let structuredIds = Set(cards.map(\.accountId).filter { !$0.isEmpty })
      let visible = AccountApprovalMonitorCore.visibleObservations(
        Array(accountApprovalObservations.values),
        structuredAccountIds: structuredIds)
      for obs in visible {
        cards.append(ApprovalCardNotice(
          key: obs.key, account: obs.accountAlias, kindLabel: "账号页面",
          container: obs.container, summary: obs.summary,
          sinceMs: obs.firstSeenMs,
          accountId: obs.accountId, sourceKind: "account"))
      }
    }
    return cards.sorted { $0.sinceMs < $1.sinceMs }
  }

  func tickApprovalNotify() {
    tickApprovalNotify(scheduleScan: true)
  }

  func tickApprovalNotify(scheduleScan: Bool) {
    if scheduleScan { scheduleAccountApprovalScan() }
    let cfg = approvalNotifyConfig
    let channels: [ApprovalNotifyChannel] = [
      cfg.wecomEnabled && !cfg.wecomWebhookUrl.isEmpty ? .wecom : nil,
      cfg.qqEnabled && cfg.qqReady ? .qq : nil,
    ].compactMap { $0 }

    let cards = collectApprovalCards()
    logAccountApprovalSuppression(structuredCards: cards)
    guard !channels.isEmpty else { return }
    // Prune sent marks for cards that are gone (handled/expired), so
    // the file stays small and a future identical key notifies again.
    let liveKeys = Set(cards.map(\.key))
    let beforeCount = approvalNotifySent.count
    approvalNotifySent = approvalNotifySent.filter { liveKeys.contains($0.key) }
    if approvalNotifySent.count != beforeCount { persistApprovalNotify() }

    let now = nowMs()
    var sendsThisTick = 0
    for card in cards {
      for channel in channels {
        if sendsThisTick >= 6 { return }
        let decision = ApprovalNotifyCore.decision(
          record: approvalNotifySent[card.key], channel: channel,
          nowMs: now, reminderMinutes: cfg.reminderMinutes)
        guard decision != .none else { continue }
        let flightKey = "\(channel.rawValue):\(card.key)"
        guard !approvalNotifyInFlight.contains(flightKey),
              (approvalNotifyRetryAfterMs[flightKey] ?? 0) <= now
        else { continue }
        approvalNotifyInFlight.insert(flightKey)
        sendsThisTick += 1
        let reminder = decision == .reminder
        Task { @MainActor [weak self] in
          guard let self else { return }
          let result = await ApprovalNotifySender.send(
            channel: channel, config: self.approvalNotifyConfig,
            card: card, reminder: reminder, nowMs: nowMs())
          self.approvalNotifyInFlight.remove(flightKey)
          self.approvalNotifyLastResult = result.detail
          self.approvalNotifyLastResultAtMs = nowMs()
          if result.ok {
            var rec = self.approvalNotifySent[card.key] ?? ApprovalNotifySentRecord()
            if channel == .wecom {
              if reminder { rec.wecomRemindedMs = nowMs() } else { rec.wecomFirstMs = nowMs() }
            } else {
              if reminder { rec.qqRemindedMs = nowMs() } else { rec.qqFirstMs = nowMs() }
            }
            self.approvalNotifySent[card.key] = rec
            self.persistApprovalNotify()
          } else {
            // Failed sends retry at most once a minute per card+channel.
            self.approvalNotifyRetryAfterMs[flightKey] = nowMs() + 60_000
          }
          self.emitSnapshot()
        }
      }
    }
  }

  // MARK: - 1.13.9 account-page approval monitor

  private struct AccountApprovalProbeResult {
    var pending: Bool
    var summary: String
    var options: [String]
    var source: String
    var title: String
    var host: String
    var path: String
    var readyState: String
  }

  private func scheduleAccountApprovalScan() {
    guard approvalNotifyConfig.monitorAccountPageApprovals else {
      if !accountApprovalObservations.isEmpty {
        accountApprovalObservations.removeAll()
        accountApprovalSuppressedLogged.removeAll()
        phase2Log("account-approval monitor-off cleared-observations")
        emitSnapshot()
      }
      return
    }
    // Remote self-test seeds a fake account-page card directly;
    // scanning would cold-wake fake accounts against the real site.
    guard !remoteSelfTestAutoConfirm else { return }
    guard !accountApprovalScanInFlight, !isQuitting else { return }
    Task { @MainActor [weak self] in
      await self?.scanAccountApprovals()
    }
  }

  private func logAccountApprovalSuppression(structuredCards: [ApprovalCardNotice]) {
    guard approvalNotifyConfig.monitorAccountPageApprovals else { return }
    let structuredIds = Set(
      structuredCards.filter { $0.sourceKind != "account" }
        .map(\.accountId).filter { !$0.isEmpty })
    for obs in accountApprovalObservations.values {
      if structuredIds.contains(obs.accountId) {
        if accountApprovalSuppressedLogged.insert(obs.key).inserted {
          phase2Log(
            "account-approval suppressed-duplicate account=\(obs.accountAlias) "
              + "reason=structured-card-waiting fingerprint=\(obs.fingerprint)")
        }
      } else {
        accountApprovalSuppressedLogged.remove(obs.key)
      }
    }
  }

  private func probeAccountApproval(
    _ webView: WKWebView
  ) async -> AccountApprovalProbeResult? {
    guard let raw = (try? await webView.evaluateJavaScript(
      MuseScripts.accountApprovalProbeJs)) as? String,
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(raw.utf8))) as? [String: Any]
    else { return nil }
    return AccountApprovalProbeResult(
      pending: (obj["pending"] as? Bool) ?? false,
      summary: (obj["summary"] as? String) ?? "",
      options: (obj["options"] as? [String]) ?? [],
      source: (obj["source"] as? String) ?? "none",
      title: (obj["title"] as? String) ?? "",
      host: ((obj["host"] as? String) ?? "").lowercased(),
      path: (obj["path"] as? String) ?? "",
      readyState: (obj["readyState"] as? String) ?? "")
  }

  private func isMuseHost(_ host: String) -> Bool {
    host == "muse.ai" || host.hasSuffix(".muse.ai")
      || host == "meta.com" || host.hasSuffix(".meta.com")
  }

  /// Coverage could not be established for this account right now.
  /// Logs (throttled) instead of pretending coverage; a prior
  /// observation is retained for a grace window, then cleared as
  /// stale so the phone/QQ registration cannot ghost forever.
  private func markAccountApprovalUnavailable(
    account: MuseAccountRecord, reason: String, now: Int64,
    clearAfterGrace: Bool = true
  ) -> Bool {
    if accountApprovalUnavailableSinceMs[account.id] == nil {
      accountApprovalUnavailableSinceMs[account.id] = now
    }
    let lastLogged = accountApprovalUnavailableLoggedMs[account.id] ?? 0
    if now - lastLogged >= 300_000 {
      accountApprovalUnavailableLoggedMs[account.id] = now
      phase2Log(
        "account-approval coverage-unavailable account=\(account.alias) "
          + "reason=\(reason) retained="
          + "\(accountApprovalObservations[account.id] != nil)")
    }
    if clearAfterGrace,
       let since = accountApprovalUnavailableSinceMs[account.id],
       now - since > AccountApprovalMonitorCore.unavailableGraceMs,
       accountApprovalObservations.removeValue(forKey: account.id) != nil {
      phase2Log(
        "account-approval coverage-lost-cleared account=\(account.alias) "
          + "reason=\(reason)")
      return true
    }
    return false
  }

  /// Apply one confident probe result. Returns true when the
  /// observation set changed (appeared / replaced / disappeared).
  private func applyAccountApprovalProbe(
    account: MuseAccountRecord,
    result: AccountApprovalProbeResult,
    probeSource: String,
    loadedPath: String?,
    now: Int64
  ) -> Bool {
    accountApprovalUnavailableSinceMs.removeValue(forKey: account.id)
    let existing = accountApprovalObservations[account.id]
    if result.pending {
      let summary = ApprovalNotifyCore.sanitize(result.summary, maxChars: 200)
      let title = ApprovalNotifyCore.sanitize(result.title, maxChars: 40)
      let container = (title.isEmpty || title == "Muse") ? "账号页面" : title
      let options = result.options
        .map { ApprovalNotifyCore.sanitize($0, maxChars: 60) }
        .filter { !$0.isEmpty }
      let fingerprint = AccountApprovalMonitorCore.fingerprint(
        summary: summary, options: options, container: container)
      if let existing, existing.fingerprint == fingerprint {
        var updated = existing
        updated.lastSeenMs = now
        updated.probeSource = probeSource
        if !result.path.isEmpty { updated.pagePath = result.path }
        accountApprovalObservations[account.id] = updated
        return false
      }
      if let existing {
        phase2Log(
          "account-approval card-changed account=\(account.alias) "
            + "from=\(existing.fingerprint) to=\(fingerprint)")
        accountApprovalSuppressedLogged.remove(existing.key)
      }
      accountApprovalObservations[account.id] = AccountApprovalObservation(
        accountId: account.id, accountAlias: account.alias,
        fingerprint: fingerprint,
        summary: summary.isEmpty ? "确认卡等待处理（账号页面）" : summary,
        options: options, container: container,
        firstSeenMs: now, lastSeenMs: now, probeSource: probeSource,
        pagePath: result.path)
      phase2Log(
        "account-approval appeared account=\(account.alias) "
          + "source=\(probeSource) detector=\(result.source) "
          + "fingerprint=\(fingerprint) options=\(options.count)")
      return true
    }
    // Confident negative — but only for the page actually probed.
    // If the card was seen on another page of this account and the
    // view has since navigated away (or a cold wake could only load
    // the home page), absence here does not prove the card is gone:
    // retain it and say so in the log instead of clearing/flapping.
    guard let existing else { return false }
    let probedPath = loadedPath ?? result.path
    if !existing.pagePath.isEmpty, !probedPath.isEmpty,
       existing.pagePath != probedPath {
      let lastLogged = accountApprovalUnavailableLoggedMs[account.id] ?? 0
      if now - lastLogged >= 300_000 {
        accountApprovalUnavailableLoggedMs[account.id] = now
        phase2Log(
          "account-approval coverage-limited account=\(account.alias) "
            + "reason=page-changed retained=true")
      }
      return false
    }
    accountApprovalObservations.removeValue(forKey: account.id)
    accountApprovalSuppressedLogged.remove(existing.key)
    let kind = AccountApprovalMonitorCore.disappearKind(
      firstSeenMs: existing.firstSeenMs, goneMs: now,
      autoApproveEnabled: store.settings.autoApprove)
    let kindLabel: String
    switch kind {
    case .suspectedAutoApprove:
      kindLabel = "suspected-auto-approve"
    case .rapidUnknown:
      kindLabel = "rapid-unknown"
    case .normal:
      kindLabel = "normal"
    }
    phase2Log(
      "account-approval disappeared account=\(account.alias) "
        + "kind=\(kindLabel) livedMs=\(max(0, now - existing.firstSeenMs)) "
        + "autoApprove=\(store.settings.autoApprove) "
        + "fingerprint=\(existing.fingerprint)")
    return true
  }

  private func scanAccountApprovals() async {
    guard approvalNotifyConfig.monitorAccountPageApprovals,
          !accountApprovalScanInFlight, !isQuitting else { return }
    accountApprovalScanInFlight = true
    defer { accountApprovalScanInFlight = false }
    var changed = false
    let now = nowMs()
    let accounts = store.accounts.filter { $0.authState != "logged_out" }
    let liveIds = Set(accounts.map(\.id))
    for id in Array(accountApprovalObservations.keys) where !liveIds.contains(id) {
      let alias = accountApprovalObservations[id]?.accountAlias ?? id
      accountApprovalObservations.removeValue(forKey: id)
      phase2Log(
        "account-approval cleared account=\(alias) "
          + "reason=account-removed-or-logged-out")
      changed = true
    }

    var coldCandidates: [MuseAccountRecord] = []
    for account in accounts {
      if isQuitting { break }
      guard approvalNotifyConfig.monitorAccountPageApprovals else { break }
      guard let entry = accountApprovalWarmView(account.id) else {
        coldCandidates.append(account)
        continue
      }
      if now - (accountApprovalLastProbeMs[account.id] ?? 0) < 4_000 {
        continue
      }
      accountApprovalLastProbeMs[account.id] = now
      guard entry.ready, !entry.webView.isLoading else {
        if markAccountApprovalUnavailable(
          account: account, reason: "warm-not-ready", now: now) {
          changed = true
        }
        continue
      }
      // Suspended/hidden warm view: probe in place every tick
      // (evaluateJavaScript runs while hidden; bg-suspend only
      // suppresses analytics beacons). Once a minute, briefly wake
      // it (unsuspend + focus/visibility nudge) so a card rendered
      // by throttled page timers can surface, then re-hibernate
      // through the existing policy. Never unhides, never reloads.
      let suspended = entry.bgSuspended || entry.webView.isHidden
      var probeSource = entry.bgSuspended ? "suspended" : "warm"
      let wakeDue = suspended && !entry.isForeground
        && now - (accountApprovalLastWakeMs[account.id] ?? 0)
          >= AccountApprovalMonitorCore.suspendedWakeIntervalMs
      if wakeDue {
        accountApprovalLastWakeMs[account.id] = now
        setBackgroundSuspended(entry, false)
        _ = try? await entry.webView.evaluateJavaScript(
          MuseScripts.wakeGroupWebViewJs)
        try? await Task.sleep(nanoseconds: 700_000_000)
        probeSource = "suspended-wake"
      }
      if let result = await probeAccountApproval(entry.webView) {
        if result.source == "error" {
          if markAccountApprovalUnavailable(
            account: account, reason: "probe-error", now: now) {
            changed = true
          }
        } else if !result.host.isEmpty, !isMuseHost(result.host) {
          if markAccountApprovalUnavailable(
            account: account, reason: "page-not-muse", now: now) {
            changed = true
          }
        } else if applyAccountApprovalProbe(
          account: account, result: result, probeSource: probeSource,
          loadedPath: nil, now: nowMs()) {
          changed = true
        }
      } else if markAccountApprovalUnavailable(
        account: account, reason: "probe-failed", now: now) {
        changed = true
      }
      if wakeDue, !entry.isForeground,
         store.settings.pauseBackgroundConnections,
         !accountApprovalIsBusy(account.id) {
        scheduleBackgroundHibernate(for: entry, delaySeconds: 2.0)
      }
    }

    // Cold (evicted) accounts: wake at most one per interval,
    // round-robin, accounts with a retained observation first.
    // Busy / same-proxy-conflicted accounts are skipped and logged
    // as uncovered rather than silently assumed card-free.
    let eligibleCold = coldCandidates.filter { account in
      if accountApprovalIsBusy(account.id) {
        _ = markAccountApprovalUnavailable(
          account: account, reason: "cold-busy", now: now,
          clearAfterGrace: false)
        return false
      }
      if accountApprovalHasSameProxyWarmConflict(account) {
        _ = markAccountApprovalUnavailable(
          account: account, reason: "cold-same-proxy-warm-limit", now: now,
          clearAfterGrace: false)
        return false
      }
      return true
    }.sorted {
      let a = accountApprovalObservations[$0.id] != nil
      let b = accountApprovalObservations[$1.id] != nil
      return a && !b
    }
    if let pick = AccountApprovalMonitorCore.nextColdWake(
      eligibleIds: eligibleCold.map(\.id),
      cursor: accountApprovalColdCursor,
      lastWakeMs: accountApprovalLastColdWakeMs, nowMs: now),
       let account = eligibleCold.first(where: { $0.id == pick.accountId }) {
      accountApprovalColdCursor = pick.nextCursor
      accountApprovalLastColdWakeMs = now
      if await probeColdAccountApproval(account: account) {
        changed = true
      }
    }

    if changed {
      emitSnapshot()
      // Push immediately through the existing QQ/WeCom path
      // (one-per-card + reminder + sent-mark pruning live there).
      tickApprovalNotify(scheduleScan: false)
    }
  }

  /// Periodic wake probe for one cold account in a short-lived
  /// off-screen view (never enters the warm pool, so prewarm caps
  /// and hibernation are untouched; auto-approve is not synced into
  /// this view, so probing can never click a card). Reloads the
  /// page where a card was last seen when known, else the account
  /// home page — a card that appears in a non-home thread while the
  /// account is fully cold may therefore only surface once the
  /// account is opened again; that boundary is logged, not hidden.
  private func probeColdAccountApproval(
    account: MuseAccountRecord
  ) async -> Bool {
    guard let webView = makeAccountApprovalColdProbeView(account: account)
    else {
      return markAccountApprovalUnavailable(
        account: account, reason: "cold-no-container", now: nowMs())
    }
    defer { removeAccountApprovalColdProbeView(webView) }
    let retainedPath = accountApprovalObservations[account.id]?.pagePath ?? ""
    let loadPath = (retainedPath.hasPrefix("/") && !retainedPath.hasPrefix("//"))
      ? retainedPath : "/"
    guard let url = URL(string: "https://muse.ai\(loadPath)") else {
      return markAccountApprovalUnavailable(
        account: account, reason: "cold-bad-path", now: nowMs())
    }
    phase2Log(
      "account-approval cold-wake account=\(account.alias) "
        + "target=\(loadPath == "/" ? "home" : "retained-page")")
    webView.load(URLRequest(url: url))
    var lastResult: AccountApprovalProbeResult?
    for attempt in 0..<5 {
      try? await Task.sleep(
        nanoseconds: attempt == 0 ? 2_200_000_000 : 1_300_000_000)
      if isQuitting || !approvalNotifyConfig.monitorAccountPageApprovals {
        return false
      }
      // The account may have been opened meanwhile; the warm probe
      // owns it from here.
      if accountApprovalWarmView(account.id) != nil { return false }
      guard let result = await probeAccountApproval(webView) else { continue }
      lastResult = result
      if result.pending { break }
      if attempt >= 2, result.readyState == "complete",
         isMuseHost(result.host) {
        break
      }
    }
    guard let result = lastResult else {
      return markAccountApprovalUnavailable(
        account: account, reason: "cold-probe-failed", now: nowMs())
    }
    if result.source == "error" || !isMuseHost(result.host) {
      return markAccountApprovalUnavailable(
        account: account,
        reason: result.source == "error" ? "cold-probe-error" : "cold-page-not-muse",
        now: nowMs())
    }
    return applyAccountApprovalProbe(
      account: account, result: result, probeSource: "cold-wake",
      loadedPath: loadPath, now: nowMs())
  }

  /// Settings save. Empty URL/secret fields mean "keep existing"
  /// (the UI never receives the stored values); explicit clear flags
  /// remove them. Throws a user-facing message on invalid URLs.
  func updateApprovalNotify(_ p: [String: Any]) throws {
    var cfg = approvalNotifyConfig
    if let v = p["wecomEnabled"] as? Bool { cfg.wecomEnabled = v }
    if let v = p["qqEnabled"] as? Bool { cfg.qqEnabled = v }
    if let v = (p["reminderMinutes"] as? NSNumber)?.intValue {
      cfg.reminderMinutes = ApprovalNotifyCore.clampReminder(v)
    }
    if let v = p["monitorAccountPageApprovals"] as? Bool {
      cfg.monitorAccountPageApprovals = v
    }
    if let raw = (p["wecomWebhookUrl"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      if let err = ApprovalNotifyCore.validateWebhookUrl(raw) {
        throw AppError("企业微信\(err)")
      }
      cfg.wecomWebhookUrl = raw
    }
    if let raw = (p["qqWebhookUrl"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      if let err = ApprovalNotifyCore.validateWebhookUrl(raw) {
        throw AppError("QQ \(err)")
      }
      cfg.qqWebhookUrl = raw
    }
    if let raw = p["qqSecret"] as? String, !raw.isEmpty {
      guard raw.count <= 512 else { throw AppError("QQ 密钥过长") }
      cfg.qqSecret = raw
    }
    if let raw = p["qqMode"] as? String {
      guard raw == "official" || raw == "webhook" else {
        throw AppError("QQ 通知方式不正确")
      }
      cfg.qqMode = raw
    }
    var botCredentialsChanged = false
    if let raw = (p["qqBotAppId"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      if let err = QQBotCore.validateAppId(raw) { throw AppError(err) }
      if cfg.qqBotAppId != raw { botCredentialsChanged = true }
      cfg.qqBotAppId = raw
    }
    if let raw = (p["qqBotAppSecret"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      guard raw.count <= 512 else { throw AppError("AppSecret 过长，请确认复制完整") }
      if cfg.qqBotAppSecret != raw { botCredentialsChanged = true }
      cfg.qqBotAppSecret = raw
    }
    if let raw = (p["qqBotOpenId"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      if let err = QQBotCore.validateOpenId(raw) { throw AppError(err) }
      cfg.qqBotOpenId = raw
    }
    if let raw = (p["qqBotAddLink"] as? String)?
      .trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
      if let err = QQBotCore.validateAddLink(raw) { throw AppError(err) }
      cfg.qqBotAddLink = raw
    }
    if let raw = p["qqBotQrImageDataUrl"] as? String, !raw.isEmpty {
      if let err = QQBotCore.validateQrImageDataUrl(raw) { throw AppError(err) }
      cfg.qqBotQrImageDataUrl = raw
    }
    if (p["clearQqBotAddQr"] as? Bool) == true {
      cfg.qqBotAddLink = ""
      cfg.qqBotQrImageDataUrl = ""
    }
    if (p["clearQqBot"] as? Bool) == true {
      cfg.qqBotAppId = ""
      cfg.qqBotAppSecret = ""
      cfg.qqBotOpenId = ""
      cfg.qqBotAddLink = ""
      cfg.qqBotQrImageDataUrl = ""
      botCredentialsChanged = true
      if cfg.qqModeNormalized == "official" { cfg.qqEnabled = false }
    }
    if botCredentialsChanged {
      // Stale token / capture session must not survive a credential
      // change or clear.
      stopQqBotCapture(silent: true)
      Task { await QQBotClient.shared.invalidate() }
    }
    if (p["clearWecom"] as? Bool) == true {
      cfg.wecomWebhookUrl = ""
      cfg.wecomEnabled = false
    }
    if (p["clearQq"] as? Bool) == true {
      cfg.qqWebhookUrl = ""
      cfg.qqSecret = ""
      cfg.qqEnabled = false
    }
    if (p["clearQqSecret"] as? Bool) == true { cfg.qqSecret = "" }
    let monitorWasOn = approvalNotifyConfig.monitorAccountPageApprovals
    approvalNotifyConfig = cfg
    if monitorWasOn, !cfg.monitorAccountPageApprovals {
      // Turning the monitor off drops account-page observations and
      // their sent marks; group/direct/memory cards are unaffected.
      // autoApprove is a separate setting and is never touched here.
      accountApprovalObservations.removeAll()
      accountApprovalSuppressedLogged.removeAll()
      approvalNotifySent = approvalNotifySent.filter {
        !$0.key.hasPrefix("account:")
      }
      phase2Log("account-approval monitor-off via-settings")
    }
    if !monitorWasOn, cfg.monitorAccountPageApprovals {
      accountApprovalLastProbeMs.removeAll()
      accountApprovalLastColdWakeMs = 0
      phase2Log("account-approval monitor-on via-settings")
    }
    persistApprovalNotify()
    notice = "审批通知接口已保存（地址/AppSecret 只存本机 approval-notify.json，0600，不回显）"
    // A newly configured/enabled channel should report cards that are
    // already waiting, once.
    tickApprovalNotify()
  }

  func testApprovalNotify(channelRaw: String) async throws {
    guard let channel = ApprovalNotifyChannel(rawValue: channelRaw) else {
      throw AppError("未知通知渠道")
    }
    if channel == .qq, approvalNotifyConfig.qqModeNormalized == "official" {
      if let problem = QQBotCore.configProblem(
        approvalNotifyConfig.qqBotCredentials, needOpenId: true) {
        throw AppError(problem + "；填好先点「保存通知接口」再发测试")
      }
    } else {
      let configured = channel == .wecom
        ? !approvalNotifyConfig.wecomWebhookUrl.isEmpty
        : !approvalNotifyConfig.qqWebhookUrl.isEmpty
      guard configured else {
        throw AppError("\(channel.label)还没填地址，先保存地址再发测试")
      }
    }
    let result = await ApprovalNotifySender.send(
      channel: channel, config: approvalNotifyConfig,
      card: ApprovalNotifyCore.testCard(nowMs: nowMs()),
      reminder: false, test: true, nowMs: nowMs())
    approvalNotifyLastResult = result.detail
    approvalNotifyLastResultAtMs = nowMs()
    if result.ok {
      notice = channel == .qq && approvalNotifyConfig.qqModeNormalized == "official"
        ? "QQ 官方机器人测试已发送，请到 QQ 里机器人私聊确认收到"
        : "\(channel.label)测试通知已发送，请到对应群/机器人确认收到"
    } else if channel == .qq, approvalNotifyConfig.qqModeNormalized == "official" {
      // Official-bot failures already carry the specific reason.
      notice = result.detail
    } else {
      notice = "\(result.detail)，请检查地址是否完整、机器人是否还在群里"
    }
  }

  // MARK: QQ official-bot openid capture (one-shot WebSocket gateway)

  /// Start listening on the official gateway (C2C intent) for the
  /// user messaging/adding the bot; the captured openid is saved
  /// into the 0600 config. Auto-stops after 3 minutes; cancellable
  /// via stopQqBotCapture. Uses saved credentials only.
  func startQqBotCapture() throws {
    if qqBotCaptureState == "listening" { return }
    let creds = approvalNotifyConfig.qqBotCredentials
    if let problem = QQBotCore.configProblem(creds, needOpenId: false) {
      throw AppError(problem + "；填好先点「保存通知接口」再捕获 openid")
    }
    qqBotCaptureState = "listening"
    qqBotCaptureMessage = "正在连接 QQ 官方网关…连上后请在 3 分钟内用你的 QQ 给机器人发任意一条私聊消息（先添加好友），会自动捕获 openid"
    notice = "正在捕获 QQ openid：请给机器人发一条私聊消息"
    emitSnapshot()
    qqBotCaptureTask?.cancel()
    qqBotCaptureTask = Task { @MainActor [weak self] in
      guard let self else { return }
      do {
        let openId = try await QQBotClient.shared.captureOpenId(
          appId: creds.appId, appSecret: creds.appSecret,
          timeoutSeconds: 180,
          onReady: { [weak self] in
            Task { @MainActor in
              guard let self, self.qqBotCaptureState == "listening" else { return }
              self.qqBotCaptureMessage =
                "已连上 QQ 官方网关，等待你的消息：请在 3 分钟内给机器人发任意一条私聊消息"
              self.emitSnapshot()
            }
          })
        // Credentials may have changed while listening; only save
        // when they still match the session that captured it.
        guard self.approvalNotifyConfig.qqBotAppId == creds.appId else {
          self.qqBotCaptureState = "error"
          self.qqBotCaptureMessage = "捕获期间 AppID 已变更，已丢弃这次结果，请重新捕获"
          self.emitSnapshot()
          return
        }
        self.approvalNotifyConfig.qqBotOpenId = openId
        self.persistApprovalNotify()
        self.qqBotCaptureState = "captured"
        self.qqBotCaptureMessage = "已捕获接收人 openid 并保存到本机。现在点「发送测试」，QQ 私聊收到即配置完成"
        self.notice = "已捕获 QQ 接收人 openid，请点「发送测试」确认"
      } catch is CancellationError {
        if self.qqBotCaptureState == "listening" {
          self.qqBotCaptureState = "idle"
          self.qqBotCaptureMessage = "已停止捕获"
        }
      } catch let failure as QQBotFailure {
        self.qqBotCaptureState = "error"
        self.qqBotCaptureMessage = failure.message
        self.notice = failure.message
      } catch {
        self.qqBotCaptureState = "error"
        self.qqBotCaptureMessage = "捕获失败：\(QQBotCore.networkErrorMessage(error))"
        self.notice = self.qqBotCaptureMessage
      }
      self.qqBotCaptureTask = nil
      self.emitSnapshot()
    }
  }

  func stopQqBotCapture(silent: Bool = false) {
    let wasListening = qqBotCaptureState == "listening"
    qqBotCaptureTask?.cancel()
    qqBotCaptureTask = nil
    if wasListening {
      qqBotCaptureState = "idle"
      qqBotCaptureMessage = "已停止捕获"
      if !silent { notice = "已停止捕获 QQ openid" }
    }
  }
}
