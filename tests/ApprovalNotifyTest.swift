import Foundation
import Network

// Standalone test: swiftc macos/Sources/ApprovalNotify.swift \
//   macos/Sources/QQBotNotify.swift tests/ApprovalNotifyTest.swift \
//   -framework CryptoKit -framework Network
// Spins a loopback mock HTTP endpoint and verifies both webhook
// payload formats, desensitization, QQ secret/signature headers,
// dedupe/reminder decisions, URL validation, 0600 config storage,
// and the QQ official-bot transport against mock official endpoints
// (token fetch/cache/refresh/concurrency, C2C send, error mapping,
// gateway event parsing / openid extraction). No real credentials.

final class MockBox: @unchecked Sendable {
  private let lock = NSLock()
  private var reqs: [(path: String, headers: [String: String], body: String)] = []
  private var tokenCalls: [String: Int] = [:]
  private var sendAttempts: [String: Int] = [:]
  func add(_ r: (String, [String: String], String)) {
    lock.lock(); reqs.append(r); lock.unlock()
  }
  func all() -> [(path: String, headers: [String: String], body: String)] {
    lock.lock(); defer { lock.unlock() }; return reqs
  }
  func incToken(_ appId: String) -> Int {
    lock.lock(); defer { lock.unlock() }
    tokenCalls[appId, default: 0] += 1
    return tokenCalls[appId]!
  }
  func tokenCount(_ appId: String) -> Int {
    lock.lock(); defer { lock.unlock() }; return tokenCalls[appId] ?? 0
  }
  func incSend(_ openId: String) -> Int {
    lock.lock(); defer { lock.unlock() }
    sendAttempts[openId, default: 0] += 1
    return sendAttempts[openId]!
  }
  func sendCount(_ openId: String) -> Int {
    lock.lock(); defer { lock.unlock() }; return sendAttempts[openId] ?? 0
  }
}

final class ClockBox: @unchecked Sendable {
  private let lock = NSLock()
  private var date = Date(timeIntervalSince1970: 1_700_000_000)
  func now() -> Date { lock.lock(); defer { lock.unlock() }; return date }
  func advance(_ seconds: TimeInterval) {
    lock.lock(); date = date.addingTimeInterval(seconds); lock.unlock()
  }
}

