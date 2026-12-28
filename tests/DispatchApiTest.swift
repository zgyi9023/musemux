import Foundation
// Stubs for symbols DispatchApi.swift uses from the app target.
struct AppError: LocalizedError { let message: String; init(_ m: String) { message = m }
  var errorDescription: String? { message } }
func generateRandomHex(_ n: Int) -> String { String(repeating: "ab", count: n) }

@main struct T {
  static func main() async {
    var failures = 0
    func check(_ name: String, _ cond: Bool) {
      print("\(cond ? "ok" : "FAIL") - \(name)"); if !cond { failures += 1 }
    }
    // Request parsing
    let raw = "POST /dispatch HTTP/1.1\r\nHost: 127.0.0.1\r\nX-Dispatch-Token: abc\r\nContent-Length: 2\r\n\r\n{}"
    let req = DispatchApiServer.parseRequest(Data(raw.utf8))
    check("parse method/path", req?.method == "POST" && req?.path == "/dispatch")
    check("parse header lowercased", req?.headers["x-dispatch-token"] == "abc")
    check("parse body", req?.body == Data("{}".utf8))
    let partial = "POST /dispatch HTTP/1.1\r\nContent-Length: 10\r\n\r\n{}"
    check("incomplete body waits", DispatchApiServer.parseRequest(Data(partial.utf8)) == nil)
    // Query parsing (percent-encoded account alias) + limit clamp
    let q = DispatchApiServer.parseRequest(Data(
      "GET /sessions?account=%E5%B0%8F%E4%B8%80&limit=999 HTTP/1.1\r\nHost: x\r\n\r\n".utf8))
    check("query path stripped", q?.path == "/sessions")
    check("query account decoded", q?.query["account"] == "成员甲")
    check("limit clamp max", DispatchApiServer.clampLimit("999", default: 30, max: 100) == 100)
    check("limit clamp min", DispatchApiServer.clampLimit("0", default: 20, max: 50) == 1)
    check("limit default", DispatchApiServer.clampLimit(nil, default: 20, max: 50) == 20)
    check("limit garbage default", DispatchApiServer.clampLimit("abc", default: 20, max: 50) == 20)

    // Token file 0600 + live server auth/routing with mocked dispatch
    let dir = FileManager.default.temporaryDirectory.appendingPathComponent("dispatch-test-\(UUID().uuidString)")
    try! FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let server = DispatchApiServer(userDataDir: dir, port: 18499)
    server.onMembers = { ["members": [["name": "成员B"]]] }
    server.onDispatch = { body in ["dispatchId": "test-1", "echo": body["text"] as? String ?? ""] }
    server.onGroups = { ["groups": [["name": "测试", "memberCount": 6]]] }
    server.onCreateGroup = { body in
      ["name": body["name"] as? String ?? "", "created": true, "memberCount": 6]
    }
    server.onStatus = { id in id == "test-1" ? ["status": "waiting_confirmation"] : nil }
    server.onSessions = { query in
      ["account": query["account"] ?? "",
       "limit": DispatchApiServer.clampLimit(query["limit"], default: 30, max: 100),
       "sessions": [["session": "https://muse.ai/chat/1", "title": "示例会话",
                     "active": true, "source": "muse"]]]
    }
    server.onMessages = { query in
      ["account": query["account"] ?? "", "session": query["session"] ?? "",
       "limit": DispatchApiServer.clampLimit(query["limit"], default: 20, max: 50),
       "messages": [["role": "assistant", "content": "示例回复"]], "count": 1]
    }
    server.start()
    try! await Task.sleep(nanoseconds: 800_000_000)
    check("server running", server.running)
    let attrs = try! FileManager.default.attributesOfItem(atPath: server.tokenFile.path)
    check("token file 0600", (attrs[.posixPermissions] as? NSNumber)?.intValue == 0o600)
    let token = try! String(contentsOf: server.tokenFile, encoding: .utf8)
      .trimmingCharacters(in: .whitespacesAndNewlines)

    func call(_ path: String, method: String = "GET", token: String?, body: String? = nil) async -> (Int, String) {
      var r = URLRequest(url: URL(string: "http://127.0.0.1:18499\(path)")!)
      r.httpMethod = method
      if let token { r.setValue(token, forHTTPHeaderField: "X-Dispatch-Token") }
      if let body { r.httpBody = Data(body.utf8) }
      let (data, resp) = try! await URLSession.shared.data(for: r)
      return ((resp as! HTTPURLResponse).statusCode, String(data: data, encoding: .utf8) ?? "")
    }
    check("no token rejected", await call("/health", token: nil).0 == 401)
    check("wrong token rejected", await call("/health", token: "wrong").0 == 401)
    let health = await call("/health", token: token)
    check("health ok", health.0 == 200 && health.1.contains("switcher-dispatch"))
    let members = await call("/members", token: token)
    check("members mocked", members.0 == 200 && members.1.contains("成员B"))
    let disp = await call("/dispatch", method: "POST", token: token, body: "{\"text\":\"hi\"}")
    check("dispatch mocked", disp.0 == 200 && disp.1.contains("test-1"))
    let st = await call("/dispatch/test-1", token: token)
    check("status waiting_confirmation", st.0 == 200 && st.1.contains("waiting_confirmation"))
    let groups = await call("/groups", token: token)
    check("groups mocked", groups.0 == 200 && groups.1.contains("测试"))
    check("groups no token rejected", await call("/groups", token: nil).0 == 401)
    let created = await call("/groups", method: "POST", token: token, body: "{\"name\":\"示例群\"}")
    check("create group mocked", created.0 == 200 && created.1.contains("示例群") && created.1.contains("true"))
    check("create group no token rejected", await call("/groups", method: "POST", token: nil, body: "{}").0 == 401)
    check("unknown id 404", await call("/dispatch/nope", token: token).0 == 404)
    // Read-only sessions/messages: auth + query passthrough + clamp
    check("sessions no token rejected",
          await call("/sessions?account=%E5%B0%8F%E4%B8%80", token: nil).0 == 401)
    let sess = await call("/sessions?account=%E5%B0%8F%E4%B8%80&limit=999", token: token)
    check("sessions ok + clamped", sess.0 == 200 && sess.1.contains("示例会话")
          && sess.1.contains("\"limit\":100"))
    let msgs = await call(
      "/messages?account=%E5%B0%8F%E4%B8%80&session=direct%3Aabc&limit=3", token: token)
    check("messages ok", msgs.0 == 200 && msgs.1.contains("示例回复")
          && msgs.1.contains("direct:abc"))
    check("messages no token rejected",
          await call("/messages?account=x", token: nil).0 == 401)
    let chatsAlias = await call("/chats?account=%E5%B0%8F%E4%BA%8C", token: token)
    check("chats alias ok", chatsAlias.0 == 200 && chatsAlias.1.contains("示例会话"))
    server.stop()
    print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
    exit(failures == 0 ? 0 : 1)
  }
}
