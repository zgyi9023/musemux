import CryptoKit
import Foundation

/// Approval-card notifications (1.13.0 webhooks; 1.13.2 QQ official
/// bot): WeCom group robot + QQ (official bot C2C, or the legacy
/// generic webhook — one QQ transport at a time, both configs kept).
/// Config (webhook URLs / secrets / AppSecret) lives ONLY in
/// `approval-notify.json` inside the app data dir (0600) — never in the
/// synced store, never in the renderer snapshot (masked state only),
/// never in logs. Summaries are desensitized before sending: URLs and
/// long token-like strings are stripped and the text is truncated.
/// Notifications only inform; they can never approve a card.

struct ApprovalNotifyConfig: Codable, Equatable {
  var wecomEnabled: Bool = false
  var wecomWebhookUrl: String = ""
  var qqEnabled: Bool = false
  var qqWebhookUrl: String = ""
  var qqSecret: String = ""
  /// QQ transport: "official" (QQ official bot, 1.13.2) or
  /// "webhook" (legacy generic webhook). Default webhook so an
  /// existing 1.13.0/1.13.1 config keeps its exact behaviour.
  var qqMode: String = "webhook"
  var qqBotAppId: String = ""
  var qqBotAppSecret: String = ""
  var qqBotOpenId: String = ""
  /// Bot add/home link for the local QR (pasted from the open
  /// platform) and/or an imported QR image data URL. Local 0600
  /// file only; snapshot carries configured-flags, the renderer
  /// fetches the values on demand to draw the QR.
  var qqBotAddLink: String = ""
  var qqBotQrImageDataUrl: String = ""

  var qqModeNormalized: String { qqMode == "official" ? "official" : "webhook" }
  var qqBotCredentials: QQBotCredentials {
    QQBotCredentials(appId: qqBotAppId, appSecret: qqBotAppSecret, openId: qqBotOpenId)
  }
  var qqBotConfigured: Bool {
    QQBotCore.configProblem(qqBotCredentials, needOpenId: true) == nil
  }
  /// Whether the selected QQ transport can actually send.
  var qqReady: Bool {
    qqModeNormalized == "official" ? qqBotConfigured : !qqWebhookUrl.isEmpty
  }
  /// Re-remind once after this many minutes unhandled; 0 = off.
  var reminderMinutes: Int = 10
  /// 1.13.9: also monitor each logged-in account's own WebView page
  /// for confirmation cards that never enter a group/direct chat
  /// (e.g. an account used only on its own page). Default ON,
  /// including for pre-1.13.9 config files that lack the field;
  /// turning it off restores the group/direct/memory-only scan.
  /// This never changes the separate autoApprove setting.
  var monitorAccountPageApprovals: Bool = true

  enum CodingKeys: String, CodingKey {
    case wecomEnabled, wecomWebhookUrl, qqEnabled, qqWebhookUrl, qqSecret
    case qqMode, qqBotAppId, qqBotAppSecret, qqBotOpenId
    case qqBotAddLink, qqBotQrImageDataUrl
    case reminderMinutes, monitorAccountPageApprovals
  }