@main struct T {
  static func main() async {
    var failures = 0
    func check(_ name: String, _ cond: Bool) {
      print("\(cond ? "ok" : "FAIL") - \(name)"); if !cond { failures += 1 }
    }

    // URL validation
    check("https ok", ApprovalNotifyCore.validateWebhookUrl(
      "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=abc") == nil)
    check("http loopback ok", ApprovalNotifyCore.validateWebhookUrl(
      "http://127.0.0.1:18099/qq") == nil)
    check("http public rejected", ApprovalNotifyCore.validateWebhookUrl(
      "http://example.com/hook") != nil)
    check("userinfo rejected", ApprovalNotifyCore.validateWebhookUrl(
      "https://user:pass@example.com/hook") != nil)
    check("garbage rejected", ApprovalNotifyCore.validateWebhookUrl("not a url") != nil)

    // Sanitization
    let dirty = "打开 https://example.com/x?token=supersecretvalue 并用 "
      + String(repeating: "A", count: 40) + " 继续"
    let clean = ApprovalNotifyCore.sanitize(dirty, maxChars: 120)
    check("url stripped", !clean.contains("example.com") && clean.contains("[链接已隐藏]"))
    check("token stripped", !clean.contains(String(repeating: "A", count: 40)))
    check("truncate", ApprovalNotifyCore.sanitize(
      String(repeating: "字", count: 300), maxChars: 120).count == 120)

    // Dedupe / reminder decisions
    let t0: Int64 = 1_700_000_000_000
    check("first when unseen", ApprovalNotifyCore.decision(
      record: nil, channel: .wecom, nowMs: t0, reminderMinutes: 10) == .first)
    var rec = ApprovalNotifySentRecord()
    rec.wecomFirstMs = t0
    check("no repeat inside window", ApprovalNotifyCore.decision(
      record: rec, channel: .wecom, nowMs: t0 + 5 * 60_000, reminderMinutes: 10) == .none)
    check("reminder after 10m", ApprovalNotifyCore.decision(
      record: rec, channel: .wecom, nowMs: t0 + 10 * 60_000, reminderMinutes: 10) == .reminder)
    check("reminder off", ApprovalNotifyCore.decision(
      record: rec, channel: .wecom, nowMs: t0 + 60 * 60_000, reminderMinutes: 0) == .none)
    rec.wecomRemindedMs = t0 + 10 * 60_000
    check("no second reminder", ApprovalNotifyCore.decision(
      record: rec, channel: .wecom, nowMs: t0 + 60 * 60_000, reminderMinutes: 10) == .none)
    check("channels independent", ApprovalNotifyCore.decision(
      record: rec, channel: .qq, nowMs: t0, reminderMinutes: 10) == .first)

    // Config file 0600 roundtrip
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("approval-notify-test-\(UUID().uuidString)")
    try! FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let store = ApprovalNotifyStore(userDataDir: dir)
    var file = ApprovalNotifyFile()
    file.config.wecomEnabled = true
    file.config.wecomWebhookUrl = "https://example.com/hook?key=SECRETTEST"
    file.config.qqSecret = "qq-secret-value"
    file.sent["group:g:m:dom"] = rec
    check("save ok", store.save(file))
    let attrs = try! FileManager.default.attributesOfItem(atPath: store.fileUrl.path)
    check("config file 0600",
          (attrs[.posixPermissions] as? NSNumber)?.intValue == 0o600)
    let loaded = store.load()
    check("roundtrip", loaded.config.wecomEnabled
          && loaded.config.qqSecret == "qq-secret-value"
          && loaded.sent["group:g:m:dom"]?.wecomFirstMs == t0)

    // Mock HTTP endpoint receiving both formats
    let box = MockBox()
    let listener = try! NWListener(using: .tcp)
    listener.newConnectionHandler = { conn in
      conn.start(queue: .global())
      var buffer = Data()
      func receive() {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { data, _, done, _ in
          if let data { buffer.append(data) }
          let text = String(data: buffer, encoding: .utf8) ?? ""
          if let end = text.range(of: "\r\n\r\n") {
            let head = String(text[..<end.lowerBound])
            let body = String(text[end.upperBound...])
            let lines = head.split(separator: "\r\n").map(String.init)
            let path = lines.first?.split(separator: " ").dropFirst().first.map(String.init) ?? ""
            var headers: [String: String] = [:]
            for line in lines.dropFirst() {
              if let idx = line.firstIndex(of: ":") {
                headers[line[..<idx].lowercased()] =
                  line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
              }
            }
            let need = Int(headers["content-length"] ?? "0") ?? 0
            if body.utf8.count >= need {
              box.add((path, headers, body))
              var status = 200
              var respBody = "{\"code\":0}"
              let bodyObj = (try? JSONSerialization.jsonObject(
                with: Data(body.utf8))) as? [String: Any]
              if path.hasPrefix("/wecom") {
                respBody = "{\"errcode\":0,\"errmsg\":\"ok\"}"
              } else if path.hasPrefix("/app/getAppAccessToken") {
                let appId = bodyObj?["appId"] as? String ?? ""
                let n = box.incToken(appId)
                switch appId {
                case "bad-secret":
                  respBody = "{\"code\":100016,\"message\":\"invalid appid or secret\"}"
                case "bad-app":
                  respBody = "{\"code\":100007,\"message\":\"appid invalid\"}"
                case "concurrent-app":
                  Thread.sleep(forTimeInterval: 0.3)
                  respBody = "{\"access_token\":\"tok-concurrent\",\"expires_in\":7200}"
                case "expire-app":
                  respBody = "{\"access_token\":\"tok-expire-\(n)\",\"expires_in\":120}"
                default:
                  respBody = "{\"access_token\":\"tok-\(appId)-\(n)\",\"expires_in\":\"7200\"}"
                }
              } else if path.hasPrefix("/gateway") {
                respBody = "{\"url\":\"wss://api.bot.qq.com/websocket/\"}"
              } else if path.hasPrefix("/v2/users/") {
                let openId = path.split(separator: "/").dropFirst(2).first.map(String.init) ?? ""
                let attempt = box.incSend(openId)
                let errByOpenId: [String: Int] = [
                  "nofriendopenid": 40054004, "rejectopenid1": 40054013,
                  "freqopenid001": 40034100, "nopermopenid": 40034105,
                  "badopenid0001": 40011028,
                ]
                if openId == "expireonce01", attempt == 1 {
                  status = 401
                  respBody = "{\"err_code\":40011027,\"message\":\"AccessToken无效或过期\"}"
                } else if let code = errByOpenId[openId] {
                  status = 400
                  respBody = "{\"err_code\":\(code),\"message\":\"mock error\"}"
                } else {
                  respBody = "{\"id\":\"ROBOT1.0_mock\",\"timestamp\":\"2026-12-24T22:00:00+08:00\"}"
                }
              }
              let reason = status == 200 ? "OK" : "Error"
              let resp = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: application/json\r\n"
                + "Content-Length: \(respBody.utf8.count)\r\nConnection: close\r\n\r\n" + respBody
              conn.send(content: Data(resp.utf8),
                        completion: .contentProcessed { _ in conn.cancel() })
              return
            }
          }
          if done { conn.cancel(); return }
          receive()
        }
      }
      receive()
    }
    listener.start(queue: .global())
    var port: UInt16 = 0
    for _ in 0..<50 where port == 0 {
      try! await Task.sleep(nanoseconds: 100_000_000)
      port = listener.port?.rawValue ?? 0
    }
    check("mock listening", port != 0)

    var cfg = ApprovalNotifyConfig()
    cfg.wecomEnabled = true
    cfg.wecomWebhookUrl = "http://127.0.0.1:\(port)/wecom?key=SECRETTEST"
    cfg.qqEnabled = true
    cfg.qqWebhookUrl = "http://127.0.0.1:\(port)/qq"
    cfg.qqSecret = "qq-secret-value"

    let card = ApprovalCardNotice(
      key: "group:g1:m1:dom", account: "成员乙", kindLabel: "群聊",
      container: "示例群",
      summary: "任务：打开 https://example.com/secret-page 并发送文件",
      sinceMs: t0)
    let now = t0 + 12 * 60_000
    let r1 = await ApprovalNotifySender.send(
      channel: .wecom, config: cfg, card: card, reminder: false, nowMs: now)
    check("wecom send ok", r1.ok)
    check("wecom detail has no secret", !r1.detail.contains("SECRETTEST"))
    let r2 = await ApprovalNotifySender.send(
      channel: .qq, config: cfg, card: card, reminder: true, nowMs: now)
    check("qq send ok", r2.ok)
    try! await Task.sleep(nanoseconds: 300_000_000)

    let reqs = box.all()
    check("mock received 2 webhooks", reqs.count == 2)
    if let wecom = reqs.first(where: { $0.path.hasPrefix("/wecom") }) {
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(wecom.body.utf8))) as? [String: Any]
      check("wecom msgtype markdown", (obj?["msgtype"] as? String) == "markdown")
      let content = ((obj?["markdown"] as? [String: Any])?["content"] as? String) ?? ""
      check("wecom content account+wait",
            content.contains("成员乙") && content.contains("12 分钟"))
      check("wecom content desensitized",
            !content.contains("example.com") && content.contains("[链接已隐藏]"))
      check("wecom body has no key", !wecom.body.contains("SECRETTEST"))
    } else { check("wecom request present", false) }
    if let qq = reqs.first(where: { $0.path.hasPrefix("/qq") }) {
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(qq.body.utf8))) as? [String: Any]
      check("qq event", (obj?["event"] as? String) == "approval_pending")
      check("qq account", (obj?["account"] as? String) == "成员乙")
      check("qq waitingMinutes", (obj?["waitingMinutes"] as? NSNumber)?.intValue == 12)
      check("qq reminder flag", (obj?["reminder"] as? Bool) == true)
      let text = ((obj?["text"] as? [String: Any])?["content"] as? String) ?? ""
      check("qq text desensitized",
            text.contains("仍在等待") && !text.contains("example.com"))
      check("qq body has no secret", !qq.body.contains("qq-secret-value"))
      check("qq secret header", qq.headers["x-musemux-secret"] == "qq-secret-value")
      check("qq signature header",
            (qq.headers["x-musemux-signature"] ?? "").hasPrefix("sha256="))
    } else { check("qq request present", false) }


    // ---- QQ official bot against mock official endpoints ----
    let endpoints = QQBotEndpoints(
      tokenUrl: URL(string: "http://127.0.0.1:\(port)/app/getAppAccessToken")!,
      apiBase: URL(string: "http://127.0.0.1:\(port)")!)
    let bot = QQBotClient(endpoints: endpoints)
    let creds = QQBotCredentials(
      appId: "123456", appSecret: "test-secret-value", openId: "useropenid001")
    let b1 = await bot.sendText(credentials: creds, text: "【MuseMux 审批提醒】测试")
    check("qqbot send ok", b1.ok)
    check("qqbot detail clean",
          !b1.detail.contains("test-secret-value") && !b1.detail.contains("useropenid001"))
    let b2 = await bot.sendText(credentials: creds, text: "第二条")
    check("qqbot second send ok", b2.ok)
    check("qqbot token cached", box.tokenCount("123456") == 1)
    let botReqs = box.all().filter { $0.path.hasPrefix("/v2/users/useropenid001") }
    check("qqbot mock received 2 sends", botReqs.count == 2)
    if let first = botReqs.first {
      check("qqbot auth header", first.headers["authorization"] == "QQBot tok-123456-1")
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(first.body.utf8))) as? [String: Any]
      check("qqbot msg_type text", (obj?["msg_type"] as? NSNumber)?.intValue == 0)
      check("qqbot content", (obj?["content"] as? String)?.contains("审批提醒") == true)
      check("qqbot active message (no msg_id)", obj?["msg_id"] == nil)
      check("qqbot body has no secret", !first.body.contains("test-secret-value"))
    } else { check("qqbot request present", false) }
    if let tokenReq = box.all().first(where: { $0.path.hasPrefix("/app/getAppAccessToken") }) {
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(tokenReq.body.utf8))) as? [String: Any]
      check("qqbot token request fields",
            (obj?["appId"] as? String) == "123456"
              && (obj?["clientSecret"] as? String) == "test-secret-value")
    } else { check("qqbot token request present", false) }

    // Credential / relation / permission / rate-limit error mapping
    let badSecret = await bot.sendText(
      credentials: QQBotCredentials(
        appId: "bad-secret", appSecret: "wrong-secret-value", openId: "useropenid001"),
      text: "x")
    check("qqbot bad secret mapped",
          !badSecret.ok && badSecret.detail.contains("AppSecret 不正确")
            && !badSecret.detail.contains("wrong-secret-value"))
    let badApp = await bot.sendText(
      credentials: QQBotCredentials(
        appId: "bad-app", appSecret: "whatever-secret", openId: "useropenid001"),
      text: "x")
    check("qqbot bad appid mapped",
          !badApp.ok && badApp.detail.contains("AppID 无效"))
    for (openId, needle, name) in [
      ("nofriendopenid", "好友", "no friend"),
      ("rejectopenid1", "拒收", "rejected"),
      ("freqopenid001", "频控", "rate limited"),
      ("nopermopenid", "无权限", "no permission"),
      ("badopenid0001", "openid 无效", "bad openid"),
    ] {
      let r = await bot.sendText(
        credentials: QQBotCredentials(
          appId: "123456", appSecret: "test-secret-value", openId: openId),
        text: "x")
      check("qqbot error mapped: \(name)", !r.ok && r.detail.contains(needle))
    }
    check("qqbot missing appid", QQBotCore.configProblem(
      QQBotCredentials(appId: "", appSecret: "s", openId: "useropenid001"),
      needOpenId: true)?.contains("AppID") == true)
    check("qqbot missing secret", QQBotCore.configProblem(
      QQBotCredentials(appId: "1", appSecret: "", openId: "useropenid001"),
      needOpenId: true)?.contains("AppSecret") == true)
    check("qqbot missing openid guides capture", QQBotCore.configProblem(
      QQBotCredentials(appId: "1", appSecret: "s", openId: ""),
      needOpenId: true)?.contains("捕获 openid") == true)
    check("qqbot openid slash rejected",
          QQBotCore.validateOpenId("abc/def12345") != nil)

    // Token invalid once -> invalidate + fresh token + retry succeeds
    let retryBot = QQBotClient(endpoints: endpoints)
    let retry = await retryBot.sendText(
      credentials: QQBotCredentials(
        appId: "retry-app", appSecret: "retry-secret", openId: "expireonce01"),
      text: "重试测试")
    check("qqbot token-expired retry ok", retry.ok)
    check("qqbot retry refetched token", box.tokenCount("retry-app") == 2)
    check("qqbot retry sent twice", box.sendCount("expireonce01") == 2)

    // Expiry refresh: expires_in=120, refresh inside last 60s
    let clock = ClockBox()
    let expireBot = QQBotClient(endpoints: endpoints, now: { clock.now() })
    let expireCreds = QQBotCredentials(
      appId: "expire-app", appSecret: "expire-secret", openId: "useropenid001")
    _ = await expireBot.sendText(credentials: expireCreds, text: "a")
    _ = await expireBot.sendText(credentials: expireCreds, text: "b")
    check("qqbot token reused before refresh window", box.tokenCount("expire-app") == 1)
    clock.advance(61)
    _ = await expireBot.sendText(credentials: expireCreds, text: "c")
    check("qqbot token refreshed near expiry", box.tokenCount("expire-app") == 2)

    // Concurrent sends share one token fetch
    let concBot = QQBotClient(endpoints: endpoints)
    let concCreds = QQBotCredentials(
      appId: "concurrent-app", appSecret: "conc-secret", openId: "conopenid0001")
    let concResults = await withTaskGroup(of: Bool.self) { group in
      for _ in 0..<5 {
        group.addTask { await concBot.sendText(credentials: concCreds, text: "并发").ok }
      }
      var out: [Bool] = []
      for await r in group { out.append(r) }
      return out
    }
    check("qqbot concurrent sends ok", concResults.count == 5 && concResults.allSatisfy { $0 })
    check("qqbot concurrent token fetched once", box.tokenCount("concurrent-app") == 1)

    // Network failure maps to a Chinese network explanation
    let deadBot = QQBotClient(endpoints: QQBotEndpoints(
      tokenUrl: URL(string: "http://127.0.0.1:1/app/getAppAccessToken")!,
      apiBase: URL(string: "http://127.0.0.1:1")!))
    let dead = await deadBot.sendText(
      credentials: QQBotCredentials(
        appId: "123456", appSecret: "dead-secret-value", openId: "useropenid001"),
      text: "x")
    check("qqbot network failure mapped",
          !dead.ok && (dead.detail.contains("网络") || dead.detail.contains("连不上")
            || dead.detail.contains("超时"))
            && !dead.detail.contains("dead-secret-value"))

    // Gateway URL + event parsing / openid extraction (capture core)
    let gw = try? await bot.gatewayUrl(appId: "123456", appSecret: "test-secret-value")
    check("qqbot gateway url", gw?.absoluteString == "wss://api.bot.qq.com/websocket/")
    let hello = QQBotCore.parseGatewayEvent(
      Data(#"{"op":10,"d":{"heartbeat_interval":45000}}"#.utf8))
    check("gateway hello", hello.event == .hello(heartbeatIntervalMs: 45000))
    let ready = QQBotCore.parseGatewayEvent(
      Data(#"{"op":0,"s":1,"t":"READY","d":{"session_id":"x"}}"#.utf8))
    check("gateway ready", ready.event == .ready && ready.seq == 1)
    let c2c = QQBotCore.parseGatewayEvent(Data(
      #"{"op":0,"s":2,"t":"C2C_MESSAGE_CREATE","d":{"id":"m1","author":{"user_openid":"capturedopenid1"},"content":"hi"}}"#.utf8))
    check("gateway c2c captures openid",
          c2c.event == .capturedOpenId("capturedopenid1") && c2c.seq == 2)
    let friend = QQBotCore.parseGatewayEvent(Data(
      #"{"op":0,"s":3,"t":"FRIEND_ADD","d":{"user_openid":"friendopenid01"}}"#.utf8))
    check("gateway friend-add captures openid",
          friend.event == .capturedOpenId("friendopenid01"))
    let groupEv = QQBotCore.parseGatewayEvent(Data(
      #"{"op":0,"s":4,"t":"GROUP_AT_MESSAGE_CREATE","d":{"author":{"member_openid":"memberopenid01"},"group_openid":"groupopenid001"}}"#.utf8))
    check("gateway group event not captured as c2c",
          groupEv.event == .dispatch(seq: 4))
    let identify = (try? JSONSerialization.jsonObject(
      with: QQBotCore.identifyPayload(accessToken: "tok-x"))) as? [String: Any]
    let identifyD = identify?["d"] as? [String: Any]
    check("gateway identify op/intents/token",
          (identify?["op"] as? NSNumber)?.intValue == 2
            && (identifyD?["intents"] as? NSNumber)?.intValue == (1 << 25)
            && (identifyD?["token"] as? String) == "QQBot tok-x")
    let hb = (try? JSONSerialization.jsonObject(
      with: QQBotCore.heartbeatPayload(seq: 42))) as? [String: Any]
    check("gateway heartbeat seq",
          (hb?["op"] as? NSNumber)?.intValue == 1
            && (hb?["d"] as? NSNumber)?.intValue == 42)
    check("gateway close 4014 mapped",
          QQBotCore.gatewayCloseMessage(closeCodeRaw: 4014).contains("单聊"))

    // Add-link / QR image validation
    check("add link https ok",
          QQBotCore.validateAddLink("https://q.qq.com/example-bot") == nil)
    check("add link javascript rejected",
          QQBotCore.validateAddLink("javascript:alert(1)") != nil)
    check("add link userinfo rejected",
          QQBotCore.validateAddLink("https://user:pass@example.com/x") != nil)
    check("qr image png ok", QQBotCore.validateQrImageDataUrl(
      "data:image/png;base64,iVBORw0KGgo=") == nil)
    check("qr image text rejected", QQBotCore.validateQrImageDataUrl(
      "data:text/plain;base64,aGVsbG8=") != nil)

    // Old config (pre-1.13.2) decodes as webhook mode, unchanged
    let oldJson = #"{"config":{"qqEnabled":true,"qqWebhookUrl":"https://example.com/qq","reminderMinutes":10},"sent":{}}"#
    let oldFile = try! JSONDecoder().decode(
      ApprovalNotifyFile.self, from: Data(oldJson.utf8))
    check("old config defaults to webhook",
          oldFile.config.qqModeNormalized == "webhook" && oldFile.config.qqReady
            && !oldFile.config.qqBotConfigured)
    var botCfg = ApprovalNotifyConfig()
    botCfg.qqEnabled = true
    botCfg.qqMode = "official"
    botCfg.qqBotAppId = "123456"
    botCfg.qqBotAppSecret = "test-secret-value"
    botCfg.qqBotOpenId = "useropenid001"
    botCfg.qqBotAddLink = "https://q.qq.com/example-bot"
    botCfg.qqWebhookUrl = "https://example.com/qq"
    check("official config ready + webhook kept",
          botCfg.qqReady && botCfg.qqBotConfigured
            && botCfg.qqWebhookUrl == "https://example.com/qq")
    let botRoundtrip = try! JSONDecoder().decode(
      ApprovalNotifyFile.self,
      from: JSONEncoder().encode(ApprovalNotifyFile(config: botCfg, sent: [:])))
    check("bot config roundtrip",
          botRoundtrip.config.qqModeNormalized == "official"
            && botRoundtrip.config.qqBotAddLink == "https://q.qq.com/example-bot"
            && botRoundtrip.config.qqWebhookUrl == "https://example.com/qq")

    // Sender dispatch: official mode sends desensitized card text
    let dispatched = await ApprovalNotifySender.send(
      channel: .qq, config: botCfg, card: card, reminder: false,
      nowMs: now, qqBotClient: bot)
    check("sender official dispatch ok", dispatched.ok)
    if let last = box.all().last(where: { $0.path.hasPrefix("/v2/users/useropenid001") }) {
      let obj = (try? JSONSerialization.jsonObject(
        with: Data(last.body.utf8))) as? [String: Any]
      let content = obj?["content"] as? String ?? ""
      check("sender official content desensitized",
            content.contains("成员乙") && !content.contains("example.com")
              && content.contains("[链接已隐藏]"))
    } else { check("sender official request present", false) }

    // ---- 1.13.9 account-page approval monitor (pure logic) ----
    check("old config monitor defaults on",
          oldFile.config.monitorAccountPageApprovals)
    var monitorOff = ApprovalNotifyConfig()
    monitorOff.monitorAccountPageApprovals = false
    let monitorRoundtrip = try! JSONDecoder().decode(
      ApprovalNotifyFile.self,
      from: JSONEncoder().encode(
        ApprovalNotifyFile(config: monitorOff, sent: [:])))
    check("monitor off roundtrip",
          !monitorRoundtrip.config.monitorAccountPageApprovals)
    let fp1 = AccountApprovalMonitorCore.fingerprint(
      summary: "允许 Muse 打开直接连接 example.com 吗？",
      options: ["允许", "拒绝"], container: "账号页面")
    let fp2 = AccountApprovalMonitorCore.fingerprint(
      summary: "  允许 Muse 打开直接连接   example.com 吗？ ",
      options: ["允许", "拒绝"], container: "账号页面")
    let fp3 = AccountApprovalMonitorCore.fingerprint(
      summary: "允许 Muse 发送文件吗？",
      options: ["允许", "拒绝"], container: "账号页面")
    check("fingerprint stable under whitespace", fp1 == fp2)
    check("fingerprint differs per card", fp1 != fp3)
    check("fingerprint empty is pending",
          AccountApprovalMonitorCore.fingerprint(
            summary: "", options: [], container: "") == "pending")
    let obs = AccountApprovalObservation(
      accountId: "acc7", accountAlias: "成员庚", fingerprint: fp1,
      summary: "确认卡等待处理（账号页面）", options: ["允许", "拒绝"],
      container: "账号页面", firstSeenMs: t0, lastSeenMs: t0,
      probeSource: "warm")
    check("account card key/cardId shape",
          obs.key == "account:acc7:\(fp1)"
            && obs.cardId == "account:acc7:-:\(fp1)")
    check("suppressed while structured card waits",
          AccountApprovalMonitorCore.visibleObservations(
            [obs], structuredAccountIds: ["acc7"]).isEmpty)
    check("visible when no structured card",
          AccountApprovalMonitorCore.visibleObservations(
            [obs], structuredAccountIds: ["acc1"]).count == 1)
    check("rapid disappear + autoApprove suspected",
          AccountApprovalMonitorCore.disappearKind(
            firstSeenMs: t0, goneMs: t0 + 3_000,
            autoApproveEnabled: true) == .suspectedAutoApprove)
    check("rapid disappear without autoApprove unknown",
          AccountApprovalMonitorCore.disappearKind(
            firstSeenMs: t0, goneMs: t0 + 3_000,
            autoApproveEnabled: false) == .rapidUnknown)
    check("slow disappear normal",
          AccountApprovalMonitorCore.disappearKind(
            firstSeenMs: t0, goneMs: t0 + 300_000,
            autoApproveEnabled: true) == .normal)
    check("cold wake interval gate",
          AccountApprovalMonitorCore.nextColdWake(
            eligibleIds: ["a", "b"], cursor: 0,
            lastWakeMs: t0, nowMs: t0 + 30_000) == nil)
    let wake1 = AccountApprovalMonitorCore.nextColdWake(
      eligibleIds: ["a", "b"], cursor: 0,
      lastWakeMs: t0, nowMs: t0 + 60_000)
    check("cold wake picks first + advances",
          wake1?.accountId == "a" && wake1?.nextCursor == 1)
    let wake2 = AccountApprovalMonitorCore.nextColdWake(
      eligibleIds: ["a", "b"], cursor: wake1?.nextCursor ?? 0,
      lastWakeMs: t0 + 60_000, nowMs: t0 + 120_000)
    check("cold wake round-robin", wake2?.accountId == "b")
    check("cold wake none eligible",
          AccountApprovalMonitorCore.nextColdWake(
            eligibleIds: [], cursor: 0, lastWakeMs: 0, nowMs: t0) == nil)
    check("destructive option labels",
          AccountApprovalMonitorCore.isDestructiveOption("拒绝")
            && AccountApprovalMonitorCore.isDestructiveOption("Deny")
            && !AccountApprovalMonitorCore.isDestructiveOption("允许"))
    let accountCard = ApprovalCardNotice(
      key: obs.key, account: "成员庚", kindLabel: "账号页面",
      container: "账号页面",
      summary: "打开 https://example.com/secret 并继续",
      sinceMs: t0, accountId: "acc7", sourceKind: "account")
    let accountText = ApprovalNotifyCore.messageText(
      accountCard, nowMs: t0, reminder: false)
    check("account page message source + mac-only",
          accountText.contains("成员庚")
            && accountText.contains("账号页面")
            && accountText.contains("手机审批页仅显示、不能代批")
            && !accountText.contains("example.com"))

    listener.cancel()

    print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
    exit(failures == 0 ? 0 : 1)
  }
}
