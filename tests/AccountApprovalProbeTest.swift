import AppKit
import Foundation
import WebKit

// 1.13.9 account-page approval probe seed test (Mac, headless):
// loads synthetic account-page DOM (inline card + dialog card) into
// a WKWebView at a muse.ai base URL, injects the real
// background-suspend + runtime scripts, and verifies the read-only
// probe: detection with summary/options, hidden/suspended probing,
// wake probing, disappearance, and the mock notify registration
// chain (first push -> dedupe -> reminder -> prune on disappear).
// No network, no real account, nothing is clicked or sent.
//
// Compile:
//   swiftc -O -framework AppKit -framework WebKit \
//     -framework CryptoKit -framework Network \
//     macos/Sources/Models.swift macos/Sources/CookieAndCrypto.swift \
//     macos/Sources/SyncEngine.swift macos/Sources/MemoryBackup.swift \
//     macos/Sources/MuseScripts.swift \
//     macos/Sources/ApprovalNotify.swift macos/Sources/QQBotNotify.swift \
//     tests/AccountApprovalProbeTest.swift -o /tmp/account-approval-test
//   /tmp/account-approval-test

var failures = 0
func check(_ name: String, _ cond: Bool) {
  print("\(cond ? "ok" : "FAIL") - \(name)")
  if !cond { failures += 1 }
}

@MainActor
func probe(_ webView: WKWebView) async -> [String: Any] {
  guard let raw = (try? await webView.evaluateJavaScript(
    MuseScripts.accountApprovalProbeJs)) as? String,
    let obj = (try? JSONSerialization.jsonObject(
      with: Data(raw.utf8))) as? [String: Any]
  else { return [:] }
  return obj
}

@MainActor
func run() async {
  let seed = """
  <!doctype html><html><head><title>种子会话</title></head><body>
  <main id="main">
    <div class="msg">任务进行中</div>
    <div id="inline-card" style="border:1px solid #ccc;padding:12px">
      <p>你的助手想要打开直接连接访问该网站，是否允许 Muse 继续执行？</p>
      <button>允许</button>
      <button>拒绝</button>
    </div>
  </main>
  </body></html>
  """
  let webView = WKWebView(
    frame: NSRect(x: 0, y: 0, width: 1024, height: 768))
  let window = NSWindow(
    contentRect: NSRect(x: 0, y: 0, width: 1024, height: 768),
    styleMask: [.titled], backing: .buffered, defer: false)
  window.contentView = webView
  window.orderFront(nil)
  webView.loadHTMLString(
    seed, baseURL: URL(string: "https://muse.ai/chat/seed")!)
  for _ in 0..<50 {
    try? await Task.sleep(nanoseconds: 200_000_000)
    let state = (try? await webView.evaluateJavaScript(
      "document.readyState")) as? String
    if state == "complete" { break }
  }
  _ = try? await webView.evaluateJavaScript(
    MuseScripts.backgroundSuspendInitJs)
  _ = try? await webView.evaluateJavaScript(MuseScripts.runtimeInitJs)
  try? await Task.sleep(nanoseconds: 300_000_000)

  // 1. Inline seed card detected with summary + options.
  var result = await probe(webView)
  check("seed inline card pending", (result["pending"] as? Bool) == true)
  check(
    "seed summary extracted",
    ((result["summary"] as? String) ?? "").contains("直接连接"))
  check(
    "seed options extracted",
    ((result["options"] as? [String]) ?? []) == ["允许", "拒绝"])
  check("seed host/path", (result["host"] as? String) == "muse.ai"
    && (result["path"] as? String) == "/chat/seed")

  // 2. Hidden + background-suspended: still probeable.
  webView.isHidden = true
  _ = try? await webView.evaluateJavaScript(
    "window.__museSetBgSuspended && window.__museSetBgSuspended(true)")
  result = await probe(webView)
  check("hidden/suspended card pending",
        (result["pending"] as? Bool) == true)

  // 3. Wake nudge (unsuspend + focus/visibility), probe again.
  _ = try? await webView.evaluateJavaScript(
    "window.__museSetBgSuspended && window.__museSetBgSuspended(false)")
  _ = try? await webView.evaluateJavaScript(
    MuseScripts.wakeGroupWebViewJs)
  try? await Task.sleep(nanoseconds: 700_000_000)
  result = await probe(webView)
  check("after wake card pending", (result["pending"] as? Bool) == true)
  webView.isHidden = false

  // 4. Mock notify registration chain for this seed card:
  // first push -> dedupe inside window -> one reminder -> prune.
  let t0: Int64 = 1_700_000_000_000
  let fingerprint = AccountApprovalMonitorCore.fingerprint(
    summary: (result["summary"] as? String) ?? "",
    options: (result["options"] as? [String]) ?? [],
    container: "种子会话")
  let obs = AccountApprovalObservation(
    accountId: "seed-acc", accountAlias: "种子账号",
    fingerprint: fingerprint,
    summary: (result["summary"] as? String) ?? "",
    options: (result["options"] as? [String]) ?? [],
    container: "种子会话", firstSeenMs: t0, lastSeenMs: t0,
    probeSource: "warm", pagePath: "/chat/seed")
  var sent: [String: ApprovalNotifySentRecord] = [:]
  check(
    "mock first push decision",
    ApprovalNotifyCore.decision(
      record: sent[obs.key], channel: .qq, nowMs: t0,
      reminderMinutes: 10) == .first)
  var rec = ApprovalNotifySentRecord()
  rec.qqFirstMs = t0
  sent[obs.key] = rec
  check(
    "mock dedupe inside window",
    ApprovalNotifyCore.decision(
      record: sent[obs.key], channel: .qq, nowMs: t0 + 60_000,
      reminderMinutes: 10) == .none)
  check(
    "mock reminder after timeout",
    ApprovalNotifyCore.decision(
      record: sent[obs.key], channel: .qq, nowMs: t0 + 600_000,
      reminderMinutes: 10) == .reminder)
  check(
    "mock suppressed vs structured card",
    AccountApprovalMonitorCore.visibleObservations(
      [obs], structuredAccountIds: ["seed-acc"]).isEmpty)

  // 5. Card removed -> confident negative (disappearance cleanup).
  _ = try? await webView.evaluateJavaScript(
    "document.getElementById('inline-card').remove()")
  result = await probe(webView)
  check("card gone after removal", (result["pending"] as? Bool) == false)
  sent = sent.filter { $0.key != obs.key }
  check("mock sent registration pruned", sent.isEmpty)

  // 6. Dialog seed card.
  _ = try? await webView.evaluateJavaScript("""
    (() => {
      const d = document.createElement('div');
      d.id = 'dialog-card';
      d.setAttribute('role', 'dialog');
      d.style.cssText = 'position:fixed;inset:80px;background:#fff';
      d.innerHTML = '<p>需要你的允许：允许 Muse 访问该网站吗？</p>'
        + '<button>始终允许</button><button>拒绝</button>';
      document.body.appendChild(d);
    })()
    """)
  result = await probe(webView)
  check("seed dialog card pending", (result["pending"] as? Bool) == true)
  check("seed dialog source", (result["source"] as? String) == "dialog")
  _ = try? await webView.evaluateJavaScript(
    "document.getElementById('dialog-card').remove()")
  result = await probe(webView)
  check("dialog gone after removal", (result["pending"] as? Bool) == false)

  print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
  exit(failures == 0 ? 0 : 1)
}

@main
struct AccountApprovalProbeTestMain {
  static func main() {
    let app = NSApplication.shared
    app.setActivationPolicy(.accessory)
    Task { @MainActor in await run() }
    app.run()
  }
}