  init() {}

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    wecomEnabled = try c.decodeIfPresent(Bool.self, forKey: .wecomEnabled) ?? false
    wecomWebhookUrl = (try c.decodeIfPresent(String.self, forKey: .wecomWebhookUrl) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    qqEnabled = try c.decodeIfPresent(Bool.self, forKey: .qqEnabled) ?? false
    qqWebhookUrl = (try c.decodeIfPresent(String.self, forKey: .qqWebhookUrl) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    qqSecret = try c.decodeIfPresent(String.self, forKey: .qqSecret) ?? ""
    qqMode = (try c.decodeIfPresent(String.self, forKey: .qqMode)) == "official"
      ? "official" : "webhook"
    qqBotAppId = (try c.decodeIfPresent(String.self, forKey: .qqBotAppId) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    qqBotAppSecret = try c.decodeIfPresent(String.self, forKey: .qqBotAppSecret) ?? ""
    qqBotOpenId = (try c.decodeIfPresent(String.self, forKey: .qqBotOpenId) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    qqBotAddLink = (try c.decodeIfPresent(String.self, forKey: .qqBotAddLink) ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    qqBotQrImageDataUrl = try c.decodeIfPresent(
      String.self, forKey: .qqBotQrImageDataUrl) ?? ""
    reminderMinutes = ApprovalNotifyCore.clampReminder(
      try c.decodeIfPresent(Int.self, forKey: .reminderMinutes) ?? 10)
    monitorAccountPageApprovals = try c.decodeIfPresent(
      Bool.self, forKey: .monitorAccountPageApprovals) ?? true
  }
}

/// Masked state for the renderer snapshot: configured-or-not only.
struct ApprovalNotifyPublicState: Codable, Equatable {
  var wecomEnabled: Bool
  var wecomConfigured: Bool
  var qqEnabled: Bool
  var qqConfigured: Bool
  var qqSecretConfigured: Bool
  /// "official" | "webhook" — which QQ transport is selected.
  var qqMode: String
  var qqBotAppIdConfigured: Bool
  var qqBotSecretConfigured: Bool
  var qqBotOpenIdConfigured: Bool
  var qqBotConfigured: Bool
  /// idle | listening | captured | error (openid capture session).
  var qqCaptureState: String
  var qqCaptureMessage: String?
  var qqBotAddLinkConfigured: Bool
  var qqBotQrImageConfigured: Bool
  var reminderMinutes: Int
  /// 1.13.9 account-page monitor switch + live pending count.
  var monitorAccountPageApprovals: Bool
  var accountPagePendingCount: Int
  var lastResult: String?
  var lastResultAtMs: Int64?

  static func empty() -> ApprovalNotifyPublicState {
    ApprovalNotifyPublicState(
      wecomEnabled: false, wecomConfigured: false,
      qqEnabled: false, qqConfigured: false, qqSecretConfigured: false,
      qqMode: "webhook", qqBotAppIdConfigured: false,
      qqBotSecretConfigured: false, qqBotOpenIdConfigured: false,
      qqBotConfigured: false, qqCaptureState: "idle", qqCaptureMessage: nil,
      qqBotAddLinkConfigured: false, qqBotQrImageConfigured: false,
      reminderMinutes: 10, monitorAccountPageApprovals: true,
      accountPagePendingCount: 0, lastResult: nil, lastResultAtMs: nil)
  }
}

struct ApprovalCardNotice: Equatable {
  var key: String
  var account: String
  var kindLabel: String
  var container: String
  var summary: String
  var sinceMs: Int64
  /// Owning account id (dedupe vs account-page cards); "" if unknown.
  var accountId: String = ""
  /// group | direct | memory | account ("" for legacy/test cards).
  var sourceKind: String = ""
}

/// One pending confirmation card observed on an account's own page
/// (1.13.9). DOM cards carry no protocol approvalId, so identity is
/// account + a hash fingerprint of the sanitized summary/options.
/// Memory-only: never persisted, never decides anything.
struct AccountApprovalObservation: Equatable {
  var accountId: String
  var accountAlias: String
  var fingerprint: String
  var summary: String
  var options: [String]
  var container: String
  var firstSeenMs: Int64
  var lastSeenMs: Int64
  /// warm | suspended | cold-wake — how the card was observed.
  var probeSource: String
  /// Page path where the card was seen (memory only, never logged
  /// or notified): a cold wake reloads this exact page to confirm
  /// disappearance instead of guessing from the account home page.
  var pagePath: String = ""
  var key: String { "account:\(accountId):\(fingerprint)" }
  var cardId: String { "account:\(accountId):-:\(fingerprint)" }
}

/// Pure account-page monitor logic (unit-tested standalone).
enum AccountApprovalMonitorCore {
  /// A card that vanishes within this window while autoApprove is on
  /// is logged as suspected auto-approval (not proof: a fast manual
  /// decision looks the same from outside).
  static let rapidDisappearMs: Int64 = 25_000
  /// Unprobeable views keep their last observation this long before
  /// it is cleared as stale coverage loss (avoids push flapping).
  static let unavailableGraceMs: Int64 = 120_000
  /// Cold (evicted) accounts are woken one at a time, at most this
  /// often, round-robin — never all at once, never into the warm pool.
  static let coldWakeIntervalMs: Int64 = 60_000
  /// Suspended warm views get a wake nudge at most this often.
  static let suspendedWakeIntervalMs: Int64 = 60_000

  static func normalize(_ raw: String) -> String {
    ApprovalNotifyCore.sanitize(raw, maxChars: 400).lowercased()
  }

  /// Stable card identity without storing raw page text in keys/logs.
  static func fingerprint(summary: String, options: [String], container: String) -> String {
    let material = [
      normalize(summary),
      options.map { normalize($0) }.joined(separator: "|"),
      normalize(container),
    ].joined(separator: "\n")
    if material.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      return "pending"
    }
    let digest = SHA256.hash(data: Data(material.utf8))
    return digest.prefix(8).map { String(format: "%02x", $0) }.joined()
  }

  /// Dedupe: an account-page card is suppressed while the same
  /// account already has a structured waiting card (group/direct/
  /// memory) — the DOM card on its page is then the same card the
  /// structured path already notified. It surfaces (with its
  /// original firstSeen) once the structured card resolves.
  static func visibleObservations(
    _ observations: [AccountApprovalObservation],
    structuredAccountIds: Set<String>
  ) -> [AccountApprovalObservation] {
    observations.filter { !structuredAccountIds.contains($0.accountId) }
  }

  enum DisappearKind: Equatable {
    case suspectedAutoApprove
    case rapidUnknown
    case normal
  }

  static func disappearKind(
    firstSeenMs: Int64, goneMs: Int64, autoApproveEnabled: Bool
  ) -> DisappearKind {
    let lived = max(0, goneMs - firstSeenMs)
    guard lived <= rapidDisappearMs else { return .normal }
    return autoApproveEnabled ? .suspectedAutoApprove : .rapidUnknown
  }

  /// Round-robin cold-wake pick: the eligible account after the
  /// cursor, or nil when the interval has not elapsed / none eligible.
  static func nextColdWake(
    eligibleIds: [String], cursor: Int, lastWakeMs: Int64, nowMs: Int64
  ) -> (accountId: String, nextCursor: Int)? {
    guard !eligibleIds.isEmpty else { return nil }
    guard lastWakeMs == 0 || nowMs - lastWakeMs >= coldWakeIntervalMs
    else { return nil }
    let idx = ((cursor % eligibleIds.count) + eligibleIds.count) % eligibleIds.count
    return (eligibleIds[idx], idx + 1)
  }

  static func isDestructiveOption(_ label: String) -> Bool {
    let t = label.lowercased()
    return t.contains("拒绝") || t.contains("不允许") || t.contains("取消")
      || t.contains("deny") || t.contains("decline") || t.contains("reject")
      || t.contains("cancel")
  }
}

struct ApprovalNotifySentRecord: Codable, Equatable {
  var wecomFirstMs: Int64?
  var wecomRemindedMs: Int64?
  var qqFirstMs: Int64?
  var qqRemindedMs: Int64?
}

struct ApprovalNotifyFile: Codable {
  var config: ApprovalNotifyConfig = ApprovalNotifyConfig()
  var sent: [String: ApprovalNotifySentRecord] = [:]
}

enum ApprovalNotifyChannel: String {
  case wecom
  case qq
  var label: String { self == .wecom ? "企业微信" : "QQ" }
}

enum ApprovalNotifyDecision: Equatable {
  case none
  case first
  case reminder
}

enum ApprovalNotifyCore {
  static func clampReminder(_ v: Int) -> Int {
    [0, 5, 10, 30, 60].contains(v) ? v : max(0, min(1440, v))
  }

  /// HTTPS anywhere; plain HTTP only to loopback (local mock / forwarder
  /// on this Mac). Embedded userinfo credentials are rejected so a
  /// pasted URL cannot smuggle a second secret into error paths.
  static func validateWebhookUrl(_ raw: String) -> String? {
    let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if s.isEmpty { return nil }
    guard s.count <= 2048, let url = URL(string: s),
          let scheme = url.scheme?.lowercased(),
          let host = url.host?.lowercased(), !host.isEmpty
    else { return "地址格式不正确，请粘贴完整的 webhook 地址" }
    if url.user != nil || url.password != nil {
      return "地址不能包含用户名/密码，请使用 webhook 地址本身"
    }
    let loopback = ["127.0.0.1", "localhost", "::1"].contains(host)
    if scheme == "https" { return nil }
    if scheme == "http" && loopback { return nil }
    return "只接受 https 地址（本机 127.0.0.1 转发可用 http）"
  }

  /// Strip links + token-like runs, collapse whitespace, truncate.
  static func sanitize(_ raw: String, maxChars: Int) -> String {
    var s = raw
    s = s.replacingOccurrences(
      of: #"https?://\S+"#, with: "[链接已隐藏]", options: .regularExpression)
    s = s.replacingOccurrences(
      of: #"[A-Za-z0-9+/=_-]{32,}"#, with: "[已隐藏]", options: .regularExpression)
    s = s.components(separatedBy: .whitespacesAndNewlines)
      .filter { !$0.isEmpty }.joined(separator: " ")
    if s.count > maxChars {
      s = String(s.prefix(max(0, maxChars - 1))) + "…"
    }
    return s
  }

  static func waitingMinutes(sinceMs: Int64, nowMs: Int64) -> Int {
    max(0, Int((nowMs - sinceMs) / 60_000))
  }

  static func messageText(
    _ card: ApprovalCardNotice, nowMs: Int64, reminder: Bool, test: Bool = false
  ) -> String {
    let title = test ? "【MuseMux 审批通知测试】"
      : reminder ? "【MuseMux 审批提醒 · 仍在等待】" : "【MuseMux 审批提醒】"
    let wait = waitingMinutes(sinceMs: card.sinceMs, nowMs: nowMs)
    let waitText = wait <= 0 ? "刚出现" : "已等待约 \(wait) 分钟"
    return [
      title,
      "账号：\(sanitize(card.account, maxChars: 40))",
      "来源：\(sanitize(card.kindLabel, maxChars: 20))「\(sanitize(card.container, maxChars: 40))」",
      "概要：\(sanitize(card.summary, maxChars: 120))",
      card.sourceKind == "account"
        ? "状态：确认卡\(waitText)，请回 Mac 打开该账号页面处理（手机审批页仅显示、不能代批；不会自动批准）"
        : "状态：确认卡\(waitText)，请回 Mac 或已绑定手机处理（不会自动批准）",
    ].joined(separator: "\n")
  }

  /// WeCom group-robot markdown payload (standard format).
  static func wecomPayload(
    _ card: ApprovalCardNotice, nowMs: Int64, reminder: Bool, test: Bool = false
  ) -> [String: Any] {
    let text = messageText(card, nowMs: nowMs, reminder: reminder, test: test)
    let lines = text.split(separator: "\n").map(String.init)
    var md = "**\(lines.first ?? "【MuseMux 审批提醒】")**"
    for line in lines.dropFirst() {
      md += "\n> \(line)"
    }
    return ["msgtype": "markdown", "markdown": ["content": md]]
  }

  /// Generic QQ webhook payload: plain-text fields a QQ official-bot
  /// bridge or self-built forwarder can map without parsing prose.
  static func qqPayload(
    _ card: ApprovalCardNotice, nowMs: Int64, reminder: Bool, test: Bool = false
  ) -> [String: Any] {
    let text = messageText(card, nowMs: nowMs, reminder: reminder, test: test)
    return [
      "event": test ? "approval_notify_test" : "approval_pending",
      "source": "MuseMux",
      "account": sanitize(card.account, maxChars: 40),
      "kind": sanitize(card.kindLabel, maxChars: 20),
      "container": sanitize(card.container, maxChars: 40),
      "summary": sanitize(card.summary, maxChars: 120),
      "waitingMinutes": waitingMinutes(sinceMs: card.sinceMs, nowMs: nowMs),
      "reminder": reminder,
      "msgtype": "text",
      "text": ["content": text],
      "content": text,
    ]
  }

  static func decision(
    record: ApprovalNotifySentRecord?, channel: ApprovalNotifyChannel,
    nowMs: Int64, reminderMinutes: Int
  ) -> ApprovalNotifyDecision {
    let first = channel == .wecom ? record?.wecomFirstMs : record?.qqFirstMs
    guard let first else { return .first }
    let reminded = channel == .wecom ? record?.wecomRemindedMs : record?.qqRemindedMs
    if reminded == nil, reminderMinutes > 0,
       nowMs - first >= Int64(reminderMinutes) * 60_000 {
      return .reminder
    }
    return .none
  }

  static func testCard(nowMs: Int64) -> ApprovalCardNotice {
    ApprovalCardNotice(
      key: "test", account: "测试", kindLabel: "测试通知",
      container: "MuseMux 设置",
      summary: "这是一条测试通知，收到说明该接口配置可用；真实确认卡会出现账号与脱敏概要。",
      sinceMs: nowMs)
  }
}

/// 0600 local file store for config + per-card sent marks.
struct ApprovalNotifyStore {
  let fileUrl: URL

  init(userDataDir: URL) {
    fileUrl = userDataDir.appendingPathComponent("approval-notify.json")
  }

  func load() -> ApprovalNotifyFile {
    guard let data = try? Data(contentsOf: fileUrl),
          let decoded = try? JSONDecoder().decode(ApprovalNotifyFile.self, from: data)
    else { return ApprovalNotifyFile() }
    return decoded
  }

  @discardableResult
  func save(_ file: ApprovalNotifyFile) -> Bool {
    let enc = JSONEncoder()
    enc.outputFormatting = [.prettyPrinted, .sortedKeys]
    guard let data = try? enc.encode(file) else { return false }
    do {
      try FileManager.default.createDirectory(
        at: fileUrl.deletingLastPathComponent(), withIntermediateDirectories: true)
      try data.write(to: fileUrl, options: .atomic)
      try FileManager.default.setAttributes(
        [.posixPermissions: 0o600], ofItemAtPath: fileUrl.path)
      return true
    } catch {
      return false
    }
  }
}

enum ApprovalNotifySender {
  /// Returns (ok, generic detail). Detail never contains the URL,
  /// secret, or response body — only channel label + HTTP/errcode.
  static func send(
    channel: ApprovalNotifyChannel, config: ApprovalNotifyConfig,
    card: ApprovalCardNotice, reminder: Bool, test: Bool = false,
    nowMs: Int64, session: URLSession = .shared,
    qqBotClient: QQBotClient = .shared
  ) async -> (ok: Bool, detail: String) {
    if channel == .qq, config.qqModeNormalized == "official" {
      let text = ApprovalNotifyCore.messageText(
        card, nowMs: nowMs, reminder: reminder, test: test)
      return await qqBotClient.sendText(
        credentials: config.qqBotCredentials, text: text)
    }
    let urlString = channel == .wecom ? config.wecomWebhookUrl : config.qqWebhookUrl
    guard !urlString.isEmpty, let url = URL(string: urlString),
          ApprovalNotifyCore.validateWebhookUrl(urlString) == nil
    else { return (false, "\(channel.label)未配置可用地址") }

    let payload = channel == .wecom
      ? ApprovalNotifyCore.wecomPayload(card, nowMs: nowMs, reminder: reminder, test: test)
      : ApprovalNotifyCore.qqPayload(card, nowMs: nowMs, reminder: reminder, test: test)
    guard let body = try? JSONSerialization.data(withJSONObject: payload)
    else { return (false, "\(channel.label)通知组装失败") }

    var req = URLRequest(url: url)
    req.httpMethod = "POST"
    req.httpBody = body
    req.timeoutInterval = 10
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    if channel == .qq, !config.qqSecret.isEmpty {
      req.setValue(config.qqSecret, forHTTPHeaderField: "X-MuseMux-Secret")
      let mac = HMAC<SHA256>.authenticationCode(
        for: body, using: SymmetricKey(data: Data(config.qqSecret.utf8)))
      let hex = mac.map { String(format: "%02x", $0) }.joined()
      req.setValue("sha256=\(hex)", forHTTPHeaderField: "X-MuseMux-Signature")
    }

    do {
      let (data, resp) = try await session.data(for: req)
      let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
      guard (200..<300).contains(status) else {
        return (false, "\(channel.label)发送失败（HTTP \(status)）")
      }
      if let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
        if let err = (obj["errcode"] as? NSNumber)?.intValue, err != 0 {
          return (false, "\(channel.label)发送失败（errcode \(err)）")
        }
        if channel == .qq, let code = (obj["code"] as? NSNumber)?.intValue,
           code != 0, code != 200 {
          return (false, "\(channel.label)发送失败（code \(code)）")
        }
      }
      return (true, "\(channel.label)发送成功（HTTP \(status)）")
    } catch {
      return (false, "\(channel.label)发送失败（网络错误）")
    }
  }
}
