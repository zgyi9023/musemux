import CryptoKit
import Darwin
import Foundation
import Network

/// Built-in LAN HTTP server (hosting mobile PWA + `/api/rpc`) and optional
/// remote E2EE WebSocket Relay client (Cloudflare Worker / custom WSS).
final class RelayService: @unchecked Sendable {
  typealias RpcHandler = @MainActor (_ method: String, _ params: [String: Any], _ caller: RelayCaller) async -> (ok: Bool, data: Any?, error: String?)
  typealias StateChangeHandler = @MainActor (_ state: RelayState) -> Void
  typealias BoundDeviceEventHandler = @MainActor (_ event: BoundDeviceEvent) -> Void

  // Bound-device pairing/session state (docs/remote-relay.md §5–§6).
  // All queue-confined like the rest of this class.
  private struct PairSession {
    var pt: Data
    var manualCode: String
    var expiresAtMs: Int64
    var attempts: Int
    var payload: String
  }
  private struct PendingConfirm {
    var deviceId: String
    var idPub: String
    var deviceName: String
    var platform: String
    var sas: String
    var kC2H: SymmetricKey
    var kH2C: SymmetricKey
    var expiresAtMs: Int64
  }
  private struct BoundSession {
    var deviceId: String
    var kC2H: SymmetricKey
    var kH2C: SymmetricKey
    var recvSeq: UInt64 = 0
    var sendSeq: UInt64 = 0
    var createdAtMs: Int64
    var decryptFailures: Int = 0
    var generation = UUID()
  }

  private let queue = DispatchQueue(label: "com.lucaisgrowing.muse-switcher.relay", qos: .userInitiated)
  private var listener: NWListener?
  private var lanRestartTimer: DispatchSourceTimer?
  private var pathMonitor: NWPathMonitor?
  private var lastPathSatisfied: Bool = true
  private var lastPathSignature: String = ""
  private var config = RelayConfig()
  private var state = RelayState.idle()
  // Non-blocking mirrors for main-thread readers. The relay queue can
  // block for as long as a Keychain prompt waits for the user (ad-hoc
  // signature changes re-prompt for the host identity); queue.sync
  // from the 2s bound-event tick then froze the whole UI + dispatch
  // API. Getters return the mirror and refresh it asynchronously.
  private let cacheLock = NSLock()
  private var cachedState = RelayState.idle()
  private var cachedHasBoundSessions = false
  private var cachedRemoteConnected = false

  private func refreshCacheLocked() {
    cacheLock.lock()
    cachedState = state
    cachedHasBoundSessions = !boundSessions.isEmpty
    cachedRemoteConnected = state.remoteConnected && wsTask != nil
    cacheLock.unlock()
  }
  private let rpcHandler: RpcHandler
  private let onStateChange: StateChangeHandler
  private let onBoundDeviceEvent: BoundDeviceEventHandler
  private let mobileDistDir: URL

  // Remote WSS E2EE client state
  private var wsSession: URLSession?
  private var wsTask: URLSessionWebSocketTask?
  private var wsPingTimer: DispatchSourceTimer?
  private var wsReconnectTimer: DispatchSourceTimer?
  private var wsWakeTimer: DispatchSourceTimer?
  private var wsActiveGen: Int = 0
  private var wsLastRecvAtMs: Int64 = 0
  private var wsDisconnectHandledGen: Int = -1
  private var isSystemSleeping: Bool = false
  private var wsUsingLegacyV1Worker: Bool = false
  private var wsReconnectAttempt: Int = 0
  private var wsConnectedLoggedGen: Int = -1
  private let relayLogLock = NSLock()

