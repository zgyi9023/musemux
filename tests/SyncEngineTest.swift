import Foundation

// Milestone C acceptance (Mac): two simulated stores against a local
// temporary WebDAV server (python3, in-memory). Compile together with
// macos/Sources/Models.swift, CookieAndCrypto.swift, SyncEngine.swift:
//   cp tests/SyncEngineTest.swift /tmp/main.swift
//   swiftc -O -framework CryptoKit macos/Sources/Models.swift \
//     macos/Sources/CookieAndCrypto.swift macos/Sources/SyncEngine.swift \
//     /tmp/main.swift -o /tmp/sync-test && /tmp/sync-test

var failures = 0
func check(_ cond: Bool, _ label: String) {
  if cond { print("PASS \(label)") } else { failures += 1; print("FAIL \(label)") }
}

let serverCode = """
import http.server, threading
files = {}
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        body = files.get(self.path)
        if body is None:
            self.send_response(404); self.send_header('Content-Length','0'); self.end_headers()
        else:
            self.send_response(200); self.send_header('Content-Length',str(len(body))); self.end_headers()
            self.wfile.write(body)
    def do_PUT(self):
        n = int(self.headers.get('Content-Length') or 0)
        files[self.path] = self.rfile.read(n)
        self.send_response(201); self.send_header('Content-Length','0'); self.end_headers()
    def do_MKCOL(self):
        self.send_response(201); self.send_header('Content-Length','0'); self.end_headers()
http.server.ThreadingHTTPServer(('127.0.0.1', 18765), H).serve_forever()
"""

func makeStore(deviceId: String, alias: String = "成员A") -> MuseStoreFile {
  var store = StorePersistence.createDefaultStore()
  store.accounts = [
    MuseAccountRecord(
      id: "acc-1", alias: alias, email: "a@example.org", displayName: nil,
      note: "", createdAtMs: 1000, autoAlias: false, proxyUrl: nil, timezone: nil,
      avatarUrl: nil, quotaText: nil, quotaPercent: nil, quotaDetail: nil,
      authState: "authenticated", cookieExpiresAtMs: nil, cookieSessionOnly: false,
      lastSyncedAtMs: nil
    ),
    MuseAccountRecord(
      id: "acc-2", alias: "成员B", email: nil, displayName: nil,
      note: "", createdAtMs: 1001, autoAlias: false, proxyUrl: nil, timezone: nil,
      avatarUrl: nil, quotaText: nil, quotaPercent: nil, quotaDetail: nil,
      authState: "unknown", cookieExpiresAtMs: nil, cookieSessionOnly: false,
      lastSyncedAtMs: nil
    ),
  ]
  store.groupChats = [
    GroupChatRecord(
      id: "g1", name: "群一",
      members: [MemberKey(kind: "muse", id: "acc-1"), MemberKey(kind: "muse", id: "acc-2")],
      createdAtMs: 1000,
      messages: [
        GroupChatMessage(
          id: "m1", role: "user", sender: nil, senderName: "我",
          content: "第一条", createdAtMs: 2000, status: "done",
          targets: [], error: nil, stageLabel: nil, hopDepth: nil, autoRoutedChannel: nil
        )
      ],
      sharedContext: "", sharedSkills: [], memberRoles: [],
      workflowMode: "parallel", maxRelayHops: 2, threadBindings: []
    )
  ]
  store.syncState.deviceId = deviceId
  return store
}

