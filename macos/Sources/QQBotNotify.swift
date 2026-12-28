import Foundation

/// QQ official-bot transport for approval notifications (1.13.2).
///
/// Verified against the QQ bot official docs (bot.q.qq.com /
/// bot.qq.com wiki, api-v2) on 2026-12-24:
/// - access_token: POST https://api.bot.qq.com/app/getAppAccessToken
///   {appId, clientSecret} -> {access_token, expires_in} (~7200s).
///   Business errors come back as body `code` with HTTP 200
///   (100001 too frequent, 100007 appid invalid / bot abnormal,
///   100016 invalid appid or secret, 10004 bot does not exist).
/// - Send C2C text: POST https://api.bot.qq.com/v2/users/{user_openid}/messages
///   Header `Authorization: QQBot <access_token>`, body
///   {content, msg_type: 0}. Without msg_id/event_id this is an
///   *active* message: needs a friend relation, rate limited
///   (uncertified 5 qps + 30 qpm; per friend 20 qpm, 1000/day).
///   Passive replies (msg_id) are valid 60 min / 4 replies — not used
///   here because approval cards are not replies to a user message.
/// - Gateway: GET https://api.bot.qq.com/gateway -> {url: wss://...};
///   Hello op10 (heartbeat_interval), Identify op2 with
///   token "QQBot <access_token>", intents GROUP_AND_C2C_EVENT
///   (1 << 25) for C2C_MESSAGE_CREATE, shard [0, 1]; heartbeat op1
///   carrying the latest seq. C2C sender is d.author.user_openid.
///
/// Credentials live only in approval-notify.json (0600) on this Mac.
/// Nothing here logs AppSecret, access_token or openid; every error
/// string is a fixed Chinese explanation (+ official err_code).

struct QQBotCredentials: Equatable {
  var appId: String
  var appSecret: String
  var openId: String
}

struct QQBotEndpoints: Sendable {
  var tokenUrl: URL
  var apiBase: URL

  static let production = QQBotEndpoints(
    tokenUrl: URL(string: "https://api.bot.qq.com/app/getAppAccessToken")!,
    apiBase: URL(string: "https://api.bot.qq.com")!)
}

struct QQBotFailure: Error, Equatable {
  var message: String
}

enum QQBotGatewayEvent: Equatable {
  case hello(heartbeatIntervalMs: Int)
  case ready
  case capturedOpenId(String)
  case heartbeatAck
  case reconnect
  case invalidSession
  case dispatch(seq: Int?)
  case other
}

enum QQBotCore {
  /// GROUP_AND_C2C_EVENT — C2C_MESSAGE_CREATE / FRIEND_ADD etc.
  static let c2cIntents = 1 << 25

  static func validateAppId(_ raw: String) -> String? {
    let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if s.isEmpty { return "还没填 QQ 官方机器人 AppID" }
    guard s.count <= 64,
          s.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" })
    else { return "AppID 格式不正确，请从 QQ 开放平台开发设置里复制" }
    return nil
  }

  static func validateOpenId(_ raw: String) -> String? {
    let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if s.isEmpty {
      return "还没填接收人 openid：点「捕获 openid」后给机器人发一条私聊消息，或手动粘贴"
    }
    guard (8...128).contains(s.count),
          s.allSatisfy({ $0.isLetter || $0.isNumber || $0 == "-" || $0 == "_" })
    else {
      return "openid 格式不正确（它不是 QQ 号，是捕获到的长串标识），请重新捕获"
    }
    return nil
  }

  /// Bot add/home link copied from the open-platform bot page.
  /// No documented AppID-derived add-link format exists, so the
  /// user pastes the platform link; we only encode it into a QR
  /// locally. https (or QQ app schemes), no embedded credentials.
  static func validateAddLink(_ raw: String) -> String? {
    let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if s.isEmpty { return "还没粘贴机器人添加链接" }
    guard s.count <= 2048, !s.contains(where: { $0.isWhitespace }),
          let url = URL(string: s), let scheme = url.scheme?.lowercased(),
          ["https", "qq", "mqqapi", "tencent"].contains(scheme),
          url.user == nil, url.password == nil
    else {
      return "添加链接格式不正确：请在开放平台机器人页点名字旁链接图标，复制完整链接再粘贴"
    }
    if scheme == "https", (url.host ?? "").isEmpty {
      return "添加链接格式不正确：请复制完整的 https 链接"
    }
    return nil
  }

