import Foundation
import Network

/// Fully-automatic dispatch API (v1.9.9): loopback-only HTTP server so the
/// main Muse (via SSH to this Mac) can dispatch tasks to group members
/// without the user pasting messages. Token auth from a 0600 file in the
/// app data dir. Never returns cookies/tokens; approval cards still
/// suspend (status surfaces waiting_confirmation), never auto-approved.
final class DispatchApiServer: @unchecked Sendable {
  static let port = 18422
  let listenPort: Int
  private let queue = DispatchQueue(label: "com.museswitcher.dispatch.api", qos: .userInitiated)
  private var listener: NWListener?
  private(set) var running = false
  let tokenFile: URL
  private var token: String = ""

  // Handlers supplied by AppController (main-actor work inside).
  var onMembers: (() async -> [String: Any])?
  var onGroups: (() async -> [String: Any])?
  var onCreateGroup: (([String: Any]) async throws -> [String: Any])?
  var onDispatch: (([String: Any]) async throws -> [String: Any])?
  var onStatus: ((String) async -> [String: Any]?)?
  var onNudge: ((String, String?) async throws -> [String: Any])?
  // 1.13.0 read-only single-chat endpoints (query params dict).
  var onSessions: (([String: String]) async throws -> [String: Any])?
  var onMessages: (([String: String]) async throws -> [String: Any])?

  init(userDataDir: URL, port: Int = DispatchApiServer.port) {
    tokenFile = userDataDir.appendingPathComponent("dispatch-api-token")
    listenPort = port
  }

  /// Pagination clamp shared by the read-only endpoints.
  static func clampLimit(_ raw: String?, default def: Int, max cap: Int) -> Int {
    guard let raw, let v = Int(raw) else { return def }
    return max(1, min(cap, v))
  }