let sem = DispatchSemaphore(value: 0)
Task {
  let proc = Process()
  proc.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
  proc.arguments = ["-c", serverCode]
  try? proc.run()
  defer { proc.terminate() }
  try? await Task.sleep(nanoseconds: 700_000_000)

  let cfg = WebDavConfig(
    url: "http://127.0.0.1:18765/dav/", username: "u", password: "p",
    filename: "muse-switcher-sync.musebackup"
  )
  let pass = "test-passphrase-123"
  let artifactsDir = FileManager.default.temporaryDirectory
    .appendingPathComponent("sync-test-artifacts", isDirectory: true)

  func sync(_ store: MuseStoreFile, _ passphrase: String, _ now: Int64) async throws
    -> (MuseStoreFile, SyncResultInfo)
  {
    try await SyncEngine.syncViaWebDav(
      store: store, cfg: cfg, passphrase: passphrase,
      artifactsDir: artifactsDir, nowMs: now
    )
  }

  do {
    var a = makeStore(deviceId: "mac-test")
    var b = makeStore(deviceId: "android-test")
    (a, _) = try await sync(a, pass, 10_000)
    (b, _) = try await sync(b, pass, 11_000)
    check(b.accounts.first(where: { $0.id == "acc-1" })?.alias == "成员A", "pairing config")
    check(b.groupChats[0].messages.count == 1, "pairing messages")

    // B renames + adds message; A pulls both.
    b.accounts[0].alias = "成员A改"
    b.groupChats[0].messages.append(GroupChatMessage(
      id: "m2", role: "assistant", sender: MemberKey(kind: "muse", id: "acc-1"),
      senderName: "成员A改", content: "第二条", createdAtMs: 3000, status: "done",
      targets: [], error: nil, stageLabel: nil, hopDepth: nil, autoRoutedChannel: nil
    ))
    (b, _) = try await sync(b, pass, 12_000)
    (a, _) = try await sync(a, pass, 13_000)
    check(a.accounts[0].alias == "成员A改", "config B->A")
    check(a.groupChats[0].messages.map(\.id) == ["m1", "m2"], "messages B->A dedupe")

    // Offline catch-up: A writes offline, B changes settings + syncs,
    // A reconnects, B pulls; no duplicates.
    a.groupChats[0].messages.append(GroupChatMessage(
      id: "m3", role: "user", sender: nil, senderName: "我",
      content: "离线写的", createdAtMs: 4000, status: "done",
      targets: [], error: nil, stageLabel: nil, hopDepth: nil, autoRoutedChannel: nil
    ))
    b.settings.theme = "dark"
    (b, _) = try await sync(b, pass, 14_000)
    (a, _) = try await sync(a, pass, 15_000)
    check(a.settings.theme == "dark", "settings catch-up")
    (b, _) = try await sync(b, pass, 16_000)
    check(b.groupChats[0].messages.map(\.id) == ["m1", "m2", "m3"], "offline message catch-up")

    // Incremental size: one message change = one shard + manifest.
    a.groupChats[0].messages[2].content = "离线写的（改）"
    let inc: SyncResultInfo
    (a, inc) = try await sync(a, pass, 17_000)
    check(inc.pushedShards == 1, "incremental one shard (got \(inc.pushedShards))")
    print("INCREMENTAL uploaded=\(inc.uploadedBytes)B downloaded=\(inc.downloadedBytes)B")

    // Conflict: both rename before syncing.
    a.accounts[0].alias = "A版"
    b.accounts[0].alias = "B版"
    (a, _) = try await sync(a, pass, 18_000)
    let conflictRes: SyncResultInfo
    (b, conflictRes) = try await sync(b, pass, 19_000)
    check(conflictRes.conflictCount == 1, "conflict counted")
    check(b.syncState.conflicts.count == 1, "conflict copy kept")
    let kept = b.accounts[0].alias
    check(kept == "A版" || kept == "B版", "conflict winner applied")
    check(
      b.syncState.conflicts.first?.discardedPayloadJson.contains(kept == "A版" ? "B版" : "A版") == true,
      "conflict loser preserved"
    )
    (a, _) = try await sync(a, pass, 20_000)
    check(a.accounts[0].alias == kept, "conflict converges")

    // Deletion propagates and does not resurrect.
    a.groupChats[0].messages.removeAll { $0.id == "m1" }
    (a, _) = try await sync(a, pass, 21_000)
    (b, _) = try await sync(b, pass, 22_000)
    check(!b.groupChats[0].messages.contains(where: { $0.id == "m1" }), "deletion propagates")
    (a, _) = try await sync(a, pass, 23_000)
    check(!a.groupChats[0].messages.contains(where: { $0.id == "m1" }), "deletion no resurrect")

    // Wrong passphrase: throws, local untouched, correct sync still works.
    let c = makeStore(deviceId: "other-test", alias: "本地名")
    do {
      _ = try await sync(c, "wrong-passphrase-99", 24_000)
      check(false, "wrong passphrase throws")
    } catch {
      check("\(error)".contains("口令错误"), "wrong passphrase throws (\(error))")
    }
    let (c2, _) = try await sync(c, pass, 25_000)
    check(c2.accounts[0].alias == kept, "correct passphrase after wrong one (baseline wins)")
    check(c2.syncState.conflicts.contains(where: {
      $0.discardedPayloadJson.contains("本地名")
    }), "first-pairing local copy kept as conflict")

    // Manual package: encrypted, no login state, wrong pass throws.
    let pkg = try SyncEngine.exportPackage(store: a, passphrase: pass, artifactsDir: artifactsDir)
    check(!String(data: pkg, encoding: .utf8)!.contains("第二条"), "package encrypted at rest")
    let header = try SyncEngine.envelopeHeader(pkg)
    check(header.format == SYNC_FORMAT && header.iterations == 600_000, "package 600k iterations")
    var empty = StorePersistence.createDefaultStore()
    empty.syncState.deviceId = "fresh-test"
    let (merged, _) = try SyncEngine.importPackage(
      store: empty, raw: pkg, passphrase: pass, artifactsDir: artifactsDir, nowMs: 26_000)
    check(merged.accounts.count == 2, "package accounts")
    check(merged.accounts.allSatisfy { $0.authState == "unknown" }, "package no login state")
    check(merged.groupChats[0].messages.contains(where: { $0.content == "第二条" }), "package messages")
    do {
      _ = try SyncEngine.importPackage(
        store: empty, raw: pkg, passphrase: "wrong-passphrase-99", artifactsDir: artifactsDir)
      check(false, "package wrong passphrase throws")
    } catch {
      check("\(error)".contains("口令错误"), "package wrong passphrase throws")
    }
    do {
      _ = try SyncEngine.exportPackage(store: a, passphrase: "short", artifactsDir: artifactsDir)
      check(false, "short passphrase rejected")
    } catch {
      check("\(error)".contains("12"), "short passphrase rejected")
    }
    // Milestone D: auto-sync defaults OFF (incl. old configs without the
    // field) and is device-local (never in the synced settings payload).
    check(StorePersistence.createDefaultStore().settings.autoSyncEnabled == false,
          "auto-sync default off")
    let oldSettings = try JSONDecoder().decode(
      AppSettings.self, from: Data("{\"theme\":\"dark\"}".utf8))
    check(oldSettings.autoSyncEnabled == false, "old config auto-sync default off")
    var autoOn = a
    autoOn.settings.autoSyncEnabled = true
    let derivedAuto = SyncEngine.derivePayloads(store: autoOn, artifactsDir: artifactsDir)
    check(derivedAuto["settings:global"]?.payloadJson.contains("autoSync") == false,
          "auto-sync not synced")

    // Cross-platform wire check: export for the Kotlin harness and
    // import its package when present.
    let crossPkg = try SyncEngine.exportPackage(store: a, passphrase: pass, artifactsDir: artifactsDir)
    try crossPkg.write(to: URL(fileURLWithPath: "/tmp/pkg-from-mac.musesync"))
    let fromAndroid = URL(fileURLWithPath: "/tmp/pkg-from-android.musesync")
    if let raw = try? Data(contentsOf: fromAndroid) {
      var fresh = StorePersistence.createDefaultStore()
      fresh.syncState.deviceId = "mac-test"
      let (merged, _) = try SyncEngine.importPackage(
        store: fresh, raw: raw, passphrase: pass, artifactsDir: artifactsDir, nowMs: 27_000)
      check(merged.accounts.count == 2, "cross-platform android->mac accounts")
      check(
        merged.groupChats[0].messages.contains(where: { $0.content == "第一条" }),
        "cross-platform android->mac messages"
      )
      // No-op check: re-derived payloads must hash identically to the
      // Android records (canonical JSON).
      let derived = SyncEngine.derivePayloads(store: merged, artifactsDir: artifactsDir)
      for (recordId, known) in merged.syncState.known where !known.deleted && !recordId.hasPrefix("artifact:") {
        let payload = derived[recordId]?.payloadJson
        check(
          payload != nil && SyncEngine.sha256Hex(Data(payload!.utf8)) == known.payloadSha256,
          "canonical no-op \(recordId)"
        )
      }
      print("CROSS-PLATFORM android->mac package OK (canonical no-op verified)")
    }
  } catch {
    failures += 1
    print("FAIL unexpected error: \(error)")
  }
  print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
  sem.signal()
}
sem.wait()
exit(failures == 0 ? 0 : 1)