  /// Imported QR image as a data URL (png/jpeg/webp, ~2MB cap).
  static func validateQrImageDataUrl(_ raw: String) -> String? {
    let prefixes = ["data:image/png;base64,", "data:image/jpeg;base64,",
                    "data:image/webp;base64,"]
    guard let prefix = prefixes.first(where: { raw.hasPrefix($0) }) else {
      return "二维码图片格式不支持，请导入 PNG/JPG/WebP 图片"
    }
    let b64 = raw.dropFirst(prefix.count)
    guard !b64.isEmpty, raw.count <= 2_800_000,
          Data(base64Encoded: String(b64)) != nil
    else { return "二维码图片太大了（上限约 2MB），请换一张成员甲点的截图" }
    return nil
  }

  /// First missing/invalid piece, as a user-facing Chinese sentence.
  static func configProblem(_ c: QQBotCredentials, needOpenId: Bool) -> String? {
    if let e = validateAppId(c.appId) { return e }
    if c.appSecret.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
      return "还没填 QQ 官方机器人 AppSecret（只填这里，不要发聊天）"
    }
    if needOpenId, let e = validateOpenId(c.openId) { return e }
    return nil
  }

  static func tokenErrorMessage(code: Int?, httpStatus: Int) -> String {
    switch code {
    case 100016:
      return "QQ 官方机器人凭证错误：AppID 或 AppSecret 不正确，请对照开放平台开发设置重新复制（AppSecret 只显示一次，忘了只能重置）"
    case 100007:
      return "QQ 官方机器人 AppID 无效或机器人状态异常（被封禁/已删除），请检查 AppID 与机器人状态"
    case 10004:
      return "QQ 官方机器人不存在：AppID 对应的机器人找不到，请检查 AppID"
    case 100001:
      return "QQ 官方接口请求过于频繁（换取 access_token 被限流），请稍等一分钟再试"
    default:
      break
    }
    if httpStatus == 429 {
      return "QQ 官方接口请求过于频繁（HTTP 429），请稍后再试"
    }
    if httpStatus == 401 || httpStatus == 403 {
      return "QQ 官方接口拒绝鉴权（HTTP \(httpStatus)）：请检查 AppID/AppSecret，以及开发设置里的 IP 白名单是否挡住了这台 Mac 的出口 IP"
    }
    if httpStatus >= 500 {
      return "QQ 官方接口暂时不可用（HTTP \(httpStatus)），请稍后再试"
    }
    if let code {
      return "换取 QQ access_token 失败（code \(code)），请检查 AppID/AppSecret 与机器人状态"
    }
    return "换取 QQ access_token 失败（HTTP \(httpStatus)），请检查凭证后重试"
  }

  static func sendErrorMessage(code: Int?, httpStatus: Int, official: String?) -> String {
    switch code {
    case 40054004:
      return "QQ 私聊发送失败：与机器人还没有好友关系。请先在开放平台把自己加为开发体验用户/沙箱测试用户，扫码添加机器人好友，并给它发一条消息后再试"
    case 40054013:
      return "QQ 私聊发送失败：你已拒收机器人消息，请在机器人资料页开启消息接收后再试"
    case 40034100, 40011003, 40034145, 40034146:
      return "QQ 私聊发送失败：主动消息超过官方频控（未认证 5 次/秒、30 次/分；同一好友 20 次/分、每天最多 1000 条），请稍后再试"
    case 40034105:
      return "QQ 私聊发送失败：主动消息无权限。请在开放平台确认已开通单聊服务范围、机器人处于可用状态（沙箱时自己要在测试用户名单里）"
    case 40011028, 40054006:
      return "QQ 私聊发送失败：接收人 openid 无效或好友关系已失效，请点「捕获 openid」重新给机器人发一条消息捕获"
    case 40011027:
      return "QQ 私聊发送失败：access_token 无效或已过期，请再点一次发送测试（会自动重新换取）"
    case 40054016:
      return "QQ 私聊发送失败：机器人已下线，请在开放平台检查机器人状态"
    case 40034006:
      return "QQ 私聊发送失败：消息内容被官方拦截，请稍后再试"
    case 11253, 11254:
      return "QQ 私聊发送失败：机器人没有调用该接口的权限或接口被封禁，请在开放平台检查权限申请状态"
    case 11265:
      return "QQ 私聊发送失败：机器人已被封禁，请在开放平台查看通知"
    default:
      break
    }
    if httpStatus == 429 {
      return "QQ 私聊发送失败：请求过于频繁（HTTP 429），请稍后再试"
    }
    if httpStatus == 401 || httpStatus == 403 {
      return "QQ 私聊发送失败：鉴权被拒（HTTP \(httpStatus)），请检查 AppID/AppSecret 与 IP 白名单"
    }
    if httpStatus >= 500 {
      return "QQ 官方接口暂时不可用（HTTP \(httpStatus)），请稍后再试"
    }
    let detail = (official ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
    if let code {
      let suffix = detail.isEmpty ? "" : "：\(ApprovalNotifyCore.sanitize(detail, maxChars: 60))"
      return "QQ 私聊发送失败（err_code \(code)）\(suffix)"
    }
    return "QQ 私聊发送失败（HTTP \(httpStatus)），请检查机器人配置后重试"
  }

  static func networkErrorMessage(_ error: Error) -> String {
    if let urlError = error as? URLError {
      switch urlError.code {
      case .timedOut:
        return "连接 QQ 官方接口超时，请检查这台 Mac 的网络/代理后重试"
      case .notConnectedToInternet, .networkConnectionLost, .cannotConnectToHost,
           .cannotFindHost, .dnsLookupFailed:
        return "连不上 QQ 官方接口（网络失败），请检查这台 Mac 的网络/代理后重试"
      default:
        break
      }
    }
    return "连接 QQ 官方接口失败（网络错误），请检查这台 Mac 的网络/代理后重试"
  }

  static func gatewayCloseMessage(closeCodeRaw: Int) -> String {
    switch closeCodeRaw {
    case 4014:
      return "捕获失败：机器人没有单聊事件（C2C）权限。请在开放平台确认服务范围已开通单聊、接入方式选 WebSocket 后再试"
    case 4013:
      return "捕获失败：事件订阅参数无效（intent），请确认开放平台已开通单聊后重试"
    case 4914:
      return "捕获失败：机器人已下架/只允许沙箱环境，请确认自己在沙箱测试用户名单里、机器人状态正常"
    case 4915:
      return "捕获失败：机器人已被封禁，请在开放平台查看通知"
    case 4008:
      return "捕获失败：网关连接过于频繁，请等一分钟再点捕获"
    default:
      return "捕获失败：QQ 网关连接中断（close \(closeCodeRaw)）。请确认开放平台接入方式为 WebSocket（不要填 Webhook 回调地址），且没有其他程序同时连着同一机器人，再重试"
    }
  }

  static func identifyPayload(accessToken: String) -> Data {
    let obj: [String: Any] = [
      "op": 2,
      "d": [
        "token": "QQBot \(accessToken)",
        "intents": c2cIntents,
        "shard": [0, 1],
        "properties": ["$os": "macOS", "$browser": "MuseMux", "$device": "MuseMux"],
      ] as [String: Any],
    ]
    return (try? JSONSerialization.data(withJSONObject: obj)) ?? Data()
  }

  static func heartbeatPayload(seq: Int?) -> Data {
    let obj: [String: Any] = ["op": 1, "d": seq.map { $0 as Any } ?? NSNull()]
    return (try? JSONSerialization.data(withJSONObject: obj)) ?? Data()
  }

  /// OpenID from a C2C-ish dispatch body. Primary field per docs is
  /// d.author.user_openid; FRIEND_ADD / C2C_MSG_RECEIVE variants are
  /// accepted as fallbacks so adding the bot can also capture.
  static func extractOpenId(eventType: String, body: [String: Any]) -> String? {
    let accepted = ["C2C_MESSAGE_CREATE", "FRIEND_ADD", "C2C_MSG_RECEIVE"]
    guard accepted.contains(eventType) else { return nil }
    if let author = body["author"] as? [String: Any],
       let oid = author["user_openid"] as? String, !oid.isEmpty {
      return oid
    }
    if let oid = body["user_openid"] as? String, !oid.isEmpty { return oid }
    if eventType != "C2C_MESSAGE_CREATE",
       let oid = body["openid"] as? String, !oid.isEmpty { return oid }
    return nil
  }

  static func parseGatewayEvent(_ data: Data) -> (event: QQBotGatewayEvent, seq: Int?) {
    guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    else { return (.other, nil) }
    let op = (obj["op"] as? NSNumber)?.intValue
    let seq = (obj["s"] as? NSNumber)?.intValue
    switch op {
    case 10:
      let d = obj["d"] as? [String: Any]
      let interval = (d?["heartbeat_interval"] as? NSNumber)?.intValue ?? 45_000
      return (.hello(heartbeatIntervalMs: max(5_000, interval)), seq)
    case 11:
      return (.heartbeatAck, seq)
    case 7:
      return (.reconnect, seq)
    case 9:
      return (.invalidSession, seq)
    case 0:
      let type = obj["t"] as? String ?? ""
      if type == "READY" { return (.ready, seq) }
      if let body = obj["d"] as? [String: Any],
         let oid = extractOpenId(eventType: type, body: body) {
        return (.capturedOpenId(oid), seq)
      }
      return (.dispatch(seq: seq), seq)
    default:
      return (.other, seq)
    }
  }

  static func jsonObject(_ data: Data) -> [String: Any]? {
    (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
  }

  static func errorCode(in obj: [String: Any]?) -> Int? {
    guard let obj else { return nil }
    for key in ["err_code", "code"] {
      if let n = (obj[key] as? NSNumber)?.intValue, n != 0 { return n }
    }
    return nil
  }

  static func expiresInSeconds(in obj: [String: Any]) -> TimeInterval {
    if let n = (obj["expires_in"] as? NSNumber)?.doubleValue, n > 0 {
      return min(86_400, max(60, n))
    }
    if let s = obj["expires_in"] as? String, let n = Double(s), n > 0 {
      return min(86_400, max(60, n))
    }
    return 7_200
  }
}

/// Token-caching QQ official-bot client. One shared instance for the
/// app so concurrent approval sends share a single token fetch;
/// tests inject loopback mock endpoints + a controllable clock.
actor QQBotClient {
  static let shared = QQBotClient()

  nonisolated private let endpoints: QQBotEndpoints
  nonisolated private let session: URLSession
  private let now: @Sendable () -> Date

  private var cachedToken: String?
  private var cachedExpiry: Date?
  private var cachedKey: String?
  private var inFlight: Task<String, Error>?
  private var inFlightKey: String?

  init(
    endpoints: QQBotEndpoints = .production,
    session: URLSession = .shared,
    now: @escaping @Sendable () -> Date = { Date() }
  ) {
    self.endpoints = endpoints
    self.session = session
    self.now = now
  }

  func invalidate() {
    cachedToken = nil
    cachedExpiry = nil
    cachedKey = nil
  }

  /// Cached until 60s before expiry (official refresh window);
  /// concurrent callers for the same credentials share one fetch.
  func accessToken(appId: String, appSecret: String, forceRefresh: Bool = false) async throws -> String {
    let key = appId + "\u{0}" + appSecret
    if !forceRefresh, cachedKey == key, let token = cachedToken,
       let expiry = cachedExpiry, now() < expiry.addingTimeInterval(-60) {
      return token
    }
    if let inFlight, inFlightKey == key {
      return try await Self.fetchTokenWithTTL(task: inFlight).0
    }
    let endpoints = self.endpoints
    let session = self.session
    let task = Task<String, Error> {
      try await Self.fetchToken(
        endpoints: endpoints, session: session, appId: appId, appSecret: appSecret)
    }
    inFlight = task
    inFlightKey = key
    do {
      let (token, ttl) = try await Self.fetchTokenWithTTL(task: task)
      if inFlightKey == key {
        inFlight = nil
        inFlightKey = nil
      }
      cachedToken = token
      cachedKey = key
      cachedExpiry = now().addingTimeInterval(ttl)
      return token
    } catch {
      if inFlightKey == key {
        inFlight = nil
        inFlightKey = nil
      }
      throw error
    }
  }

  // The in-flight task carries "token\nttl" so waiters and the owner
  // agree on expiry without a second request.
  private static func fetchTokenWithTTL(task: Task<String, Error>) async throws -> (String, TimeInterval) {
    let raw = try await task.value
    let parts = raw.split(separator: "\n", maxSplits: 1).map(String.init)
    guard parts.count == 2, let ttl = TimeInterval(parts[1]) else {
      return (raw, 7_200)
    }
    return (parts[0], ttl)
  }

  private static func fetchToken(
    endpoints: QQBotEndpoints, session: URLSession, appId: String, appSecret: String
  ) async throws -> String {
    var req = URLRequest(url: endpoints.tokenUrl)
    req.httpMethod = "POST"
    req.timeoutInterval = 10
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    req.httpBody = try? JSONSerialization.data(
      withJSONObject: ["appId": appId, "clientSecret": appSecret])
    let data: Data
    let resp: URLResponse
    do {
      (data, resp) = try await session.data(for: req)
    } catch {
      throw QQBotFailure(message: QQBotCore.networkErrorMessage(error))
    }
    let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
    let obj = QQBotCore.jsonObject(data)
    if let token = obj?["access_token"] as? String, !token.isEmpty,
       QQBotCore.errorCode(in: obj) == nil {
      let ttl = obj.map { QQBotCore.expiresInSeconds(in: $0) } ?? 7_200
      return token + "\n" + String(ttl)
    }
    throw QQBotFailure(message: QQBotCore.tokenErrorMessage(
      code: QQBotCore.errorCode(in: obj), httpStatus: status))
  }

  /// Send one active C2C text message. Never throws; the detail is
  /// a Chinese explanation and never contains secret/token/openid.
  /// A 40011027 (token invalid/expired) is retried once with a
  /// freshly fetched token, per official retry guidance.
  func sendText(credentials: QQBotCredentials, text: String) async -> (ok: Bool, detail: String) {
    let creds = QQBotCredentials(
      appId: credentials.appId.trimmingCharacters(in: .whitespacesAndNewlines),
      appSecret: credentials.appSecret.trimmingCharacters(in: .whitespacesAndNewlines),
      openId: credentials.openId.trimmingCharacters(in: .whitespacesAndNewlines))
    if let problem = QQBotCore.configProblem(creds, needOpenId: true) {
      return (false, problem)
    }
    let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-_."))
    let encodedOpenId = creds.openId.addingPercentEncoding(withAllowedCharacters: allowed)
      ?? creds.openId
    let url = endpoints.apiBase
      .appendingPathComponent("v2/users/\(encodedOpenId)/messages")

    for attempt in 0...1 {
      let token: String
      do {
        token = try await accessToken(
          appId: creds.appId, appSecret: creds.appSecret,
          forceRefresh: attempt > 0)
      } catch let failure as QQBotFailure {
        return (false, failure.message)
      } catch {
        return (false, QQBotCore.networkErrorMessage(error))
      }
      var req = URLRequest(url: url)
      req.httpMethod = "POST"
      req.timeoutInterval = 10
      req.setValue("application/json", forHTTPHeaderField: "Content-Type")
      req.setValue("QQBot \(token)", forHTTPHeaderField: "Authorization")
      req.httpBody = try? JSONSerialization.data(
        withJSONObject: ["content": text, "msg_type": 0])
      let data: Data
      let resp: URLResponse
      do {
        (data, resp) = try await session.data(for: req)
      } catch {
        return (false, QQBotCore.networkErrorMessage(error))
      }
      let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
      let obj = QQBotCore.jsonObject(data)
      let code = QQBotCore.errorCode(in: obj)
      if (200..<300).contains(status), code == nil {
        return (true, "QQ 官方机器人发送成功（私聊）")
      }
      if code == 40011027, attempt == 0 {
        invalidate()
        continue
      }
      return (false, QQBotCore.sendErrorMessage(
        code: code, httpStatus: status, official: obj?["message"] as? String))
    }
    return (false, "QQ 私聊发送失败，请重试")
  }

  func gatewayUrl(appId: String, appSecret: String) async throws -> URL {
    let token = try await accessToken(appId: appId, appSecret: appSecret)
    var req = URLRequest(url: endpoints.apiBase.appendingPathComponent("gateway"))
    req.httpMethod = "GET"
    req.timeoutInterval = 10
    req.setValue("QQBot \(token)", forHTTPHeaderField: "Authorization")
    let data: Data
    let resp: URLResponse
    do {
      (data, resp) = try await session.data(for: req)
    } catch {
      throw QQBotFailure(message: QQBotCore.networkErrorMessage(error))
    }
    let status = (resp as? HTTPURLResponse)?.statusCode ?? 0
    let obj = QQBotCore.jsonObject(data)
    if let raw = obj?["url"] as? String, let url = URL(string: raw),
       let scheme = url.scheme?.lowercased(),
       scheme == "wss" || (scheme == "ws" && ["127.0.0.1", "localhost"].contains(url.host ?? "")) {
      return url
    }
    if let code = QQBotCore.errorCode(in: obj) {
      throw QQBotFailure(message: QQBotCore.sendErrorMessage(
        code: code, httpStatus: status, official: obj?["message"] as? String))
    }
    throw QQBotFailure(message: "获取 QQ 网关地址失败（HTTP \(status)），请确认机器人已开通单聊、接入方式为 WebSocket 后重试")
  }

  /// One-shot openid capture: connect to the official WebSocket
  /// gateway with the C2C intent and wait for the user to message
  /// (or add) the bot. Times out / cancellable; the socket is
  /// always closed afterwards so no long-lived gateway session is
  /// held. `onReady` fires once Identify succeeds.
  nonisolated func captureOpenId(
    appId: String, appSecret: String, timeoutSeconds: TimeInterval = 180,
    onReady: @escaping @Sendable () -> Void
  ) async throws -> String {
    let appId = appId.trimmingCharacters(in: .whitespacesAndNewlines)
    let appSecret = appSecret.trimmingCharacters(in: .whitespacesAndNewlines)
    if let problem = QQBotCore.configProblem(
      QQBotCredentials(appId: appId, appSecret: appSecret, openId: ""),
      needOpenId: false) {
      throw QQBotFailure(message: problem)
    }
    let token = try await accessToken(appId: appId, appSecret: appSecret)
    let gateway = try await gatewayUrl(appId: appId, appSecret: appSecret)
    let ws = session.webSocketTask(with: gateway)
    let seqBox = QQBotSeqBox()
    ws.resume()
    defer { ws.cancel(with: .goingAway, reason: nil) }

    // Closing the socket on timeout/cancel is what actually stops
    // the receive loop (task-group cancellation alone waits on it).
    return try await withTaskCancellationHandler {
      try await withThrowingTaskGroup(of: String.self) { group in
      group.addTask {
        try await Task.sleep(nanoseconds: UInt64(timeoutSeconds * 1_000_000_000))
        ws.cancel(with: .goingAway, reason: nil)
        let window = timeoutSeconds >= 60
          ? "\(Int(timeoutSeconds / 60)) 分钟" : "\(Int(timeoutSeconds)) 秒"
        throw QQBotFailure(message: "捕获超时（\(window)内没收到你的消息）已自动停止。请确认已添加机器人好友、给它发的是私聊消息，再点一次捕获")
      }
      group.addTask {
        var heartbeat: Task<Void, Never>?
        defer { heartbeat?.cancel() }
        while true {
          let message: URLSessionWebSocketTask.Message
          do {
            message = try await ws.receive()
          } catch {
            if Task.isCancelled { throw CancellationError() }
            let raw = ws.closeCode.rawValue
            if raw > 0, raw != URLSessionWebSocketTask.CloseCode.goingAway.rawValue {
              throw QQBotFailure(message: QQBotCore.gatewayCloseMessage(closeCodeRaw: raw))
            }
            throw QQBotFailure(message: "捕获失败：QQ 网关连接中断。请确认开放平台接入方式为 WebSocket（不要填 Webhook 回调地址）、已开通单聊，且没有其他程序同时连着同一机器人，再重试")
          }
          let data: Data
          switch message {
          case .data(let d): data = d
          case .string(let s): data = Data(s.utf8)
          @unknown default: continue
          }
          let (event, seq) = QQBotCore.parseGatewayEvent(data)
          if let seq { seqBox.set(seq) }
          switch event {
          case .hello(let intervalMs):
            try await ws.send(.data(QQBotCore.identifyPayload(accessToken: token)))
            heartbeat?.cancel()
            heartbeat = Task {
              while !Task.isCancelled {
                try? await Task.sleep(
                  nanoseconds: UInt64(intervalMs) * 1_000_000)
                if Task.isCancelled { return }
                try? await ws.send(.data(QQBotCore.heartbeatPayload(seq: seqBox.get())))
              }
            }
          case .ready:
            onReady()
          case .capturedOpenId(let openId):
            return openId
          case .reconnect:
            throw QQBotFailure(message: "捕获失败：QQ 网关要求重连，请再点一次「捕获 openid」")
          case .invalidSession:
            throw QQBotFailure(message: "捕获失败：QQ 网关会话失效（可能凭证已重置或别处也在连接同一机器人），请检查 AppSecret 后再点一次捕获")
          case .heartbeatAck, .dispatch, .other:
            continue
          }
        }
      }
      defer { group.cancelAll() }
      guard let first = try await group.next() else {
        throw QQBotFailure(message: "捕获失败，请重试")
      }
      return first
      }
    } onCancel: {
      ws.cancel(with: .goingAway, reason: nil)
    }
  }
}

final class QQBotSeqBox: @unchecked Sendable {
  private let lock = NSLock()
  private var seq: Int?
  func set(_ v: Int) { lock.lock(); seq = v; lock.unlock() }
  func get() -> Int? { lock.lock(); defer { lock.unlock() }; return seq }
}