  func ensureToken() -> Bool {
    if let existing = try? String(contentsOf: tokenFile, encoding: .utf8) {
      let t = existing.trimmingCharacters(in: .whitespacesAndNewlines)
      if t.count >= 32 { token = t; return true }
    }
    let t = generateRandomHex(32)
    do {
      try t.write(to: tokenFile, atomically: true, encoding: .utf8)
      try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: tokenFile.path)
      token = t
      return true
    } catch { return false }
  }

  func start() {
    guard listener == nil, ensureToken() else { return }
    do {
      let params = NWParameters.tcp
      params.allowLocalEndpointReuse = true
      guard let nwPort = NWEndpoint.Port(rawValue: UInt16(listenPort)) else { return }
      params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: nwPort)
      let l = try NWListener(using: params)
      l.stateUpdateHandler = { [weak self] state in
        if case .ready = state { self?.running = true }
        if case .failed = state { self?.running = false }
        if case .cancelled = state { self?.running = false }
      }
      l.newConnectionHandler = { [weak self] conn in self?.handle(conn) }
      listener = l
      l.start(queue: queue)
    } catch { running = false }
  }

  func stop() {
    listener?.cancel()
    listener = nil
    running = false
  }

  private func authorized(_ headers: [String: String]) -> Bool {
    guard !token.isEmpty else { return false }
    let provided = headers["x-dispatch-token"] ?? ""
    // Constant-time compare.
    let a = Array(provided.utf8), b = Array(token.utf8)
    guard a.count == b.count else { return false }
    var diff: UInt8 = 0
    for i in a.indices { diff |= a[i] ^ b[i] }
    return diff == 0
  }

  private func handle(_ conn: NWConnection) {
    conn.start(queue: queue)
    var buffer = Data()
    func receive() {
      conn.receive(minimumIncompleteLength: 1, maximumLength: 65536) { [weak self] data, _, isComplete, error in
        guard let self else { conn.cancel(); return }
        if let data { buffer.append(data) }
        if let req = Self.parseRequest(buffer) {
          Task { await self.route(conn, req) }
          return
        }
        if isComplete || error != nil || buffer.count > 8 * 1024 * 1024 {
          self.respond(conn, status: 400, obj: ["error": "bad request"])
          return
        }
        receive()
      }
    }
    receive()
  }

  struct Request {
    var method: String; var path: String; var query: [String: String]
    var headers: [String: String]; var body: Data
  }

  static func parseRequest(_ data: Data) -> Request? {
    guard let headerEnd = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
    let headerData = data.subdata(in: 0..<headerEnd.lowerBound)
    guard let headerText = String(data: headerData, encoding: .utf8) else { return nil }
    let lines = headerText.split(separator: "\r\n").map(String.init)
    guard let first = lines.first else { return nil }
    let parts = first.split(separator: " ").map(String.init)
    guard parts.count >= 2 else { return nil }
    var headers: [String: String] = [:]
    for line in lines.dropFirst() {
      if let idx = line.firstIndex(of: ":") {
        headers[line[..<idx].lowercased().trimmingCharacters(in: .whitespaces)] =
          line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
      }
    }
    let bodyStart = headerEnd.upperBound
    let contentLength = Int(headers["content-length"] ?? "0") ?? 0
    guard data.count - bodyStart >= contentLength else { return nil }
    let body = contentLength > 0 ? data.subdata(in: bodyStart..<(bodyStart + contentLength)) : Data()
    let target = parts[1]
    let path = target.split(separator: "?").first.map(String.init) ?? target
    var query: [String: String] = [:]
    if let qIdx = target.firstIndex(of: "?") {
      let qs = String(target[target.index(after: qIdx)...])
      for pair in qs.split(separator: "&") {
        let kv = pair.split(separator: "=", maxSplits: 1).map(String.init)
        guard let k = kv.first, !k.isEmpty else { continue }
        let v = kv.count > 1 ? kv[1] : ""
        query[k.removingPercentEncoding ?? k] =
          v.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? v
      }
    }
    return Request(method: parts[0], path: path, query: query, headers: headers, body: body)
  }

  private func route(_ conn: NWConnection, _ req: Request) async {
    guard authorized(req.headers) else {
      respond(conn, status: 401, obj: ["error": "unauthorized"]); return
    }
    do {
      switch (req.method, req.path) {
      case ("GET", "/health"):
        respond(conn, status: 200, obj: ["ok": true, "service": "switcher-dispatch", "port": listenPort,
                                         "version": "1.13.10",
                                         "readOnly": ["sessions", "messages"]])
      case ("GET", "/sessions"), ("GET", "/chats"):
        guard let onSessions else { throw AppError("sessions unavailable") }
        respond(conn, status: 200, obj: try await onSessions(req.query))
      case ("GET", "/messages"), ("GET", "/chats/messages"):
        guard let onMessages else { throw AppError("messages unavailable") }
        respond(conn, status: 200, obj: try await onMessages(req.query))
      case ("GET", "/members"):
        respond(conn, status: 200, obj: await onMembers?() ?? ["members": []])
      case ("GET", "/groups"):
        respond(conn, status: 200, obj: await onGroups?() ?? ["groups": []])
      case ("POST", "/groups"):
        let body = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any] ?? [:]
        guard let onCreateGroup else { throw AppError("group creation unavailable") }
        respond(conn, status: 200, obj: try await onCreateGroup(body))
      case ("POST", "/dispatch"):
        let body = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any] ?? [:]
        guard let onDispatch else { throw AppError("dispatch unavailable") }
        respond(conn, status: 200, obj: try await onDispatch(body))
      default:
        if req.method == "GET", req.path.hasPrefix("/dispatch/") {
          let id = String(req.path.dropFirst("/dispatch/".count))
          if let obj = await onStatus?(id) { respond(conn, status: 200, obj: obj) }
          else { respond(conn, status: 404, obj: ["error": "unknown dispatch id"]) }
        } else if req.method == "POST", req.path.hasPrefix("/dispatch/"), req.path.hasSuffix("/nudge") {
          let id = String(req.path.dropFirst("/dispatch/".count).dropLast("/nudge".count))
          let body = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any] ?? [:]
          guard let onNudge else { throw AppError("nudge unavailable") }
          respond(conn, status: 200, obj: try await onNudge(id, body["text"] as? String))
        } else {
          respond(conn, status: 404, obj: ["error": "not found"])
        }
      }
    } catch {
      respond(conn, status: 400, obj: ["error": "\(error)"])
    }
  }

  private func respond(_ conn: NWConnection, status: Int, obj: [String: Any]) {
    let body = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{}".utf8)
    let reason = [200: "OK", 400: "Bad Request", 401: "Unauthorized", 404: "Not Found"][status] ?? "OK"
    var head = "HTTP/1.1 \(status) \(reason)\r\nContent-Type: application/json\r\n"
    head += "Content-Length: \(body.count)\r\nConnection: close\r\n\r\n"
    var out = Data(head.utf8); out.append(body)
    conn.send(content: out, completion: .contentProcessed { _ in conn.cancel() })
  }
}