  /// Append-only relay diagnostic log (structural only: event, reason,
  /// attempt — never URLs, tokens, room ids or frame content). Before
  /// 1.13.1 the Mac kept no relay log at all, so reconnect frequency
  /// and causes were undiagnosable after the fact.
  private func relayLog(_ line: String) {
    relayLogLock.lock(); defer { relayLogLock.unlock() }
    let dir: URL
    if let override = ProcessInfo.processInfo
      .environment["MUSE_SWITCHER_DATA_DIR"], !override.isEmpty {
      dir = URL(fileURLWithPath: override, isDirectory: true)
    } else {
      dir = FileManager.default.urls(
        for: .applicationSupportDirectory, in: .userDomainMask).first!
        .appendingPathComponent("MuseSwitcher", isDirectory: true)
    }
    let url = dir.appendingPathComponent("relay.log")
    if let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
       let size = attrs[.size] as? Int, size > 1_048_576 {
      try? FileManager.default.removeItem(at: url)
    }
    let stamp = ISO8601DateFormatter().string(from: Date())
    let data = Data("\(stamp) [relay] \(line)\n".utf8)
    if let fh = try? FileHandle(forWritingTo: url) {
      defer { try? fh.close() }
      _ = try? fh.seekToEnd()
      try? fh.write(contentsOf: data)
    } else {
      try? FileManager.default.createDirectory(
        at: dir, withIntermediateDirectories: true)
      try? data.write(to: url)
      try? FileManager.default.setAttributes(
        [.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
  }
  private var seenE2eeReplayKeys: [String: Int64] = [:]

  // Bound-device state
  private var hostIdentity: P256.Signing.PrivateKey?
  private var pairSession: PairSession?
  private var pendingConfirm: PendingConfirm?
  private var boundSessions: [String: BoundSession] = [:]
  // 1.13.5 LAN-direct bound sessions: registered devices that did the
  // hs.hello handshake over the LAN HTTP server. Separate from relay
  // boundSessions so a relay WS drop never kills a LAN approval
  // session (and vice versa); cleared on config apply/stop/revoke.
  private var lanBoundSessions: [String: BoundSession] = [:]
  /// --remote-selftest only: auto-register the first LAN handshake
  /// device (throwaway data dir; the emulator identity cannot be
  /// known ahead of time). Never set in a normal launch.
  var lanSelfTestAutoRegister = false
  private var allowSyncedGen: Int = -1

  init(
    mobileDistDir: URL,
    rpcHandler: @escaping RpcHandler,
    onStateChange: @escaping StateChangeHandler,
    onBoundDeviceEvent: @escaping BoundDeviceEventHandler = { _ in }
  ) {
    self.mobileDistDir = mobileDistDir
    self.rpcHandler = rpcHandler
    self.onStateChange = onStateChange
    self.onBoundDeviceEvent = onBoundDeviceEvent
  }

  func currentState() -> RelayState {
    queue.async { [weak self] in self?.refreshCacheLocked() }
    cacheLock.lock(); defer { cacheLock.unlock() }
    return cachedState
  }

  func applyConfig(_ newConfig: RelayConfig) {
    queue.async { [weak self] in
      guard let self else { return }
      self.stopLocked()
      self.clearBoundTransientLocked(clearPairSession: true)
      self.config = newConfig
      self.state = RelayState.idle(port: newConfig.port)
      guard newConfig.enabled else {
        self.publishStateLocked()
        return
      }
      // Host identity is created lazily on first manual enable only;
      // while remote is off the Keychain is never touched.
      var identityStatus: OSStatus = errSecSuccess
      if self.hostIdentity == nil {
        let loaded = HostIdentityStore.loadOrCreate()
        self.hostIdentity = loaded.key
        identityStatus = loaded.status
      }
      if let identity = self.hostIdentity {
        self.state.hostDeviceId = RemoteCrypto.deviceId(
          forIdPubDer: identity.publicKey.derRepresentation)
      } else {
        self.state.error = "无法访问钥匙串保存主机身份密钥（OSStatus \(identityStatus)），Android 设备绑定暂不可用（旧版扫码不受影响）；如弹出钥匙串授权请点「始终允许」"
      }
      self.startPathMonitorLocked()
      self.startLanServerLocked()
      if !newConfig.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        self.startRemoteWsLocked()
      }
      self.publishStateLocked()
    }
  }

  func stop() {
    queue.async { [weak self] in
      guard let self else { return }
      self.stopLocked()
      self.clearBoundTransientLocked(clearPairSession: true)
      self.state = RelayState.idle(port: self.config.port)
      self.publishStateLocked()
    }
  }

  /// Called when macOS is about to sleep (e.g. laptop lid closed): cleanly close the remote WS
  /// so Cloudflare Worker drops the host immediately instead of leaving a half-open zombie socket.
  func handleSystemSleep() {
    queue.async { [weak self] in
      guard let self, self.config.enabled else { return }
      self.isSystemSleeping = true
      self.wsWakeTimer?.cancel()
      self.wsWakeTimer = nil
      self.tearDownRemoteWsLocked()
      self.state.remoteConnected = false
      self.state.connectedPeers = 0
      self.publishStateLocked()
    }
  }

  /// Called when macOS wakes from sleep (e.g. laptop lid opened): wait briefly for Wi-Fi/DHCP,
  /// revive the LAN listener if needed, refresh LAN IPs, and immediately reconnect the remote WS.
  func handleSystemWake() {
    queue.async { [weak self] in
      guard let self, self.config.enabled else { return }
      self.isSystemSleeping = false
      self.wsWakeTimer?.cancel()
      let timer = DispatchSource.makeTimerSource(queue: self.queue)
      timer.schedule(deadline: .now() + 1.5)
      timer.setEventHandler { [weak self] in
        guard let self, self.config.enabled, !self.isSystemSleeping else { return }
        self.wsWakeTimer = nil
        self.refreshLanAddressesLocked()
        if !self.state.running || self.listener == nil {
          self.restartLanServerLocked()
        }
        if !self.config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          self.forceReconnectRemoteWsLocked(delaySeconds: 0.2)
        }
      }
      self.wsWakeTimer = timer
      timer.resume()
    }
  }

  /// Called on screen unlock/wake: only reconnects if LAN listener is down or remote WS is disconnected/stale.
  func ensureConnectedOnScreenWake() {
    queue.async { [weak self] in
      guard let self, self.config.enabled else { return }
      self.isSystemSleeping = false
      self.refreshLanAddressesLocked()
      if !self.state.running || self.listener == nil {
        self.restartLanServerLocked()
      }
      let hasRemote = !self.config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      guard hasRemote else { return }
      let stale = self.wsLastRecvAtMs > 0 && (nowMs() - self.wsLastRecvAtMs > 20_000)
      if !self.state.remoteConnected || stale {
        self.forceReconnectRemoteWsLocked(delaySeconds: 0.4)
      }
    }
  }

  private func stopLocked() {
    isSystemSleeping = false
    wsWakeTimer?.cancel()
    wsWakeTimer = nil
    lanRestartTimer?.cancel()
    lanRestartTimer = nil
    pathMonitor?.cancel()
    pathMonitor = nil
    lastPathSignature = ""
    tearDownRemoteWsLocked()
    listener?.stateUpdateHandler = nil
    listener?.newConnectionHandler = nil
    listener?.cancel()
    listener = nil
  }

  private func tearDownRemoteWsLocked() {
    clearBoundTransientLocked(clearPairSession: false)
    wsActiveGen += 1
    wsPingTimer?.cancel()
    wsPingTimer = nil
    wsReconnectTimer?.cancel()
    wsReconnectTimer = nil
    wsTask?.cancel(with: .normalClosure, reason: nil)
    wsTask = nil
    wsSession?.invalidateAndCancel()
    wsSession = nil
  }

  private func startPathMonitorLocked() {
    pathMonitor?.cancel()
    let mon = NWPathMonitor()
    mon.pathUpdateHandler = { [weak self] path in
      guard let self, self.config.enabled, !self.isSystemSleeping else { return }
      let satisfied = (path.status == .satisfied)
      let ifaces = path.availableInterfaces.map { "\($0.name):\($0.type)" }.joined(separator: ",")
      let ips = Self.discoverLanIPv4Addresses().joined(separator: ",")
      let sig = "\(satisfied)|\(ifaces)|\(ips)"
      let wasSatisfied = self.lastPathSatisfied
      let prevSig = self.lastPathSignature
      self.lastPathSatisfied = satisfied
      self.lastPathSignature = sig

      if !satisfied {
        if self.state.remoteConnected {
          self.tearDownRemoteWsLocked()
          self.state.remoteConnected = false
          self.state.connectedPeers = 0
          self.state.error = "网络已断开，等待网络恢复后自动重连…"
          self.publishStateLocked()
        }
        return
      }

      self.refreshLanAddressesLocked()
      if !self.state.running || self.listener == nil {
        self.restartLanServerLocked()
      }

      let hasRemote = !self.config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
      guard hasRemote else { return }
      // 1.13.1: an interface/IP signature change alone used to force a
      // full teardown+reconnect even when the socket was healthy.
      // NWPathMonitor fires for VPN/Tailscale interface churn, IPv6
      // changes and Wi-Fi roaming, so the phone saw constant
      // reconnects and bound sessions were dropped each time. Only
      // reconnect when the path was down, the socket is disconnected,
      // or it is actually stale (no frame for 50s, matching the ping
      // watchdog); a signature change on a live socket is just logged
      // (LAN addresses above are already refreshed).
      let stale = self.wsLastRecvAtMs > 0 && (nowMs() - self.wsLastRecvAtMs > 50_000)
      let changed = !prevSig.isEmpty && prevSig != sig
      if !wasSatisfied || !self.state.remoteConnected || stale {
        self.relayLog("path-change reconnect wasSatisfied=\(wasSatisfied) connected=\(self.state.remoteConnected) stale=\(stale) changed=\(changed)")
        self.forceReconnectRemoteWsLocked(delaySeconds: 0.8)
      } else if changed {
        self.relayLog("path-change ignored (socket healthy)")
      }
    }
    mon.start(queue: queue)
    pathMonitor = mon
  }

  private func refreshLanAddressesLocked() {
    let portVal = UInt16(clamping: max(1024, min(65535, config.port)))
    let ips = Self.discoverLanIPv4Addresses()
    let urls = ips.map { "http://\($0):\(portVal)" }
    let nextUrls = urls.isEmpty ? ["http://127.0.0.1:\(portVal)"] : urls
    if state.lanUrls != nextUrls {
      state.lanUrls = nextUrls
      if let primary = nextUrls.first {
        state.pairUrl = "\(primary)/#pair=\(config.token)"
      }
      state.remotePairUrl = buildRemotePairUrlLocked()
      publishStateLocked()
    }
  }

  private func restartLanServerLocked() {
    lanRestartTimer?.cancel()
    lanRestartTimer = nil
    listener?.stateUpdateHandler = nil
    listener?.newConnectionHandler = nil
    listener?.cancel()
    listener = nil
    startLanServerLocked()
  }

  private func publishStateLocked() {
    refreshCacheLocked()
    let snap = state
    let cb = onStateChange
    DispatchQueue.main.async {
      cb(snap)
    }
  }

  // MARK: - LAN IP Discovery

  static func discoverLanIPv4Addresses() -> [String] {
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return [] }
    defer { freeifaddrs(ifaddr) }

    var ranked: [(score: Int, ip: String)] = []
    var seen = Set<String>()
    var ptr: UnsafeMutablePointer<ifaddrs>? = first
    while let cur = ptr {
      let flags = Int32(cur.pointee.ifa_flags)
      let isUp = (flags & IFF_UP) != 0
      let isLoop = (flags & IFF_LOOPBACK) != 0
      if isUp && !isLoop, let addr = cur.pointee.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) {
        var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
          let ip = String(cString: host)
          let name = String(cString: cur.pointee.ifa_name)
          if !ip.hasPrefix("169.254.") && !ip.hasPrefix("127.") && !seen.contains(ip) {
            seen.insert(ip)
            var score = 50
            if name == "en0" { score = 100 }
            else if name == "en1" { score = 95 }
            else if ip.hasPrefix("100.") { score = 88 } // Tailscale / CGNAT
            else if ip.hasPrefix("192.168.") { score = 85 }
            else if ip.hasPrefix("10.") { score = 80 }
            else if name.hasPrefix("en") { score = 75 }
            ranked.append((score, ip))
          }
        }
      }
      ptr = cur.pointee.ifa_next
    }
    ranked.sort { $0.score > $1.score }
    return ranked.map { $0.ip }
  }

  private func buildRemotePairUrlLocked() -> String? {
    let rawRelay = config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !rawRelay.isEmpty else { return nil }
    let base = config.mobileBaseUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !base.isEmpty else { return nil } // 需自托管手机端页面后填写 mobileBaseUrl
    let normBase = base.hasSuffix("/") ? base : (base + "/")
    let encRelay = rawRelay.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? rawRelay
    let encRoom = config.roomId.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? config.roomId
    let encKey = config.e2eeKey.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? config.e2eeKey
    return "\(normBase)#relay=\(encRelay)&room=\(encRoom)&key=\(encKey)"
  }

  // MARK: - Bound Devices (Android pairing, e2ee2 sessions)

  private var hostIdPubB64: String? {
    hostIdentity.map { RemoteCrypto.b64urlEncode($0.publicKey.derRepresentation) }
  }

  private var hostDeviceIdStr: String? {
    hostIdentity.map {
      RemoteCrypto.deviceId(forIdPubDer: $0.publicKey.derRepresentation)
    }
  }

  private func clearBoundTransientLocked(clearPairSession: Bool) {
    boundSessions.removeAll()
    if clearPairSession { lanBoundSessions.removeAll() }
    pendingConfirm = nil
    if clearPairSession { pairSession = nil }
    state.pendingPairing = nil
    state.boundOnlineDeviceIds = []
    if clearPairSession {
      state.androidPairPayload = nil
      state.androidManualCode = nil
      state.androidPairExpiresAtMs = nil
    }
  }

  private func publishBoundOnlineLocked() {
    state.boundOnlineDeviceIds = boundSessions.keys.sorted()
    refreshCacheLocked()
  }

  private func emitBoundEvent(_ event: BoundDeviceEvent) {
    let cb = onBoundDeviceEvent
    DispatchQueue.main.async { cb(event) }
  }

  func isRemoteConnected() -> Bool {
    queue.async { [weak self] in self?.refreshCacheLocked() }
    cacheLock.lock(); defer { cacheLock.unlock() }
    return cachedRemoteConnected
  }

  func hasBoundSessions() -> Bool {
    queue.async { [weak self] in self?.refreshCacheLocked() }
    cacheLock.lock(); defer { cacheLock.unlock() }
    return cachedHasBoundSessions
  }

  /// Delete host identity (reset relay secrets): bound devices must
  /// re-pair against the fresh identity minted on next enable.
  func resetBoundIdentity() {
    queue.sync {
      HostIdentityStore.delete()
      hostIdentity = nil
      clearBoundTransientLocked(clearPairSession: true)
      state.hostDeviceId = nil
    }
  }

  /// Build the bare Android pairing payload (`musemux://pair?…`), which —
  /// unlike the legacy PWA QR — does not depend on mobileBaseUrl.
  /// Creates the one-time pairing session (128-bit pt, 5 min, 5 attempts).
  private func buildAndroidPairPayloadLocked() -> String? {
    guard config.enabled,
          let norm = Self.normalizeRelayBaseUrl(config.relayUrl),
          let identity = hostIdentity,
          let hostId = hostDeviceIdStr else { return nil }
    let pt = generateRandomBytes(16)
    let expSec = Int64(Date().timeIntervalSince1970) + 300
    let hfp = RemoteCrypto.fingerprint(forIdPubDer: identity.publicKey.derRepresentation)
    func enc(_ v: String) -> String {
      var allowed = CharacterSet.alphanumerics
      allowed.insert(charactersIn: "-._~")
      return v.addingPercentEncoding(withAllowedCharacters: allowed) ?? v
    }
    let payload = "musemux://pair?v=2&relay=\(enc(norm.httpBase))&room=\(enc(config.roomId))"
      + "&host=\(enc(hostId))&hfp=\(hfp)&pt=\(RemoteCrypto.b64urlEncode(pt))&exp=\(expSec)"
    pairSession = PairSession(
      pt: pt,
      manualCode: RemoteCrypto.manualCode(pairingToken: pt),
      expiresAtMs: expSec * 1000,
      attempts: 0,
      payload: payload)
    pendingConfirm = nil
    state.pendingPairing = nil
    state.androidPairPayload = payload
    state.androidManualCode = RemoteCrypto.groupedManualCode(pairSession!.manualCode)
    state.androidPairExpiresAtMs = expSec * 1000
    state.hostDeviceId = hostId
    return payload
  }

  /// UI: "添加 Android 设备". Returns an error string, or nil on success
  /// (payload/manual code then visible in RelayState for the QR card).
  func startAndroidPairing() -> String? {
    queue.sync {
      guard config.enabled else { return "请先开启手机互联" }
      guard !config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
        return "请先填写并保存公网中继地址"
      }
      var identityStatus: OSStatus = errSecSuccess
      if hostIdentity == nil {
        let loaded = HostIdentityStore.loadOrCreate()
        hostIdentity = loaded.key
        identityStatus = loaded.status
      }
      guard hostIdentity != nil else {
        return "无法访问钥匙串保存主机身份密钥（OSStatus \(identityStatus)），Android 设备绑定暂不可用；如弹出钥匙串授权请点「始终允许」"
      }
      guard state.remoteConnected, wsTask != nil else {
        return "公网中继尚未连接成功，连接后再添加设备（请检查中继地址；workers.dev 的 WebSocket 可能被账号策略拦截，建议绑自定义域名）"
      }
      guard buildAndroidPairPayloadLocked() != nil else {
        return "中继地址格式无效，无法生成配对码"
      }
      publishStateLocked()
      return nil
    }
  }

  func cancelAndroidPairing() {
    queue.sync {
      if let pending = pendingConfirm {
        sendPairErrorLocked(deviceId: pending.deviceId, code: "pair_rejected",
                            message: "配对已在电脑端取消", id: nil)
      }
      pairSession = nil
      pendingConfirm = nil
      state.androidPairPayload = nil
      state.androidManualCode = nil
      state.androidPairExpiresAtMs = nil
      state.pendingPairing = nil
      publishStateLocked()
    }
  }

  /// UI: user compared SAS codes and confirmed binding on this Mac.
  /// Registers the device, issues its per-device relay token via
  /// relay-control allow+promote, then delivers the token inside e2ee2.
  func confirmPendingPairing() -> String? {
    queue.sync {
      guard let pending = pendingConfirm else { return "没有等待确认的配对" }
      guard nowMs() <= pending.expiresAtMs else {
        pendingConfirm = nil
        pairSession = nil
        state.pendingPairing = nil
        state.androidPairPayload = nil
        state.androidManualCode = nil
        state.androidPairExpiresAtMs = nil
        publishStateLocked()
        return "配对已超时，请重新生成配对码"
      }
      guard wsTask != nil, state.remoteConnected else {
        return "公网中继已断开，无法完成绑定，请重连后重新配对"
      }
      let token = RemoteCrypto.b64urlEncode(generateRandomBytes(32))
      let tokenHash = RemoteCrypto.sha256Hex(Data(token.utf8))
      let now = nowMs()
      let existing = config.devices.first(where: { $0.deviceId == pending.deviceId })
      let record = BoundRelayDevice(
        deviceId: pending.deviceId,
        idPub: pending.idPub,
        deviceName: pending.deviceName,
        platform: pending.platform,
        createdAtMs: existing?.createdAtMs ?? now,
        lastSeenAtMs: now,
        scope: "dispatch",
        relayTokenHash: tokenHash)
      config.devices.removeAll { $0.deviceId == pending.deviceId }
      config.devices.append(record)
      config.pairFailedAttempts = 0
      emitBoundEvent(.registered(record))
      emitBoundEvent(.pairFailedAttempts(0))

      sendRelayControlLocked(op: "allow", device: pending.deviceId, tokenHash: tokenHash)
      sendRelayControlLocked(op: "promote", device: pending.deviceId, tokenHash: nil)

      boundSessions[pending.deviceId] = BoundSession(
        deviceId: pending.deviceId, kC2H: pending.kC2H, kH2C: pending.kH2C,
        createdAtMs: now)
      let hostName = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
      let appVersion = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? ""
      sendBoundInnerLocked(deviceId: pending.deviceId, inner: [
        "kind": "pair.accepted",
        "deviceRelayToken": token,
        "hostName": hostName,
        "appVersion": appVersion,
      ])

      pendingConfirm = nil
      pairSession = nil
      state.pendingPairing = nil
      state.androidPairPayload = nil
      state.androidManualCode = nil
      state.androidPairExpiresAtMs = nil
      publishBoundOnlineLocked()
      publishStateLocked()
      return nil
    }
  }

  func rejectPendingPairing() -> String? {
    queue.sync {
      guard let pending = pendingConfirm else { return "没有等待确认的配对" }
      sendPairErrorLocked(deviceId: pending.deviceId, code: "pair_rejected",
                          message: "电脑端已拒绝本次绑定", id: nil)
      pendingConfirm = nil
      pairSession = nil
      state.pendingPairing = nil
      state.androidPairPayload = nil
      state.androidManualCode = nil
      state.androidPairExpiresAtMs = nil
      publishStateLocked()
      return nil
    }
  }

  /// Revoke one bound device. Returns true when the relay-control revoke
  /// was sent over a live host socket; false means the caller should queue
  /// it in pendingRelayRevokes for the next connection. Either way the
  /// local registry/session are dropped immediately, so hs.hello from the
  /// old token is refused here even before the relay forgets the allow.
  func revokeBoundDevice(_ deviceId: String) -> Bool {
    queue.sync {
      config.devices.removeAll { $0.deviceId == deviceId }
      boundSessions.removeValue(forKey: deviceId)
      lanBoundSessions.removeValue(forKey: deviceId)
      if pendingConfirm?.deviceId == deviceId {
        pendingConfirm = nil
        state.pendingPairing = nil
      }
      var sent = false
      if wsTask != nil, state.remoteConnected {
        sendRelayControlLocked(op: "revoke", device: deviceId, tokenHash: nil)
        sent = true
      }
      publishBoundOnlineLocked()
      publishStateLocked()
      return sent
    }
  }

  /// Push an e2ee2 event frame to every live bound session (§7.1).
  func sendBoundEvent(event: String, data: [String: Any]) {
    queue.async { [weak self] in
      guard let self else { return }
      for deviceId in Array(self.boundSessions.keys) {
        self.sendBoundInnerLocked(deviceId: deviceId, inner: [
          "kind": "event", "event": event, "data": data,
        ])
      }
    }
  }

  /// Sign a host message (1.13.7 phone-logout commands) with the host
  /// identity key. Async on the relay queue so a Keychain prompt can
  /// never freeze the UI; completion gets base64url DER or nil.
  func signHostMessage(_ text: String, completion: @escaping @Sendable (String?) -> Void) {
    queue.async { [weak self] in
      guard let self else { completion(nil); return }
      if self.hostIdentity == nil {
        self.hostIdentity = HostIdentityStore.loadOrCreate().key
      }
      guard let identity = self.hostIdentity,
            let sig = try? identity.signature(for: Data(text.utf8))
      else { completion(nil); return }
      completion(RemoteCrypto.b64urlEncode(sig.derRepresentation))
    }
  }

  private func sendWsJsonLocked(_ obj: [String: Any]) {
    guard let task = wsTask,
          let data = try? JSONSerialization.data(withJSONObject: obj),
          let text = String(data: data, encoding: .utf8) else { return }
    task.send(.string(text)) { _ in }
  }

  private func sendRelayControlLocked(op: String, device: String, tokenHash: String?) {
    var frame: [String: Any] = [
      "type": "relay-control", "op": op, "device": device,
      "id": "ctl_\(UUID().uuidString.prefix(8))",
    ]
    if let tokenHash { frame["tokenHash"] = tokenHash }
    sendWsJsonLocked(frame)
  }

  /// On each fresh host connection, re-register device allows (relay may
  /// have been redeployed / room reset) and flush queued revokes.
  private func syncRelayAllowsLocked(gen: Int) {
    guard allowSyncedGen != gen, wsTask != nil else { return }
    allowSyncedGen = gen
    if !config.pendingRelayRevokes.isEmpty {
      for deviceId in config.pendingRelayRevokes {
        sendRelayControlLocked(op: "revoke", device: deviceId, tokenHash: nil)
      }
      config.pendingRelayRevokes = []
      emitBoundEvent(.pendingRevokesFlushed)
    }
    for device in config.devices
    where device.relayTokenHash.count == 64
      && device.relayTokenHash.allSatisfy({ $0.isHexDigit && !$0.isUppercase }) {
      sendRelayControlLocked(op: "allow", device: device.deviceId,
                             tokenHash: device.relayTokenHash)
    }
  }

  private func sendPairErrorLocked(deviceId: String, code: String, message: String, id: String?) {
    var frame: [String: Any] = [
      "v": 2, "type": "pair", "phase": "error",
      "code": code, "message": message, "to": deviceId,
    ]
    if let hostId = hostDeviceIdStr { frame["from"] = hostId }
    if let id { frame["id"] = id }
    sendWsJsonLocked(frame)
  }

  /// Seal one inner JSON object to a bound session; allocates the next
  /// h2c seq on the relay queue so nonces never repeat within a session.
  private func sendBoundInnerLocked(deviceId: String, inner: [String: Any]) {
    guard var session = boundSessions[deviceId],
          let hostId = hostDeviceIdStr else { return }
    if session.sendSeq >= 10_000 || nowMs() - session.createdAtMs > 3_600_000 {
      boundSessions.removeValue(forKey: deviceId)
      sendRelayControlLocked(op: "kick", device: deviceId, tokenHash: nil)
      publishBoundOnlineLocked()
      publishStateLocked()
      return
    }
    session.sendSeq += 1
    boundSessions[deviceId] = session
    var payload = inner
    let frameId = (inner["id"] as? String) ?? "m_\(UUID().uuidString.prefix(12))"
    payload["id"] = frameId
    payload["dir"] = "h2c"
    payload["roomId"] = config.roomId
    payload["seq"] = Int(session.sendSeq)
    if payload["ts"] == nil { payload["ts"] = nowMs() }
    guard let plain = try? JSONSerialization.data(withJSONObject: payload),
          let sealed = RemoteCrypto.sealFrame(
            plaintext: plain, key: session.kH2C, seq: session.sendSeq,
            roomId: config.roomId, from: hostId, to: deviceId, id: frameId)
    else { return }
    sendWsJsonLocked([
      "v": 2, "type": "e2ee2", "id": frameId,
      "from": hostId, "to": deviceId,
      "iv": sealed.iv, "ct": sealed.ct,
    ])
  }

  // MARK: pair / hs handshake frames

  private func handlePairFrameLocked(_ obj: [String: Any]) {
    let phase = (obj["phase"] as? String) ?? ""
    let frameId = obj["id"] as? String
    guard phase == "hello" || phase == "hs.hello",
          let deviceId = obj["deviceId"] as? String,
          deviceId.count >= 16, deviceId.count <= 64,
          let idPub = obj["idPub"] as? String,
          let ephPub = obj["ephPub"] as? String,
          let nonceC = obj["nonceC"] as? String,
          let sigB64 = obj["sig"] as? String,
          let tsNum = obj["ts"] as? NSNumber
    else {
      if let deviceId = obj["deviceId"] as? String {
        sendPairErrorLocked(deviceId: deviceId, code: "pair_bad_proof",
                            message: "握手帧不完整", id: frameId)
      }
      return
    }
    let ts = tsNum.int64Value
    guard abs(nowMs() - ts) <= 90_000 else {
      sendPairErrorLocked(deviceId: deviceId, code: "clock_skew",
                          message: "手机与电脑系统时间偏差超过 90 秒", id: frameId)
      return
    }
    guard let identity = hostIdentity, let hostId = hostDeviceIdStr,
          let hostIdPub = hostIdPubB64 else {
      sendPairErrorLocked(deviceId: deviceId, code: "pair_rejected",
                          message: "电脑端主机身份不可用", id: frameId)
      return
    }
    // Identity binding: deviceId must derive from the presented idPub,
    // and the hello must be signed by that identity key.
    guard let idPubDer = RemoteCrypto.b64urlDecode(idPub),
          RemoteCrypto.deviceId(forIdPubDer: idPubDer) == deviceId,
          let deviceKey = try? P256.Signing.PublicKey(derRepresentation: idPubDer),
          let sigDer = RemoteCrypto.b64urlDecode(sigB64),
          let signature = try? P256.Signing.ECDSASignature(derRepresentation: sigDer),
          deviceKey.isValidSignature(
            signature,
            for: Data(RemoteCrypto.helloSigningString(
              roomId: config.roomId, deviceId: deviceId, idPub: idPub,
              ephPub: ephPub, nonceC: nonceC, ts: ts).utf8)),
          let ephData = RemoteCrypto.b64urlDecode(ephPub), ephData.count == 65,
          let peerEph = try? P256.KeyAgreement.PublicKey(x963Representation: ephData),
          let nonceCData = RemoteCrypto.b64urlDecode(nonceC), nonceCData.count == 16
    else {
      sendPairErrorLocked(deviceId: deviceId, code: "identity_mismatch",
                          message: "设备身份校验失败", id: frameId)
      return
    }

    let deviceName = String(((obj["deviceName"] as? String) ?? "Android 设备")
      .trimmingCharacters(in: .whitespacesAndNewlines)
      .filter { !$0.isNewline && ($0.asciiValue ?? 32) >= 32 }
      .prefix(64))
    let platform = String(((obj["platform"] as? String) ?? "android")
      .trimmingCharacters(in: .whitespacesAndNewlines).prefix(32))

    if phase == "hs.hello" {
      guard let record = config.devices.first(where: { $0.deviceId == deviceId }) else {
        sendPairErrorLocked(deviceId: deviceId, code: "device_revoked",
                            message: "该设备未绑定或已被撤销，请在电脑端重新添加", id: frameId)
        return
      }
      guard record.idPub == idPub else {
        sendPairErrorLocked(deviceId: deviceId, code: "identity_mismatch",
                            message: "设备身份与登记不一致", id: frameId)
        return
      }
      guard let keys = makeWelcomeLocked(
        phase: "hs.welcome", frameId: frameId, deviceId: deviceId, idPub: idPub,
        ephPubC: ephPub, nonceC: nonceC, peerEph: peerEph,
        identity: identity, hostId: hostId, hostIdPub: hostIdPub)
      else { return }
      boundSessions[deviceId] = BoundSession(
        deviceId: deviceId, kC2H: keys.c2h, kH2C: keys.h2c, createdAtMs: nowMs())
      if let idx = config.devices.firstIndex(where: { $0.deviceId == deviceId }) {
        config.devices[idx].lastSeenAtMs = nowMs()
      }
      emitBoundEvent(.seen(deviceId: deviceId, atMs: nowMs()))
      state.lastClientAtMs = nowMs()
      publishBoundOnlineLocked()
      publishStateLocked()
      return
    }

    // phase == "hello": one-time pairing proof (ptMac or manual code).
    guard var session = pairSession else {
      sendPairErrorLocked(deviceId: deviceId, code: "pair_expired",
                          message: "配对码不存在或已失效，请在电脑端重新生成", id: frameId)
      return
    }
    if nowMs() > session.expiresAtMs {
      pairSession = nil
      state.androidPairPayload = nil
      state.androidManualCode = nil
      state.androidPairExpiresAtMs = nil
      publishStateLocked()
      sendPairErrorLocked(deviceId: deviceId, code: "pair_expired",
                          message: "配对码已过期，请在电脑端重新生成", id: frameId)
      return
    }
    if let pending = pendingConfirm, pending.deviceId != deviceId {
      sendPairErrorLocked(deviceId: deviceId, code: "pair_rejected",
                          message: "电脑端正在确认另一台设备，请稍后再试", id: frameId)
      return
    }
    var proofOk = false
    if let ptMacB64 = obj["ptMac"] as? String,
       let got = RemoteCrypto.b64urlDecode(ptMacB64) {
      let expected = RemoteCrypto.pairingTokenMac(
        pt: session.pt, roomId: config.roomId, deviceId: deviceId,
        ephPub: ephPub, nonceC: nonceC)
      proofOk = RemoteCrypto.constantTimeEquals(got, expected)
    } else if let manual = obj["manualCode"] as? String {
      proofOk = RemoteCrypto.constantTimeEquals(
        Data(RemoteCrypto.normalizeManualCode(manual).utf8),
        Data(session.manualCode.utf8))
    }
    guard proofOk else {
      session.attempts += 1
      config.pairFailedAttempts += 1
      emitBoundEvent(.pairFailedAttempts(config.pairFailedAttempts))
      if session.attempts >= 5 {
        pairSession = nil
        state.androidPairPayload = nil
        state.androidManualCode = nil
        state.androidPairExpiresAtMs = nil
        publishStateLocked()
        sendPairErrorLocked(deviceId: deviceId, code: "pair_attempts_exceeded",
                            message: "配对尝试次数过多，配对码已作废", id: frameId)
      } else {
        pairSession = session
        sendPairErrorLocked(deviceId: deviceId, code: "pair_bad_proof",
                            message: "配对码不正确", id: frameId)
      }
      return
    }

    guard let keys = makeWelcomeLocked(
      phase: "welcome", frameId: frameId, deviceId: deviceId, idPub: idPub,
      ephPubC: ephPub, nonceC: nonceC, peerEph: peerEph,
      identity: identity, hostId: hostId, hostIdPub: hostIdPub)
    else { return }
    pendingConfirm = PendingConfirm(
      deviceId: deviceId, idPub: idPub,
      deviceName: deviceName.isEmpty ? "Android 设备" : deviceName,
      platform: platform.isEmpty ? "android" : platform,
      sas: keys.sas, kC2H: keys.c2h, kH2C: keys.h2c,
      expiresAtMs: min(session.expiresAtMs, nowMs() + 180_000))
    state.pendingPairing = RelayPendingPairing(
      deviceId: deviceId,
      deviceName: pendingConfirm!.deviceName,
      platform: pendingConfirm!.platform,
      sas: keys.sas,
      expiresAtMs: pendingConfirm!.expiresAtMs)
    state.lastClientAtMs = nowMs()
    publishStateLocked()
  }

  /// ECDH + welcome frame; returns session keys and the SAS code.
  private func makeWelcomeLocked(
    phase: String, frameId: String?, deviceId: String, idPub: String,
    ephPubC: String, nonceC: String, peerEph: P256.KeyAgreement.PublicKey,
    identity: P256.Signing.PrivateKey, hostId: String, hostIdPub: String
  ) -> (c2h: SymmetricKey, h2c: SymmetricKey, sas: String)? {
    let ephPriv = P256.KeyAgreement.PrivateKey()
    let ephPubH = RemoteCrypto.b64urlEncode(ephPriv.publicKey.x963Representation)
    let nonceH = RemoteCrypto.b64urlEncode(generateRandomBytes(16))
    guard let shared = try? ephPriv.sharedSecretFromKeyAgreement(with: peerEph)
    else { return nil }
    var sharedData = shared.withUnsafeBytes { Data($0) }
    if sharedData.count < 32 {
      sharedData = Data(count: 32 - sharedData.count) + sharedData
    } else if sharedData.count > 32 {
      sharedData = sharedData.suffix(32)
    }
    let transcript = RemoteCrypto.transcript(
      roomId: config.roomId, deviceId: deviceId, hostDeviceId: hostId,
      idPub: idPub, hostIdPub: hostIdPub,
      ephPubC: ephPubC, ephPubH: ephPubH, nonceC: nonceC, nonceH: nonceH)
    let keys = RemoteCrypto.sessionKeys(sharedSecret: sharedData, transcript: transcript)
    let ts = nowMs()
    guard let sig = try? identity.signature(
      for: Data(RemoteCrypto.welcomeSigningString(
        roomId: config.roomId, hostDeviceId: hostId, hostIdPub: hostIdPub,
        ephPub: ephPubH, nonceH: nonceH, ts: ts).utf8))
    else { return nil }
    var frame: [String: Any] = [
      "v": 2, "type": "pair", "phase": phase,
      "hostDeviceId": hostId, "hostIdPub": hostIdPub,
      "ephPub": ephPubH, "nonceH": nonceH, "ts": ts,
      "sig": RemoteCrypto.b64urlEncode(sig.derRepresentation),
      "from": hostId, "to": deviceId,
    ]
    if let frameId { frame["id"] = frameId }
    sendWsJsonLocked(frame)
    return (keys.c2h, keys.h2c, RemoteCrypto.sasCode(transcript: transcript))
  }

  // MARK: e2ee2 data frames

  private func handleE2ee2FrameLocked(_ obj: [String: Any]) {
    guard let frameId = obj["id"] as? String,
          let from = obj["from"] as? String,
          let to = obj["to"] as? String,
          let ivB64 = obj["iv"] as? String,
          let ctB64 = obj["ct"] as? String,
          let hostId = hostDeviceIdStr, to == hostId,
          var session = boundSessions[from]
    else { return }
    if nowMs() - session.createdAtMs > 3_600_000 || session.recvSeq >= 10_000 {
      boundSessions.removeValue(forKey: from)
      sendRelayControlLocked(op: "kick", device: from, tokenHash: nil)
      publishBoundOnlineLocked()
      publishStateLocked()
      return
    }
    guard let opened = RemoteCrypto.openFrame(
      ivB64: ivB64, ctB64: ctB64, key: session.kC2H,
      roomId: config.roomId, from: from, to: to, id: frameId)
    else {
      session.decryptFailures += 1
      if session.decryptFailures >= 5 {
        boundSessions.removeValue(forKey: from)
        sendRelayControlLocked(op: "kick", device: from, tokenHash: nil)
        publishBoundOnlineLocked()
        publishStateLocked()
      } else {
        boundSessions[from] = session
      }
      return
    }
    guard opened.seq > session.recvSeq,
          let req = try? JSONSerialization.jsonObject(with: opened.plaintext) as? [String: Any],
          (req["id"] as? String) == frameId,
          (req["dir"] as? String) == "c2h",
          (req["roomId"] as? String) == config.roomId,
          ((req["seq"] as? NSNumber)?.uint64Value) == opened.seq,
          let method = req["method"] as? String
    else { return }
    if let tsNum = req["ts"] as? NSNumber, abs(nowMs() - tsNum.int64Value) > 90_000 {
      session.recvSeq = opened.seq
      boundSessions[from] = session
      sendBoundInnerLocked(deviceId: from, inner: [
        "id": frameId, "ok": false,
        "error": "invalid_params: 请求时间戳偏差超过 90 秒，请检查手机与电脑系统时间",
      ])
      return
    }
    session.recvSeq = opened.seq
    session.decryptFailures = 0
    boundSessions[from] = session
    let generation = session.generation
    let params = (req["params"] as? [String: Any]) ?? [:]
    state.lastClientAtMs = nowMs()
    publishStateLocked()
    let handler = rpcHandler
    Task { @MainActor in
      let res = await handler(method, params, .boundDevice(id: from))
      var inner: [String: Any] = ["id": frameId, "ok": res.ok]
      if let d = res.data { inner["data"] = d }
      if let e = res.error { inner["error"] = e }
      self.queue.async {
        // Session replaced (re-handshake) meanwhile: the phone will
        // re-ask / reconcile via dispatchStatus instead of this reply.
        guard self.boundSessions[from]?.generation == generation else { return }
        self.sendBoundInnerLocked(deviceId: from, inner: inner)
      }
    }
  }


  // MARK: - LAN bound-device E2E (1.13.5 approval over LAN direct)
  //
  // The LAN HTTP channel itself is plaintext (token-authenticated,
  // private hosts only), so confirmation-card detail and decisions
  // never travel it in the clear: a registered bound device first
  // does the same signed hs.hello handshake as on the relay (channel
  // id "lan" instead of roomId), then sends relay.confirmations /
  // relay.decideConfirmation inside e2ee2 frames (P-256 ECDH +
  // AES-256-GCM, seq-derived nonce, AAD-bound). The decision itself
  // is additionally ECDSA-signed with a nonce (see AppController).
  // Plain token-only LAN callers keep the historical method set but
  // still cannot decide cards.

  /// Methods allowed inside a LAN E2E session. Deliberately narrower
  /// than the relay bound whitelist: approvals, login-state sync and
  /// (1.13.9) attachment upload + the final sends carrying them.
  static let lanBoundMethods: Set<String> = [
    "relay.hostInfo", "relay.confirmations", "relay.decideConfirmation",
    // 1.13.7: login-state sync pull exists ONLY here (LAN E2E). It is
    // deliberately absent from the relay bound whitelist, and
    // AppController rejects it for every non-LAN caller, so cookies
    // can never travel the public relay. Logout commands/acks carry
    // no cookie and are allowed on both bound channels.
    "relay.loginSyncPull", "relay.loginSyncCommands", "relay.loginSyncAck",
    // 1.13.9 remote attachments: chunk bytes and attachment-carrying
    // sends must never travel plaintext LAN, so they ride this E2E
    // session exactly like approval detail.
    "relay.attachmentBegin", "relay.attachmentChunk",
    "relay.attachmentStatus", "relay.attachmentFinish",
    "relay.attachmentAbort",
    // 1.13.11 media download bytes ride the LAN E2E session too.
    "relay.mediaInfo", "relay.mediaChunk",
    "relay.sendChat", "relay.sendGroup", "relay.dispatch",
  ]

  /// hs.hello over LAN HTTP. Returns (httpStatus, jsonObject).
  /// Caller (routeHttpRequest) has already checked the LAN bearer
  /// token; this additionally requires a registered bound device
  /// whose identity key signed the hello.
  private func handleLanHandshakeLocked(
    _ params: [String: Any]
  ) -> (status: String, payload: [String: Any]) {
    func fail(_ code: String, _ message: String)
      -> (status: String, payload: [String: Any])
    {
      relayLog("lan-handshake reject code=\(code)")
      return ("200 OK", ["ok": false, "error": "\(code): \(message)"])
    }
    guard config.enabled else {
      return fail("method_not_allowed", "手机互联未开启")
    }
    guard let deviceId = params["deviceId"] as? String,
          deviceId.count >= 16, deviceId.count <= 64,
          let idPub = params["idPub"] as? String,
          let ephPub = params["ephPub"] as? String,
          let nonceC = params["nonceC"] as? String,
          let sigB64 = params["sig"] as? String,
          let tsNum = params["ts"] as? NSNumber
    else {
      return fail("invalid_params", "局域网审批握手参数不完整")
    }
    let ts = tsNum.int64Value
    guard abs(nowMs() - ts) <= 90_000 else {
      return fail("clock_skew", "手机与电脑系统时间偏差超过 90 秒")
    }
    // Host identity may not be loaded yet if relay was enabled before
    // 1.13.5 LAN approval existed; load lazily like startAndroidPairing.
    if hostIdentity == nil {
      let loaded = HostIdentityStore.loadOrCreate()
      hostIdentity = loaded.key
      if loaded.key == nil {
        return fail(
          "pair_rejected",
          "无法访问钥匙串保存主机身份密钥（OSStatus \(loaded.status)）；如弹出钥匙串授权请点「始终允许」")
      }
    }
    guard let identity = hostIdentity, let hostId = hostDeviceIdStr,
          let hostIdPub = hostIdPubB64
    else {
      return fail("pair_rejected", "电脑端主机身份不可用")
    }
    guard let idPubDer = RemoteCrypto.b64urlDecode(idPub),
          RemoteCrypto.deviceId(forIdPubDer: idPubDer) == deviceId,
          let deviceKey = try? P256.Signing.PublicKey(derRepresentation: idPubDer),
          let sigDer = RemoteCrypto.b64urlDecode(sigB64),
          let signature = try? P256.Signing.ECDSASignature(derRepresentation: sigDer),
          deviceKey.isValidSignature(
            signature,
            for: Data(RemoteCrypto.helloSigningString(
              roomId: RemoteCrypto.lanChannelId, deviceId: deviceId,
              idPub: idPub, ephPub: ephPub, nonceC: nonceC, ts: ts).utf8)),
          let ephData = RemoteCrypto.b64urlDecode(ephPub), ephData.count == 65,
          let peerEph = try? P256.KeyAgreement.PublicKey(x963Representation: ephData),
          let nonceCData = RemoteCrypto.b64urlDecode(nonceC), nonceCData.count == 16
    else {
      return fail("identity_mismatch", "设备身份校验失败")
    }
    if config.devices.first(where: { $0.deviceId == deviceId }) == nil {
      if lanSelfTestAutoRegister {
        // Self-test only (throwaway data dir): register the emulator
        // identity so the LAN approval E2E can run headlessly.
        let deviceName = String(((params["deviceName"] as? String) ?? "Android 设备")
          .trimmingCharacters(in: .whitespacesAndNewlines).prefix(64))
        let record = BoundRelayDevice(
          deviceId: deviceId, idPub: idPub,
          deviceName: deviceName.isEmpty ? "Android 设备" : deviceName,
          platform: "android", createdAtMs: nowMs(),
          lastSeenAtMs: nowMs(), scope: "dispatch", relayTokenHash: "")
        config.devices.append(record)
        emitBoundEvent(.registered(record))
        relayLog("lan-handshake selftest-auto-registered")
      } else {
        return fail(
          "device_revoked",
          "本机尚未与这台 Mac 绑定：局域网审批需要已绑定设备。请先在 Mac「手机互联」点「添加设备」，用手机扫公网中继配对码完成一次绑定，之后局域网直连即可审批")
      }
    }
    guard let record = config.devices.first(where: { $0.deviceId == deviceId }),
          record.idPub == idPub
    else {
      return fail("identity_mismatch", "设备身份与 Mac 登记不一致，请重新绑定")
    }
    // ECDH + signed welcome (same construction as relay hs.welcome,
    // channel id "lan" in transcript/signing strings).
    let ephPriv = P256.KeyAgreement.PrivateKey()
    let ephPubH = RemoteCrypto.b64urlEncode(ephPriv.publicKey.x963Representation)
    let nonceH = RemoteCrypto.b64urlEncode(generateRandomBytes(16))
    guard let shared = try? ephPriv.sharedSecretFromKeyAgreement(with: peerEph)
    else {
      return fail("internal", "密钥协商失败")
    }
    var sharedData = shared.withUnsafeBytes { Data($0) }
    if sharedData.count < 32 {
      sharedData = Data(count: 32 - sharedData.count) + sharedData
    } else if sharedData.count > 32 {
      sharedData = sharedData.suffix(32)
    }
    let transcript = RemoteCrypto.transcript(
      roomId: RemoteCrypto.lanChannelId, deviceId: deviceId,
      hostDeviceId: hostId, idPub: idPub, hostIdPub: hostIdPub,
      ephPubC: ephPub, ephPubH: ephPubH, nonceC: nonceC, nonceH: nonceH)
    let keys = RemoteCrypto.sessionKeys(sharedSecret: sharedData, transcript: transcript)
    let welcomeTs = nowMs()
    guard let sig = try? identity.signature(
      for: Data(RemoteCrypto.welcomeSigningString(
        roomId: RemoteCrypto.lanChannelId, hostDeviceId: hostId,
        hostIdPub: hostIdPub, ephPub: ephPubH, nonceH: nonceH,
        ts: welcomeTs).utf8))
    else {
      return fail("internal", "主机签名失败")
    }
    lanBoundSessions[deviceId] = BoundSession(
      deviceId: deviceId, kC2H: keys.c2h, kH2C: keys.h2c,
      createdAtMs: nowMs())
    if let idx = config.devices.firstIndex(where: { $0.deviceId == deviceId }) {
      config.devices[idx].lastSeenAtMs = nowMs()
    }
    emitBoundEvent(.seen(deviceId: deviceId, atMs: nowMs()))
    state.lastClientAtMs = nowMs()
    state.hostDeviceId = hostId
    publishStateLocked()
    relayLog("lan-handshake ok")
    return ("200 OK", [
      "ok": true,
      "data": [
        "phase": "hs.welcome",
        "hostDeviceId": hostId,
        "hostIdPub": hostIdPub,
        "ephPub": ephPubH,
        "nonceH": nonceH,
        "ts": welcomeTs,
        "sig": RemoteCrypto.b64urlEncode(sig.derRepresentation),
        "lanApproval": true,
      ] as [String: Any],
    ])
  }

  /// Seal one inner object back to a LAN bound session (h2c seq is
  /// allocated on the relay queue so GCM nonces never repeat).
  /// Returns the outer e2ee2 frame object, or nil if the session is
  /// gone/expired.
  private func sealLanInnerLocked(
    deviceId: String, inner: [String: Any]
  ) -> [String: Any]? {
    guard var session = lanBoundSessions[deviceId],
          let hostId = hostDeviceIdStr else { return nil }
    if session.sendSeq >= 10_000 || nowMs() - session.createdAtMs > 3_600_000 {
      lanBoundSessions.removeValue(forKey: deviceId)
      return nil
    }
    session.sendSeq += 1
    lanBoundSessions[deviceId] = session
    var payload = inner
    let frameId = (inner["id"] as? String) ?? "m_\(UUID().uuidString.prefix(12))"
    payload["id"] = frameId
    payload["dir"] = "h2c"
    payload["roomId"] = RemoteCrypto.lanChannelId
    payload["seq"] = Int(session.sendSeq)
    if payload["ts"] == nil { payload["ts"] = nowMs() }
    guard let plain = try? JSONSerialization.data(withJSONObject: payload),
          let sealed = RemoteCrypto.sealFrame(
            plaintext: plain, key: session.kH2C, seq: session.sendSeq,
            roomId: RemoteCrypto.lanChannelId, from: hostId,
            to: deviceId, id: frameId)
    else { return nil }
    return [
      "v": 2, "type": "e2ee2", "id": frameId,
      "from": hostId, "to": deviceId,
      "iv": sealed.iv, "ct": sealed.ct,
    ]
  }

  /// One e2ee2 frame over LAN HTTP. Replies are sealed frames;
  /// session-level failures (unknown/expired session, replayed seq,
  /// undecryptable frame) return a plaintext named error so the
  /// phone re-handshakes instead of guessing. No approval data is
  /// ever in those plaintext errors.
  private func handleLanE2ee2Locked(
    conn: NWConnection, obj: [String: Any], corsOrigin: String?
  ) {
    func plainError(_ code: String, _ message: String) {
      relayLog("lan-e2ee2 reject code=\(code)")
      let payload: [String: Any] = ["ok": false, "error": "\(code): \(message)"]
      let data = (try? JSONSerialization.data(withJSONObject: payload))
        ?? Data("{\"ok\":false,\"error\":\"internal\"}".utf8)
      sendHttp(conn: conn, status: "200 OK",
               contentType: "application/json; charset=utf-8",
               body: data, corsOrigin: corsOrigin)
    }
    guard let frameId = obj["id"] as? String,
          let from = obj["from"] as? String,
          let to = obj["to"] as? String,
          let ivB64 = obj["iv"] as? String,
          let ctB64 = obj["ct"] as? String,
          let hostId = hostDeviceIdStr, to == hostId,
          var session = lanBoundSessions[from]
    else {
      plainError("lan_session_expired", "局域网审批会话不存在或已过期，请重新握手")
      return
    }
    if nowMs() - session.createdAtMs > 3_600_000 || session.recvSeq >= 10_000 {
      lanBoundSessions.removeValue(forKey: from)
      plainError("lan_session_expired", "局域网审批会话已过期，请重新握手")
      return
    }
    guard let opened = RemoteCrypto.openFrame(
      ivB64: ivB64, ctB64: ctB64, key: session.kC2H,
      roomId: RemoteCrypto.lanChannelId, from: from, to: to, id: frameId)
    else {
      // Forged/tampered frame: never reaches the RPC handler.
      session.decryptFailures += 1
      if session.decryptFailures >= 5 {
        lanBoundSessions.removeValue(forKey: from)
      } else {
        lanBoundSessions[from] = session
      }
      plainError("bad_signature", "局域网审批帧解密/校验失败，已拒绝")
      return
    }
    guard opened.seq > session.recvSeq else {
      plainError("replay_detected", "局域网审批帧序号重放，已拒绝")
      return
    }
    guard let req = try? JSONSerialization.jsonObject(with: opened.plaintext)
            as? [String: Any],
          (req["id"] as? String) == frameId,
          (req["dir"] as? String) == "c2h",
          (req["roomId"] as? String) == RemoteCrypto.lanChannelId,
          ((req["seq"] as? NSNumber)?.uint64Value) == opened.seq,
          let method = req["method"] as? String
    else {
      plainError("bad_signature", "局域网审批帧内容校验失败，已拒绝")
      return
    }
    session.recvSeq = opened.seq
    session.decryptFailures = 0
    lanBoundSessions[from] = session
    let generation = session.generation
    if let tsNum = req["ts"] as? NSNumber,
       abs(nowMs() - tsNum.int64Value) > 90_000 {
      if let frame = sealLanInnerLocked(deviceId: from, inner: [
        "id": frameId, "ok": false,
        "error": "clock_skew: 手机与电脑系统时间偏差超过 90 秒",
      ]), let data = try? JSONSerialization.data(withJSONObject: frame) {
        sendHttp(conn: conn, status: "200 OK",
                 contentType: "application/json; charset=utf-8",
                 body: data, corsOrigin: corsOrigin)
      } else {
        plainError("lan_session_expired", "局域网审批会话已过期，请重新握手")
      }
      return
    }
    guard Self.lanBoundMethods.contains(method) else {
      if let frame = sealLanInnerLocked(deviceId: from, inner: [
        "id": frameId, "ok": false,
        "error": "method_not_allowed: 局域网加密通道仅用于审批、登录态同步与附件",
      ]), let data = try? JSONSerialization.data(withJSONObject: frame) {
        sendHttp(conn: conn, status: "200 OK",
                 contentType: "application/json; charset=utf-8",
                 body: data, corsOrigin: corsOrigin)
      } else {
        plainError("lan_session_expired", "局域网审批会话已过期，请重新握手")
      }
      return
    }
    let params = (req["params"] as? [String: Any]) ?? [:]
    state.lastClientAtMs = nowMs()
    publishStateLocked()
    let handler = rpcHandler
    Task { @MainActor in
      let res = await handler(method, params, .boundDeviceLan(id: from))
      var inner: [String: Any] = ["id": frameId, "ok": res.ok]
      if let d = res.data { inner["data"] = d }
      if let e = res.error { inner["error"] = e }
      self.queue.async {
        guard self.lanBoundSessions[from]?.generation == generation,
              let frame = self.sealLanInnerLocked(deviceId: from, inner: inner),
              let data = try? JSONSerialization.data(withJSONObject: frame)
        else {
          let payload: [String: Any] = [
            "ok": false,
            "error": "lan_session_expired: 局域网审批会话已过期，请重新握手",
          ]
          let errData = (try? JSONSerialization.data(withJSONObject: payload))
            ?? Data("{\"ok\":false}".utf8)
          self.sendHttp(conn: conn, status: "200 OK",
                        contentType: "application/json; charset=utf-8",
                        body: errData, corsOrigin: corsOrigin)
          return
        }
        self.sendHttp(conn: conn, status: "200 OK",
                      contentType: "application/json; charset=utf-8",
                      body: data, corsOrigin: corsOrigin)
      }
    }
  }

  // MARK: - LAN HTTP Server (NWListener)

  private func startLanServerLocked() {
    let portVal = UInt16(clamping: max(1024, min(65535, config.port)))
    guard let nwPort = NWEndpoint.Port(rawValue: portVal) else {
      state.error = "端口无效：\(config.port)"
      return
    }
    let params = NWParameters.tcp
    params.allowLocalEndpointReuse = true
    do {
      let nwListener = try NWListener(using: params, on: nwPort)
      self.listener = nwListener

      nwListener.stateUpdateHandler = { [weak self] newState in
        guard let self else { return }
        switch newState {
        case .ready:
          let ips = Self.discoverLanIPv4Addresses()
          let urls = ips.map { "http://\($0):\(portVal)" }
          self.state.running = true
          self.state.port = Int(portVal)
          self.state.lanUrls = urls.isEmpty ? ["http://127.0.0.1:\(portVal)"] : urls
          if let primary = self.state.lanUrls.first {
            self.state.pairUrl = "\(primary)/#pair=\(self.config.token)"
          }
          self.state.remotePairUrl = self.buildRemotePairUrlLocked()
          self.state.error = nil
          self.publishStateLocked()
        case .failed(let err):
          self.state.running = false
          self.state.error = "局域网服务异常（\(err.localizedDescription)），正在自动恢复…"
          self.publishStateLocked()
          self.scheduleLanRestartLocked()
        default:
          break
        }
      }

      nwListener.newConnectionHandler = { [weak self] conn in
        self?.handleHttpConnection(conn)
      }

      nwListener.start(queue: queue)
    } catch {
      state.running = false
      state.error = "无法监听端口 \(portVal)：\(error.localizedDescription)"
      scheduleLanRestartLocked()
    }
  }

  private func scheduleLanRestartLocked() {
    guard config.enabled, !isSystemSleeping else { return }
    lanRestartTimer?.cancel()
    let t = DispatchSource.makeTimerSource(queue: queue)
    t.schedule(deadline: .now() + 3.0)
    t.setEventHandler { [weak self] in
      guard let self, self.config.enabled, !self.isSystemSleeping else { return }
      self.lanRestartTimer = nil
      self.restartLanServerLocked()
    }
    lanRestartTimer = t
    t.resume()
  }

  private func handleHttpConnection(_ conn: NWConnection) {
    conn.start(queue: queue)
    readHttpRequest(conn: conn, buffer: Data())
  }

  private func readHttpRequest(conn: NWConnection, buffer: Data, deadline: DispatchTime = .now() + .seconds(10)) {
    var done = false
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: deadline)
    timer.setEventHandler {
      guard !done else { return }
      done = true
      conn.cancel()
    }
    timer.resume()

    conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
      guard let self else {
        timer.cancel()
        conn.cancel()
        return
      }
      guard !done else { return }
      timer.cancel()
      var buf = buffer
      if let data, !data.isEmpty {
        buf.append(data)
      }
      let maxRelayHeaderBytes = 64 * 1024
      let maxRelayBodyBytes = 2 * 1024 * 1024
      if buf.count > maxRelayHeaderBytes + maxRelayBodyBytes {
        done = true
        self.sendHttp(conn: conn, status: "413 Payload Too Large", contentType: "text/plain", body: Data("Too large".utf8))
        return
      }

      let sep = Data("\r\n\r\n".utf8)
      if let range = buf.range(of: sep) {
        if range.lowerBound > maxRelayHeaderBytes {
          done = true
          self.sendHttp(conn: conn, status: "431 Request Header Fields Too Large", contentType: "text/plain", body: Data("Header too large".utf8))
          return
        }
        let headerData = buf.subdata(in: 0..<range.lowerBound)
        let bodyStart = range.upperBound
        let headerStr = String(data: headerData, encoding: .utf8) ?? ""
        let lines = headerStr.components(separatedBy: "\r\n")
        var contentLength = 0
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
          if let idx = line.firstIndex(of: ":") {
            let k = line[..<idx].trimmingCharacters(in: .whitespaces).lowercased()
            let v = line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
            headers[k] = v
            if k == "content-length" {
              guard let cl = Int(v), cl >= 0 else {
                done = true
                self.sendHttp(conn: conn, status: "400 Bad Request", contentType: "text/plain", body: Data("Invalid Content-Length".utf8))
                return
              }
              guard cl <= maxRelayBodyBytes else {
                done = true
                self.sendHttp(conn: conn, status: "413 Payload Too Large", contentType: "text/plain", body: Data("Too large".utf8))
                return
              }
              contentLength = cl
            }
          }
        }
        let receivedBody = buf.count - bodyStart
        if receivedBody >= contentLength || isComplete || error != nil {
          done = true
          let reqLine = (lines.first ?? "").split(separator: " ")
          let method = reqLine.count > 0 ? String(reqLine[0]) : "GET"
          let rawTarget = reqLine.count > 1 ? String(reqLine[1]) : "/"
          let path = rawTarget.split(separator: "?", maxSplits: 1).first.map(String.init) ?? "/"
          let (sum, overflow) = bodyStart.addingReportingOverflow(contentLength)
          guard !overflow else {
            self.sendHttp(conn: conn, status: "400 Bad Request", contentType: "text/plain", body: Data("Invalid length".utf8))
            return
          }
          let bodyEnd = min(buf.count, sum)
          let body = contentLength > 0 ? buf.subdata(in: bodyStart..<bodyEnd) : Data()
          self.routeHttpRequest(conn: conn, method: method, path: path, headers: headers, body: body)
          return
        }
      } else if buf.count > maxRelayHeaderBytes {
        done = true
        self.sendHttp(conn: conn, status: "431 Request Header Fields Too Large", contentType: "text/plain", body: Data("Header too large".utf8))
        return
      }

      if isComplete || error != nil {
        done = true
        conn.cancel()
        return
      }
      done = true
      self.readHttpRequest(conn: conn, buffer: buf, deadline: deadline)
    }
  }

  private func constantTimeEquals(_ a: String, _ b: String) -> Bool {
    let ab = Array(a.utf8)
    let bb = Array(b.utf8)
    guard ab.count == bb.count && !ab.isEmpty else { return false }
    var diff: UInt8 = 0
    for i in 0..<ab.count { diff |= ab[i] ^ bb[i] }
    return diff == 0
  }

  private func allowedCorsOrigin(_ rawOrigin: String?) -> String? {
    guard let raw = rawOrigin?.trimmingCharacters(in: .whitespaces), !raw.isEmpty,
          !raw.contains(where: { $0.isNewline || ($0.asciiValue ?? 32) < 32 || $0.asciiValue == 127 }),
          let u = URL(string: raw),
          let scheme = u.scheme?.lowercased(), (scheme == "http" || scheme == "https"),
          let host = u.host?.lowercased(), !host.isEmpty else { return nil }
    let canonical = u.port != nil ? "\(scheme)://\(host):\(u.port!)" : "\(scheme)://\(host)"
    if host == "localhost"
      || host == "127.0.0.1"
    {
      return canonical
    }
    let parts = host.split(separator: ".").compactMap { Int($0) }
    if parts.count == 4 && parts.allSatisfy({ $0 >= 0 && $0 <= 255 }) && parts.map(String.init).joined(separator: ".") == host {
      let (a, b) = (parts[0], parts[1])
      if a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && (16...31).contains(b)) || (a == 100 && (64...127).contains(b)) {
        return canonical
      }
    }
    return nil
  }

  private func routeHttpRequest(
    conn: NWConnection,
    method: String,
    path: String,
    headers: [String: String],
    body: Data
  ) {
    let corsOrigin = allowedCorsOrigin(headers["origin"])

    if method == "OPTIONS" {
      sendHttp(conn: conn, status: "204 No Content", contentType: "text/plain", body: Data(), corsOrigin: corsOrigin)
      return
    }

    if path == "/api/health" {
      let json = Data("{\"ok\":true,\"service\":\"muse-switcher-lan\"}".utf8)
      sendHttp(conn: conn, status: "200 OK", contentType: "application/json; charset=utf-8", body: json, corsOrigin: corsOrigin)
      return
    }

    if path == "/api/rpc" && method == "POST" {
      let auth = headers["authorization"] ?? ""
      let expected = "Bearer \(config.token)"
      guard constantTimeEquals(auth, expected) else {
        let errJson = Data("{\"ok\":false,\"error\":\"未授权或配对令牌已重置\"}".utf8)
        sendHttp(conn: conn, status: "401 Unauthorized", contentType: "application/json; charset=utf-8", body: errJson, corsOrigin: corsOrigin)
        return
      }
      guard let obj = try? JSONSerialization.jsonObject(with: body)
              as? [String: Any]
      else {
        let errJson = Data("{\"ok\":false,\"error\":\"请求 JSON 格式错误\"}".utf8)
        sendHttp(conn: conn, status: "400 Bad Request", contentType: "application/json; charset=utf-8", body: errJson, corsOrigin: corsOrigin)
        return
      }
      if (obj["type"] as? String) == "e2ee2" {
        state.lastClientAtMs = nowMs()
        publishStateLocked()
        handleLanE2ee2Locked(conn: conn, obj: obj, corsOrigin: corsOrigin)
        return
      }
      guard let rpcMethod = obj["method"] as? String
      else {
        let errJson = Data("{\"ok\":false,\"error\":\"请求 JSON 格式错误\"}".utf8)
        sendHttp(conn: conn, status: "400 Bad Request", contentType: "application/json; charset=utf-8", body: errJson, corsOrigin: corsOrigin)
        return
      }
      let rpcParams = (obj["params"] as? [String: Any]) ?? [:]
      state.lastClientAtMs = nowMs()
      publishStateLocked()

      // 1.13.5 LAN approval: signed bound-device handshake, then
      // confirmation detail/decisions only inside e2ee2 frames.
      if rpcMethod == "relay.lanHandshake" {
        let (status, payload) = handleLanHandshakeLocked(rpcParams)
        let outData = (try? JSONSerialization.data(withJSONObject: payload))
          ?? Data("{\"ok\":false,\"error\":\"internal\"}".utf8)
        sendHttp(conn: conn, status: status,
                 contentType: "application/json; charset=utf-8",
                 body: outData, corsOrigin: corsOrigin)
        return
      }

      let handler = self.rpcHandler
      Task { @MainActor in
        let res = await handler(rpcMethod, rpcParams, .lan)
        var payload: [String: Any] = ["ok": res.ok]
        if let d = res.data { payload["data"] = d }
        if let e = res.error { payload["error"] = e }
        let outData = (try? JSONSerialization.data(withJSONObject: payload)) ?? Data("{\"ok\":false,\"error\":\"序列化失败\"}".utf8)
        self.queue.async {
          self.sendHttp(conn: conn, status: "200 OK", contentType: "application/json; charset=utf-8", body: outData, corsOrigin: corsOrigin)
        }
      }
      return
    }

    // Serve static Mobile PWA files with canonical symlink-resolved prefix verification
    if method == "GET" {
      let cleanPath = path == "/" ? "index.html" : String(path.dropFirst())
      let lowerPath = cleanPath.lowercased()
      if cleanPath.isEmpty
        || cleanPath.hasPrefix("/")
        || cleanPath.contains("..")
        || cleanPath.contains("\\")
        || cleanPath.contains(":")
        || lowerPath.contains("%2e")
        || lowerPath.contains("%5c")
        || lowerPath.contains("%00")
        || cleanPath.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7f })
      {
        sendHttp(conn: conn, status: "403 Forbidden", contentType: "text/plain", body: Data("Forbidden".utf8), corsOrigin: corsOrigin)
        return
      }
      let resolvedRoot = mobileDistDir.standardizedFileURL.resolvingSymlinksInPath()
      let rootPrefix = resolvedRoot.path.hasSuffix("/") ? resolvedRoot.path : (resolvedRoot.path + "/")
      let resolvedFile = mobileDistDir.appendingPathComponent(cleanPath).standardizedFileURL.resolvingSymlinksInPath()
      guard resolvedFile.path.hasPrefix(rootPrefix) else {
        sendHttp(conn: conn, status: "403 Forbidden", contentType: "text/plain", body: Data("Forbidden".utf8), corsOrigin: corsOrigin)
        return
      }
      var isDir: ObjCBool = false
      if FileManager.default.fileExists(atPath: resolvedFile.path, isDirectory: &isDir),
         !isDir.boolValue,
         let fileData = try? Data(contentsOf: resolvedFile) {
        sendHttp(conn: conn, status: "200 OK", contentType: Self.mimeType(for: resolvedFile.pathExtension), body: fileData, corsOrigin: corsOrigin)
        return
      }
      // Fallback SPA index.html
      let indexUrl = resolvedRoot.appendingPathComponent("index.html")
      if FileManager.default.fileExists(atPath: indexUrl.path), let indexData = try? Data(contentsOf: indexUrl) {
        sendHttp(conn: conn, status: "200 OK", contentType: "text/html; charset=utf-8", body: indexData, corsOrigin: corsOrigin)
        return
      }
      sendHttp(conn: conn, status: "404 Not Found", contentType: "text/plain; charset=utf-8", body: Data("Mobile UI bundle not found".utf8), corsOrigin: corsOrigin)
      return
    }

    sendHttp(conn: conn, status: "405 Method Not Allowed", contentType: "text/plain", body: Data("Method Not Allowed".utf8), corsOrigin: corsOrigin)
  }

  private func sendHttp(conn: NWConnection, status: String, contentType: String, body: Data, corsOrigin: String? = nil) {
    var head = "HTTP/1.1 \(status)\r\n"
    head += "Content-Type: \(contentType)\r\n"
    head += "Content-Length: \(body.count)\r\n"
    if let orig = corsOrigin {
      head += "Access-Control-Allow-Origin: \(orig)\r\n"
      head += "Vary: Origin\r\n"
    }
    head += "X-Content-Type-Options: nosniff\r\n"
    head += "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
    head += "Access-Control-Allow-Headers: Content-Type, Authorization\r\n"
    head += "Cache-Control: no-cache\r\n"
    head += "Connection: close\r\n\r\n"
    var resp = Data(head.utf8)
    resp.append(body)
    conn.send(content: resp, completion: .contentProcessed { _ in
      conn.cancel()
    })
  }

  private static func mimeType(for ext: String) -> String {
    switch ext.lowercased() {
    case "html": return "text/html; charset=utf-8"
    case "js", "mjs": return "application/javascript; charset=utf-8"
    case "css": return "text/css; charset=utf-8"
    case "svg": return "image/svg+xml"
    case "png": return "image/png"
    case "webmanifest": return "application/manifest+json; charset=utf-8"
    case "json": return "application/json; charset=utf-8"
    default: return "application/octet-stream"
    }
  }

  // MARK: - Remote Relay Diagnostics (Format + /health + Real WSS Handshake)

  static func normalizeRelayBaseUrl(_ raw: String) -> (wsBase: String, httpBase: String)? {
    var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !s.isEmpty else { return nil }
    // If user pasted a full terminal line containing https://...workers.dev, extract the URL
    if let range = s.range(of: #"(?:wss?|https?)://[^\s"'<>]+"#, options: .regularExpression) {
      s = String(s[range])
    } else if !s.contains("://") && s.contains(".") && !s.contains(" ") {
      s = "wss://" + s
    }
    guard var comps = URLComponents(string: s),
          let scheme = comps.scheme?.lowercased(),
          ["ws", "wss", "http", "https"].contains(scheme),
          let host = comps.host, !host.isEmpty else {
      return nil
    }
    comps.query = nil
    comps.fragment = nil
    var path = comps.path
    while path.hasSuffix("/") { path.removeLast() }
    if path.lowercased().hasSuffix("/ws") {
      path = String(path.dropLast(3))
    } else if path.lowercased().hasSuffix("/health") {
      path = String(path.dropLast(7))
    }
    comps.path = path
    let isSecure = (scheme == "wss" || scheme == "https")
    comps.scheme = isSecure ? "wss" : "ws"
    guard let wsBase = comps.string else { return nil }
    comps.scheme = isSecure ? "https" : "http"
    guard let httpBase = comps.string else { return nil }
    return (wsBase, httpBase)
  }

  static func testRelayEndpoint(rawUrl: String) async -> [String: Any] {
    var steps: [[String: Any]] = []
    guard let norm = normalizeRelayBaseUrl(rawUrl) else {
      steps.append([
        "id": "format",
        "label": "中继地址格式",
        "ok": false,
        "detail": "地址格式不正确，请填写如 wss://musemux-relay.xxx.workers.dev",
      ])
      return [
        "ok": false,
        "normalizedUrl": "",
        "summary": "中继地址格式无效",
        "hint": "请填写 Cloudflare Worker 部署完成后显示的 workers.dev 域名（支持直接粘贴 https:// 或 wss://）。",
        "steps": steps,
      ]
    }
    steps.append([
      "id": "format",
      "label": "中继地址格式",
      "ok": true,
      "detail": "已规范化为 \(norm.wsBase)",
    ])

    // Step 2: HTTP /health reachability
    let healthUrlStr = "\(norm.httpBase)/health"
    let t0 = Date()
    let cfg = URLSessionConfiguration.ephemeral
    cfg.timeoutIntervalForRequest = 8
    cfg.timeoutIntervalForResource = 10
    let session = URLSession(configuration: cfg)
    defer { session.invalidateAndCancel() }

    guard let healthUrl = URL(string: healthUrlStr) else {
      steps.append(["id": "health", "label": "中继服务可达性 (/health)", "ok": false, "detail": "无法构建检测链接"])
      return ["ok": false, "normalizedUrl": norm.wsBase, "summary": "中继检测失败", "hint": "请检查地址拼写", "steps": steps]
    }

    var supportsHeaderAuth = true
    do {
      let (data, resp) = try await session.data(from: healthUrl)
      let ms = Int(Date().timeIntervalSince(t0) * 1000)
      let statusCode = (resp as? HTTPURLResponse)?.statusCode ?? 0
      let bodyText = String(data: data, encoding: .utf8) ?? ""
      let json = (try? JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
      let service = (json["service"] as? String) ?? ""
      let workerVersion = (json["version"] as? Int) ?? 1
      let authHeaderCap = (json["authHeader"] as? Bool) ?? false
      let deviceBindingCap = (json["deviceBinding"] as? Bool) ?? false
      if statusCode == 200 && service == "muse-switcher-relay" {
        supportsHeaderAuth = authHeaderCap || workerVersion >= 2
        steps.append([
          "id": "health",
          "label": "中继服务可达性 (/health)",
          "ok": true,
          "ms": ms,
          "detail": supportsHeaderAuth
            ? "已检测到 MuseMux 中继服务 v\(workerVersion)（\(ms)ms，支持 Header 鉴权\(deviceBindingCap ? "与 Android 设备绑定" : "")）"
            : "已检测到旧版 v1 中继 Worker（\(ms)ms，建议执行 npx wrangler deploy 升级至 v2）",
        ])
      } else if statusCode == 404 {
        steps.append([
          "id": "health",
          "label": "中继服务可达性 (/health)",
          "ok": false,
          "ms": ms,
          "detail": "返回 HTTP 404（未找到中继路由）",
        ])
        return [
          "ok": false,
          "normalizedUrl": norm.wsBase,
          "summary": "该域名上未部署 Muse 中继服务（HTTP 404）",
          "hint": "请确认已进入仓库的 relay-worker 目录执行 npx wrangler deploy，而不是在根目录或 Cloudflare Pages 部署。",
          "steps": steps,
        ]
      } else if statusCode >= 400 {
        steps.append([
          "id": "health",
          "label": "中继服务可达性 (/health)",
          "ok": false,
          "ms": ms,
          "detail": "HTTP \(statusCode)：\(String(bodyText.prefix(100)))",
        ])
        return [
          "ok": false,
          "normalizedUrl": norm.wsBase,
          "summary": "中继服务返回异常（HTTP \(statusCode)）",
          "hint": "请检查 Cloudflare Worker 是否正常上线、自定义域名/代理是否拦截了访问。",
          "steps": steps,
        ]
      } else {
        steps.append([
          "id": "health",
          "label": "中继服务可达性 (/health)",
          "ok": false,
          "ms": ms,
          "detail": "HTTP \(statusCode)，但返回内容不是 Muse 中继服务",
        ])
        return [
          "ok": false,
          "normalizedUrl": norm.wsBase,
          "summary": "该地址不是 Muse Relay Worker",
          "hint": "请检查是否填错了域名，正确部署的 Worker 访问 /health 应返回 muse-switcher-relay。",
          "steps": steps,
        ]
      }
    } catch {
      let ms = Int(Date().timeIntervalSince(t0) * 1000)
      let errMsg = error.localizedDescription
      steps.append([
        "id": "health",
        "label": "中继服务可达性 (/health)",
        "ok": false,
        "ms": ms,
        "detail": "连接失败：\(errMsg)",
      ])
      return [
        "ok": false,
        "normalizedUrl": norm.wsBase,
        "summary": "无法连接到中继服务器",
        "hint": "如果这是刚部署的 workers.dev 域名，部分地区直连可能较慢或受限，请确认电脑网络/代理畅通，或检查域名是否拼写正确。",
        "steps": steps,
      ]
    }

    // Step 3: Real WebSocket handshake + ping/pong (Header auth on v2+, legacy query compat only on confirmed v1 Worker)
    let diagRoom = "diag\(generateRandomHex(6))"
    let diagToken = generateRandomHex(16)
    let wsUrlStr = supportsHeaderAuth
      ? "\(norm.wsBase)/ws?room=\(diagRoom)&role=host"
      : "\(norm.wsBase)/ws?room=\(diagRoom)&role=host&token=\(diagToken)"
    guard let wsUrl = URL(string: wsUrlStr) else {
      steps.append(["id": "ws", "label": "实时加密通道握手 (WebSocket)", "ok": false, "detail": "WebSocket 地址无效"])
      return ["ok": false, "normalizedUrl": norm.wsBase, "summary": "WebSocket 通道不可用", "hint": "请检查地址格式", "steps": steps]
    }

    let wsStart = Date()
    var wsReq = URLRequest(url: wsUrl)
    wsReq.setValue("Bearer \(diagToken)", forHTTPHeaderField: "Authorization")
    let wsTask = session.webSocketTask(with: wsReq)
    wsTask.resume()
    defer { wsTask.cancel(with: .normalClosure, reason: nil) }

    do {
      try await wsTask.send(.string("{\"type\":\"ping\"}"))
      let gotReply: String = try await withThrowingTaskGroup(of: String.self) { group in
        group.addTask {
          let msg = try await wsTask.receive()
          switch msg {
          case .string(let s): return s
          case .data(let d): return String(data: d, encoding: .utf8) ?? ""
          @unknown default: return ""
          }
        }
        group.addTask {
          try await Task.sleep(nanoseconds: 6_000_000_000)
          throw AppError("等待中继握手响应超时（6秒）")
        }
        let first = try await group.next() ?? ""
        group.cancelAll()
        return first
      }
      let wsMs = Int(Date().timeIntervalSince(wsStart) * 1000)
      steps.append([
        "id": "ws",
        "label": "实时加密通道握手 (WebSocket)",
        "ok": true,
        "ms": wsMs,
        "detail": supportsHeaderAuth
          ? "双向加密通道正常（握手 \(wsMs)ms，Header 鉴权已启用）"
          : "双向加密通道正常（握手 \(wsMs)ms，当前为旧版 v1 兼容模式）",
      ])
      let _ = gotReply
      return [
        "ok": true,
        "normalizedUrl": norm.wsBase,
        "summary": supportsHeaderAuth
          ? "中继服务完全正常（延迟 \(wsMs)ms），可以扫码配对手机！"
          : "中继服务可用（延迟 \(wsMs)ms，旧版 v1 兼容模式）",
        "hint": supportsHeaderAuth
          ? ""
          : "检测到你部署的仍是旧版 v1 relay-worker，桌面端已自动兼容连接；建议拉取最新仓库代码并在 relay-worker 目录重新执行 npx wrangler deploy 升级至 v2 Header 鉴权。",
        "steps": steps,
      ]
    } catch {
      let wsMs = Int(Date().timeIntervalSince(wsStart) * 1000)
      let errMsg = error.localizedDescription
      let wsStatus = (wsTask.response as? HTTPURLResponse)?.statusCode ?? 0
      steps.append([
        "id": "ws",
        "label": "实时加密通道握手 (WebSocket)",
        "ok": false,
        "ms": wsMs,
        "detail": wsStatus > 0
          ? "WebSocket 握手失败：HTTP \(wsStatus)（\(errMsg)）"
          : "WebSocket 握手失败：\(errMsg)",
      ])
      return [
        "ok": false,
        "normalizedUrl": norm.wsBase,
        "summary": "HTTP 可达但 WebSocket 通道握手失败",
        "hint": wsStatus == 403
          ? "HTTP 403：workers.dev 域名的 WebSocket 升级可能被 Cloudflare 账号策略拦截（健康检查正常、WS 被挡）。请给 Worker 绑定自有域名（如 relay.example.com）后填入该地址。"
          : "常见原因：1) 本地代理未开启 WebSocket 转发；2) Worker 部署时未包含 Durable Objects（请确认使用仓库自带的 relay-worker/wrangler.toml 重新执行 npx wrangler deploy）。",
        "steps": steps,
      ]
    }
  }

  // MARK: - Remote E2EE WebSocket Relay Client

  private static func decodeBase64Url(_ str: String) -> Data? {
    var b64 = str.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
    let rem = b64.count % 4
    if rem > 0 { b64 += String(repeating: "=", count: 4 - rem) }
    return Data(base64Encoded: b64)
  }

  private func forceReconnectRemoteWsLocked(delaySeconds: Double) {
    guard config.enabled, !isSystemSleeping else { return }
    wsReconnectAttempt = 0
    let raw = config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !raw.isEmpty else { return }
    tearDownRemoteWsLocked()
    state.remoteConnected = false
    state.connectedPeers = 0
    state.error = "正在重连公网中继…"
    publishStateLocked()
    let targetGen = wsActiveGen
    if delaySeconds <= 0.05 {
      startRemoteWsLocked()
      return
    }
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: .now() + delaySeconds)
    timer.setEventHandler { [weak self] in
      guard let self, self.wsActiveGen == targetGen, self.config.enabled, !self.isSystemSleeping else { return }
      self.wsReconnectTimer = nil
      self.startRemoteWsLocked()
    }
    wsReconnectTimer = timer
    timer.resume()
  }

  /// Probes `/health` to distinguish v2 (Authorization header) vs legacy v1 (query token) self-hosted Workers.
  /// Defaults to `true` (header-only) on any network/format uncertainty so tokens are never leaked to unknown endpoints.
  private static func probeRelayWorkerSupportsHeaderAuth(httpBase: String) async -> Bool {
    guard let url = URL(string: "\(httpBase)/health") else { return true }
    let cfg = URLSessionConfiguration.ephemeral
    cfg.timeoutIntervalForRequest = 4
    cfg.timeoutIntervalForResource = 5
    let session = URLSession(configuration: cfg)
    defer { session.finishTasksAndInvalidate() }
    do {
      let (data, resp) = try await session.data(from: url)
      let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
      guard code == 200,
            let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            (obj["service"] as? String) == "muse-switcher-relay" else {
        return true
      }
      let ver = (obj["version"] as? Int) ?? 1
      let authHeader = (obj["authHeader"] as? Bool) ?? false
      return authHeader || ver >= 2
    } catch {
      return true
    }
  }

  private func startRemoteWsLocked() {
    guard config.enabled, !isSystemSleeping else { return }
    let raw = config.relayUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !raw.isEmpty else { return }
    var wsBase = raw
    if wsBase.lowercased().hasPrefix("https://") {
      wsBase = "wss://" + wsBase.dropFirst(8)
    } else if wsBase.lowercased().hasPrefix("http://") {
      wsBase = "ws://" + wsBase.dropFirst(7)
    }
    while wsBase.hasSuffix("/") { wsBase.removeLast() }
    let httpBase = wsBase
      .replacingOccurrences(of: "wss://", with: "https://", options: [.anchored, .caseInsensitive])
      .replacingOccurrences(of: "ws://", with: "http://", options: [.anchored, .caseInsensitive])
    let hostToken: String = {
      if let rawKey = Self.decodeBase64Url(config.e2eeKey), rawKey.count == 32 {
        var payload = Data("muse-relay-host:".utf8)
        payload.append(rawKey)
        let digest = SHA256.hash(data: payload)
        return digest.map { String(format: "%02x", $0) }.joined()
      }
      return config.token
    }()

    clearBoundTransientLocked(clearPairSession: false)
    wsPingTimer?.cancel()
    wsPingTimer = nil
    wsReconnectTimer?.cancel()
    wsReconnectTimer = nil
    wsTask?.cancel(with: .normalClosure, reason: nil)
    wsTask = nil
    wsSession?.invalidateAndCancel()
    wsSession = nil

    wsActiveGen += 1
    let gen = wsActiveGen
    wsLastRecvAtMs = nowMs()
    state.remotePairUrl = buildRemotePairUrlLocked()
    publishStateLocked()

    let roomId = config.roomId
    Task { [weak self] in
      let supportsHeader = await Self.probeRelayWorkerSupportsHeaderAuth(httpBase: httpBase)
      self?.queue.async {
        guard let self, self.wsActiveGen == gen, self.config.enabled, !self.isSystemSleeping else { return }
        self.wsUsingLegacyV1Worker = !supportsHeader
        let wsUrlStr = supportsHeader
          ? "\(wsBase)/ws?room=\(roomId)&role=host"
          : "\(wsBase)/ws?room=\(roomId)&role=host&token=\(hostToken)"
        guard let url = URL(string: wsUrlStr) else {
          self.state.error = "公网中继地址格式无效"
          self.publishStateLocked()
          return
        }
        let sessionCfg = URLSessionConfiguration.ephemeral
        sessionCfg.timeoutIntervalForRequest = 15
        sessionCfg.waitsForConnectivity = false
        let session = URLSession(configuration: sessionCfg)
        self.wsSession = session
        var wsReq = URLRequest(url: url)
        wsReq.setValue("Bearer \(hostToken)", forHTTPHeaderField: "Authorization")
        let task = session.webSocketTask(with: wsReq)
        self.wsTask = task
        task.resume()

        // Active heartbeat + half-open zombie socket watchdog:
        let ping = DispatchSource.makeTimerSource(queue: self.queue)
        ping.schedule(deadline: .now() + 12, repeating: 15)
        ping.setEventHandler { [weak self] in
          guard let self, self.wsActiveGen == gen, !self.isSystemSleeping, let t = self.wsTask else { return }
          let idleMs = nowMs() - self.wsLastRecvAtMs
          if idleMs > 50_000 {
            self.handleWsDisconnectLocked(gen: gen, reason: "心跳超时（休眠或网络切换）")
            return
          }
          t.send(.string("{\"type\":\"ping\"}")) { [weak self] err in
            guard let self, let err else { return }
            self.queue.async {
              self.handleWsDisconnectLocked(gen: gen, reason: err.localizedDescription)
            }
          }
        }
        ping.resume()
        self.wsPingTimer = ping

        self.receiveWsLoop(task: task, gen: gen)
      }
    }
  }

  private func handleWsDisconnectLocked(gen: Int, reason: String, httpStatus: Int? = nil) {
    guard wsActiveGen == gen, wsDisconnectHandledGen != gen else { return }
    wsDisconnectHandledGen = gen
    relayLog("ws disconnect reason=\(reason.prefix(120)) http=\(httpStatus.map(String.init) ?? "-") attempt=\(wsReconnectAttempt)")
    state.remoteConnected = false
    state.connectedPeers = 0
    clearBoundTransientLocked(clearPairSession: false)
    if httpStatus == 403 {
      // Cloudflare account policy can block WebSocket upgrades on
      // workers.dev while /health stays fine. Retrying forever will not
      // help: stop, tell the user to bind a custom domain instead.
      let isWorkersDev = config.relayUrl.lowercased().contains("workers.dev")
      state.error = isWorkersDev
        ? "中继 WebSocket 升级被拒绝（HTTP 403）：workers.dev 域名可能被 Cloudflare 账号策略拦截，请给 Worker 绑定自定义域名后填入该地址再开启"
        : "中继 WebSocket 升级被拒绝（HTTP 403），请检查中继地址与 Worker 部署后重新开启"
      publishStateLocked()
      wsPingTimer?.cancel()
      wsPingTimer = nil
      wsTask?.cancel()
      wsTask = nil
      wsSession?.invalidateAndCancel()
      wsSession = nil
      return
    }
    if !isSystemSleeping {
      state.error = "公网中继断开（\(reason)），正在自动重连…"
    }
    publishStateLocked()
    if !isSystemSleeping {
      scheduleWsReconnectLocked(gen: gen)
    }
  }

  private func receiveWsLoop(task: URLSessionWebSocketTask, gen: Int) {
    task.receive { [weak self] result in
      guard let self else { return }
      self.queue.async {
        guard self.wsActiveGen == gen else { return }
        switch result {
        case .success(let message):
          self.wsLastRecvAtMs = nowMs()
          if self.wsConnectedLoggedGen != gen {
            self.wsConnectedLoggedGen = gen
            if self.wsReconnectAttempt > 0 {
              self.relayLog("ws reconnected after attempt=\(self.wsReconnectAttempt)")
            } else {
              self.relayLog("ws connected")
            }
            self.wsReconnectAttempt = 0
          }
          if !self.state.remoteConnected {
            self.state.remoteConnected = true
            self.state.error = self.wsUsingLegacyV1Worker
              ? "当前已兼容连接旧版 v1 中继 Worker，建议进入 relay-worker 目录执行 npx wrangler deploy 升级至 v2 Header 鉴权"
              : nil
            self.publishStateLocked()
          }
          let rawText: String
          switch message {
          case .string(let s): rawText = s
          case .data(let d): rawText = String(data: d, encoding: .utf8) ?? ""
          @unknown default: rawText = ""
          }
          self.handleRemoteWsTextLocked(rawText, task: task, gen: gen)
          self.receiveWsLoop(task: task, gen: gen)
        case .failure(let err):
          let status = (task.response as? HTTPURLResponse)?.statusCode
          self.handleWsDisconnectLocked(gen: gen, reason: err.localizedDescription, httpStatus: status)
        }
      }
    }
  }

  private func scheduleWsReconnectLocked(gen: Int) {
    clearBoundTransientLocked(clearPairSession: false)
    wsPingTimer?.cancel()
    wsPingTimer = nil
    wsTask?.cancel()
    wsTask = nil
    wsSession?.invalidateAndCancel()
    wsSession = nil

    // Exponential backoff 3/6/12/24/30s cap + jitter (was a fixed 3s
    // retry forever, which hammered the Worker during outages and
    // made the phone flap). Attempt resets on the first frame of a
    // new connection and on wake/path recovery.
    wsReconnectAttempt += 1
    let baseSec = min(30.0, 3.0 * pow(2.0, Double(min(wsReconnectAttempt - 1, 4))))
    let delaySec = baseSec + Double.random(in: 0...1.0)
    state.error = "公网中继断开，\(Int(delaySec.rounded())) 秒后自动重连（第 \(wsReconnectAttempt) 次）…"
    publishStateLocked()
    relayLog("ws reconnect scheduled attempt=\(wsReconnectAttempt) delaySec=\(String(format: "%.1f", delaySec))")
    wsReconnectTimer?.cancel()
    let timer = DispatchSource.makeTimerSource(queue: queue)
    timer.schedule(deadline: .now() + delaySec)
    timer.setEventHandler { [weak self] in
      guard let self, self.wsActiveGen == gen, self.config.enabled, !self.isSystemSleeping else { return }
      self.wsReconnectTimer = nil
      self.startRemoteWsLocked()
    }
    timer.resume()
    wsReconnectTimer = timer
  }

  private func handleRemoteWsTextLocked(_ text: String, task: URLSessionWebSocketTask, gen: Int) {
    guard
      let data = text.data(using: .utf8),
      let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
      let msgType = obj["type"] as? String
    else { return }

    if msgType == "presence" || msgType == "pong" {
      state.remoteConnected = true
      if let clients = obj["clients"] as? Int {
        state.connectedPeers = clients
      }
      syncRelayAllowsLocked(gen: gen)
      publishStateLocked()
      return
    }

    if msgType == "pair" {
      handlePairFrameLocked(obj)
      return
    }
    if msgType == "e2ee2" {
      handleE2ee2FrameLocked(obj)
      return
    }
    if msgType == "relay-ack" || msgType == "error" {
      // relay-ack: control applied. error: peer_offline/host_offline/
      // rate_limited notices for frames we sent — nothing to reconcile
      // host-side; phones reconcile via dispatchStatus after reconnect.
      return
    }

    guard
      msgType == "e2ee",
      let ivB64 = obj["iv"] as? String,
      let ctB64 = obj["ct"] as? String,
      let ivData = Data(base64Encoded: ivB64),
      let ctPlusTag = Data(base64Encoded: ctB64),
      ctPlusTag.count > 16,
      let keyData = Self.decodeBase64Url(config.e2eeKey),
      keyData.count == 32
    else { return }

    let symKey = SymmetricKey(data: keyData)
    let ciphertext = ctPlusTag.prefix(ctPlusTag.count - 16)
    let tag = ctPlusTag.suffix(16)
    guard
      let nonce = try? AES.GCM.Nonce(data: ivData),
      let box = try? AES.GCM.SealedBox(nonce: nonce, ciphertext: ciphertext, tag: tag),
      let plainData = try? AES.GCM.open(box, using: symKey),
      let req = try? JSONSerialization.jsonObject(with: plainData) as? [String: Any],
      let reqId = req["id"] as? String,
      let method = req["method"] as? String
    else { return }

    let sendEncryptedError: (String) -> Void = { errMsg in
      let respObj: [String: Any] = ["id": reqId, "ok": false, "dir": "h2c", "roomId": self.config.roomId, "error": errMsg]
      guard
        let respPlain = try? JSONSerialization.data(withJSONObject: respObj),
        let sealed = try? AES.GCM.seal(respPlain, using: symKey)
      else { return }
      var combinedCt = Data()
      combinedCt.append(sealed.ciphertext)
      combinedCt.append(sealed.tag)
      let envelope: [String: Any] = [
        "v": 1,
        "type": "e2ee",
        "id": reqId,
        "iv": Data(sealed.nonce).base64EncodedString(),
        "ct": combinedCt.base64EncodedString(),
      ]
      if let envData = try? JSONSerialization.data(withJSONObject: envelope),
         let envStr = String(data: envData, encoding: .utf8) {
        task.send(.string(envStr)) { _ in }
      }
    }

    let now = nowMs()
    if let dir = req["dir"] as? String, dir != "c2h" { return }
    if let rRoom = req["roomId"] as? String, !rRoom.isEmpty, rRoom != config.roomId { return }
    if let tsNum = req["ts"] as? NSNumber {
      let skew = abs(now - tsNum.int64Value)
      if skew > 90_000 {
        sendEncryptedError("请求时间戳偏差超过 90 秒，请检查手机与电脑系统时间后重试")
        return
      }
    } else {
      sendEncryptedError("手机端页面版本过旧（缺少安全时间戳），请下拉刷新或重新打开自托管的手机端页面升级后再试")
      return
    }
    let replayKey = "\(reqId):\(ivB64)"
    seenE2eeReplayKeys = seenE2eeReplayKeys.filter { now - $0.value <= 120_000 }
    if seenE2eeReplayKeys.count > 2048 {
      seenE2eeReplayKeys.removeAll(keepingCapacity: true)
    }
    if seenE2eeReplayKeys[replayKey] != nil { return }
    seenE2eeReplayKeys[replayKey] = now

    let params = (req["params"] as? [String: Any]) ?? [:]
    state.lastClientAtMs = now
    publishStateLocked()

    let handler = self.rpcHandler
    let roomIdForResp = self.config.roomId
    Task { @MainActor in
      let res = await handler(method, params, .legacyRelay)
      var respObj: [String: Any] = ["id": reqId, "ok": res.ok, "dir": "h2c", "roomId": roomIdForResp]
      if let d = res.data { respObj["data"] = d }
      if let e = res.error { respObj["error"] = e }
      guard
        let respPlain = try? JSONSerialization.data(withJSONObject: respObj),
        let sealed = try? AES.GCM.seal(respPlain, using: symKey)
      else { return }
      var combinedCt = Data()
      combinedCt.append(sealed.ciphertext)
      combinedCt.append(sealed.tag)
      let envelope: [String: Any] = [
        "v": 1,
        "type": "e2ee",
        "id": reqId,
        "iv": Data(sealed.nonce).base64EncodedString(),
        "ct": combinedCt.base64EncodedString(),
      ]
      guard
        let envData = try? JSONSerialization.data(withJSONObject: envelope),
        let envStr = String(data: envData, encoding: .utf8)
      else { return }
      task.send(.string(envStr)) { _ in }
    }
  }
}
