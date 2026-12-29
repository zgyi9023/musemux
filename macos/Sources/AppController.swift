import AppKit
import CryptoKit
import Foundation
import UniformTypeIdentifiers
import UserNotifications
import WebKit

private func deterministicDataStoreUUID(for accountId: String) -> UUID {
  if let u = UUID(uuidString: accountId) { return u }
  let digest = Array(SHA256.hash(data: Data("muse-account:\(accountId)".utf8)))
  var b = Array(digest.prefix(16))
  b[6] = (b[6] & 0x0f) | 0x50
  b[8] = (b[8] & 0x3f) | 0x80
  return UUID(uuid: (b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7], b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]))
}

private func isSafeExternalHttpUrl(_ url: URL) -> Bool {
  guard let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return false }
  return !(url.host ?? "").isEmpty
}

private let SIDEBAR_WIDTH: CGFloat = 284
private let TOP_BAR_HEIGHT: CGFloat = 44
private let ACCOUNT_SUBBAR_HEIGHT: CGFloat = 78 // 44px main subbar + 34px quick-prompt bar
private let SPLIT_HEADER_HEIGHT: CGFloat = 32
private let SPLIT_DIVIDER_WIDTH: CGFloat = 6
private let MAX_WARM_VIEWS = 8

@MainActor
final class ShellWebView: WKWebView {
  var lastMouseDownEvent: NSEvent?

  override func mouseDown(with event: NSEvent) {
    lastMouseDownEvent = event
    super.mouseDown(with: event)
  }
}

@MainActor
private final class WeakSpaceBridgeHandler: NSObject, WKScriptMessageHandler {
  weak var controller: AppController?
  init(controller: AppController) { self.controller = controller }
  func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
    guard message.name == "museSpaceBridge", let body = message.body as? [String: Any] else { return }
    controller?.handleChildSpaceBridgeMessage(body)
  }
}

@MainActor
final class WarmMuseView: NSObject, WKNavigationDelegate, WKUIDelegate, WKDownloadDelegate {
  let accountId: String
  let webView: WKWebView
  let dataStore: WKWebsiteDataStore
  var ready: Bool = false
  var hasPaintedOnce: Bool = false
  var isForeground: Bool = false
  var bgSuspended: Bool = false
  var suspendTask: Task<Void, Never>?
  var lastUsedMs: Int64 = nowMs()
  var failRetryCount: Int = 0
  private var popupWindows: [NSWindow] = []
  private var pendingPopupWindows: Set<ObjectIdentifier> = []
  private var activeDownloads: [ObjectIdentifier: (id: String, url: URL)] = [:]
  weak var controller: AppController?

  init(accountId: String, account: MuseAccountRecord, frame: NSRect, controller: AppController) {
    self.accountId = accountId
    self.controller = controller
    let uuid = deterministicDataStoreUUID(for: accountId)
    let store = WKWebsiteDataStore(forIdentifier: uuid)
    if let proxyUrl = account.proxyUrl, let proxyCfg = makeProxyConfiguration(from: proxyUrl) {
      store.proxyConfigurations = [proxyCfg]
    } else {
      store.proxyConfigurations = []
    }
    self.dataStore = store

    let cfg = WKWebViewConfiguration()
    cfg.websiteDataStore = store
    cfg.preferences.javaScriptCanOpenWindowsAutomatically = true
    cfg.preferences.isElementFullscreenEnabled = true
    cfg.mediaTypesRequiringUserActionForPlayback = []
    let ucc = WKUserContentController()
    if let tz = account.timezone, !tz.isEmpty {
      ucc.addUserScript(WKUserScript(source: MuseScripts.timezoneOverrideJs(tz), injectionTime: .atDocumentStart, forMainFrameOnly: false))
    }
    ucc.addUserScript(WKUserScript(source: MuseScripts.backgroundRafInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: false))
    ucc.addUserScript(WKUserScript(source: MuseScripts.backgroundSuspendInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    ucc.addUserScript(WKUserScript(source: MuseScripts.netHookInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    ucc.addUserScript(WKUserScript(source: MuseScripts.runtimeInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    ucc.addUserScript(WKUserScript(source: MuseScripts.spaceChildFrameBridgeJs(accountId: accountId), injectionTime: .atDocumentEnd, forMainFrameOnly: false, in: .defaultClient))
    ucc.add(WeakSpaceBridgeHandler(controller: controller), contentWorld: .defaultClient, name: "museSpaceBridge")
    cfg.userContentController = ucc

    self.webView = WKWebView(frame: frame, configuration: cfg)
    super.init()
    self.webView.navigationDelegate = self
    self.webView.uiDelegate = self
    self.webView.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
    self.webView.allowsBackForwardNavigationGestures = true
  }

  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
    // Reveal deferred popup window ONLY when it actually commits a real web page (never for download-only popups!)
    if webView !== self.webView,
       let win = popupWindows.first(where: { $0.contentView === webView }),
       pendingPopupWindows.remove(ObjectIdentifier(win)) != nil {
      win.makeKeyAndOrderFront(nil)
    }
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    if webView !== self.webView {
      if let win = popupWindows.first(where: { $0.contentView === webView }) {
        if pendingPopupWindows.remove(ObjectIdentifier(win)) != nil {
          win.makeKeyAndOrderFront(nil)
        }
        let title = (webView.title ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if !title.isEmpty { win.title = "\(title) · Muse" }
      }
      return
    }
    ready = true
    failRetryCount = 0
    let accId = self.accountId
    controller?.emitSnapshot()
    Task { @MainActor [weak self] in
      guard let self, let ctrl = self.controller else { return }
      await ctrl.syncPluginsToView(self)
      await ctrl.probeAccountView(accId, forceQuota: false)
      // Give WebKit ~1.4s to paint its real first frame behind uiWebView, then mark hasPaintedOnce
      // so background views can safely hide (0% GPU burn in background, instant reveal on switch!)
      try? await Task.sleep(nanoseconds: 1_400_000_000)
      guard ctrl.isWarmViewCurrent(accId, view: self) else { return }
      self.hasPaintedOnce = true
      if !self.isForeground {
        ctrl.layoutWebViews()
      }
      if ctrl.accountMissingQuotaOrEmail(accId) || ctrl.isActiveAccount(accId) {
        await ctrl.probeAccountView(accId, forceQuota: ctrl.accountMissingQuotaOrEmail(accId))
      }
      if ctrl.isWarmViewCurrent(accId, view: self) && !self.isForeground {
        ctrl.scheduleBackgroundHibernate(for: self, delaySeconds: 1.5)
      }
    }
  }

  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
    handleNavigationError(error)
  }

  func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
    handleNavigationError(error)
  }

  func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
    ready = false
    hasPaintedOnce = false
    guard let ctrl = controller else { return }
    if isForeground || ctrl.isActiveAccount(accountId) {
      webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
    } else {
      ctrl.evictBrokenWarmView(accountId, view: self)
    }
  }

  private func handleNavigationError(_ error: Error) {
    let nsErr = error as NSError
    if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled { return }
    ready = false
    hasPaintedOnce = false
    guard let ctrl = controller else { return }
    if isForeground || ctrl.isActiveAccount(accountId) {
      if failRetryCount < 1 {
        failRetryCount += 1
        let accId = self.accountId
        Task { @MainActor [weak self] in
          try? await Task.sleep(nanoseconds: 1_200_000_000)
          guard let self, let c = self.controller, c.isWarmViewCurrent(accId, view: self), !self.ready else { return }
          self.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
        }
      }
    } else {
      ctrl.evictBrokenWarmView(accountId, view: self)
    }
  }

  func webView(
    _ webView: WKWebView,
    requestMediaCapturePermissionFor origin: WKSecurityOrigin,
    initiatedByFrame frame: WKFrameInfo,
    type: WKMediaCaptureType,
    decisionHandler: @escaping @MainActor (WKPermissionDecision) -> Void
  ) {
    let host = origin.host.lowercased()
    if host == "muse.ai" || host.hasSuffix(".muse.ai") || host == "meta.com" || host.hasSuffix(".meta.com") {
      decisionHandler(.grant)
    } else {
      decisionHandler(.prompt)
    }
  }

  func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
    let url = navigationAction.request.url
    let urlStr = url?.absoluteString ?? ""
    let host = (url?.host ?? "").lowercased()
    let scheme = (url?.scheme ?? "").lowercased()
    let hasExplicitPopupFeatures = windowFeatures.width != nil || windowFeatures.height != nil
    let isOAuthFlowUrl = urlStr.range(
      of: #"(?i)(/oauth|/authorize|/auth/|/login|/signin|/connect|[?&](client_id|redirect_uri|response_type|oauth_token|scope)=)"#,
      options: .regularExpression
    ) != nil
    let matchesDomain: (String) -> Bool = { domain in
      host == domain || host.hasSuffix(".\(domain)")
    }
    let oauthDomains = [
      "muse.ai", "meta.com", "facebook.com",
      "google.com", "googleapis.com", "googleusercontent.com",
      "apple.com", "icloud.com",
      "microsoft.com", "microsoftonline.com", "live.com", "onedrive.com", "sharepoint.com",
      "dropbox.com", "box.com", "notion.so", "notion.com",
      "github.com", "gitlab.com", "slack.com", "atlassian.com",
      "linear.app", "figma.com", "zoom.us", "discord.com",
      "x.com", "twitter.com", "spotify.com", "airtable.com",
      "calendly.com", "hubspot.com", "salesforce.com", "stripe.com"
    ]
    let isSafePopupScheme = url == nil || urlStr == "about:blank" || scheme == "https" || scheme == "http"
    let isMuseOrAuth = isSafePopupScheme && (
      url == nil
      || urlStr == "about:blank"
      || hasExplicitPopupFeatures
      || isOAuthFlowUrl
      || oauthDomains.contains(where: matchesDomain)
    )

    if !isMuseOrAuth, let externalUrl = url {
      if isSafeExternalHttpUrl(externalUrl) {
        NSWorkspace.shared.open(externalUrl)
      }
      return nil
    }
    guard isSafePopupScheme else { return nil }

    // Open Muse cloud browser / OAuth / cloud-drive connector / sub-window in a real isolated popup window
    // sharing this account's WKWebsiteDataStore, proxy, and window.opener / postMessage channel.
    configuration.mediaTypesRequiringUserActionForPlayback = []
    configuration.preferences.isElementFullscreenEnabled = true
    configuration.preferences.javaScriptCanOpenWindowsAutomatically = true
    let w = max(520, CGFloat(windowFeatures.width?.doubleValue ?? 960))
    let h = max(480, CGFloat(windowFeatures.height?.doubleValue ?? 720))
    let popWin = NSWindow(
      contentRect: NSRect(x: 0, y: 0, width: w, height: h),
      styleMask: [.titled, .closable, .miniaturizable, .resizable],
      backing: .buffered,
      defer: false
    )
    popWin.title = "Muse · 授权 / 独立窗口"
    popWin.center()
    popWin.isReleasedWhenClosed = false
    let popWv = WKWebView(frame: popWin.contentView?.bounds ?? NSRect(x: 0, y: 0, width: w, height: h), configuration: configuration)
    popWv.autoresizingMask = [.width, .height]
    popWv.customUserAgent = webView.customUserAgent
    popWv.navigationDelegate = self
    popWv.uiDelegate = self
    popWin.contentView = popWv
    popupWindows.removeAll { !$0.isVisible && !pendingPopupWindows.contains(ObjectIdentifier($0)) }
    popupWindows.append(popWin)

    // Explicit JS popups (e.g. Google Drive / OneDrive / Dropbox OAuth window.open with width/height or OAuth URL)
    // reveal immediately so connectors never think popups are blocked or stall on about:blank redirect chains.
    // Plain target="_blank" links stay hidden until didCommit so file downloads never flash a blank white window.
    if hasExplicitPopupFeatures || isOAuthFlowUrl {
      popWin.makeKeyAndOrderFront(nil)
      NSApp.activate(ignoringOtherApps: true)
    } else {
      pendingPopupWindows.insert(ObjectIdentifier(popWin))
      if url == nil || urlStr == "about:blank" {
        Task { @MainActor [weak self, weak popWin, weak popWv] in
          try? await Task.sleep(nanoseconds: 450_000_000)
          guard let self, let popWin, let popWv else { return }
          if self.pendingPopupWindows.contains(ObjectIdentifier(popWin)) {
            let cur = popWv.url?.absoluteString ?? ""
            if !cur.isEmpty && cur != "about:blank" {
              self.pendingPopupWindows.remove(ObjectIdentifier(popWin))
              popWin.makeKeyAndOrderFront(nil)
            }
          }
        }
      }
    }
    return popWv
  }

  private func closeDownloadOnlyPopupIfNeeded(_ webView: WKWebView) {
    guard webView !== self.webView,
          let win = popupWindows.first(where: { $0.contentView === webView }) else { return }
    let key = ObjectIdentifier(win)
    if pendingPopupWindows.remove(key) != nil || (webView.url?.absoluteString ?? "").isEmpty || webView.url?.absoluteString == "about:blank" {
      win.orderOut(nil)
      win.close()
      popupWindows.removeAll { $0 === win }
    }
  }

  func webViewDidClose(_ webView: WKWebView) {
    if let win = popupWindows.first(where: { $0.contentView === webView }) {
      pendingPopupWindows.remove(ObjectIdentifier(win))
      win.close()
      popupWindows.removeAll { $0 === win }
    }
  }

  // MARK: - Native File Upload Picker (<input type="file">)

  func webView(
    _ webView: WKWebView,
    runOpenPanelWith parameters: WKOpenPanelParameters,
    initiatedByFrame frame: WKFrameInfo,
    completionHandler: @escaping @MainActor ([URL]?) -> Void
  ) {
    let panel = NSOpenPanel()
    panel.canChooseFiles = true
    panel.canChooseDirectories = parameters.allowsDirectories
    panel.allowsMultipleSelection = parameters.allowsMultipleSelection
    panel.resolvesAliases = true

    let finish: @MainActor (NSApplication.ModalResponse) -> Void = { [weak webView] resp in
      let urls = resp == .OK ? panel.urls : nil
      completionHandler(urls)
      guard let webView else { return }
      if let win = webView.window {
        win.makeKeyAndOrderFront(nil)
        win.makeFirstResponder(webView)
      }
      if urls != nil {
        Task { @MainActor [weak webView] in
          try? await Task.sleep(nanoseconds: 120_000_000)
          guard let webView else { return }
          webView.needsLayout = true
          webView.needsDisplay = true
          _ = try? await webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs)
        }
      }
    }

    if let win = webView.window ?? controller?.mainWindow {
      panel.beginSheetModal(for: win) { resp in
        Task { @MainActor in finish(resp) }
      }
    } else {
      panel.begin { resp in
        Task { @MainActor in finish(resp) }
      }
    }
  }

  // MARK: - Native File / Media / Image Downloads (Saves to ~/Downloads)

  func webView(
    _ webView: WKWebView,
    decidePolicyFor navigationAction: WKNavigationAction,
    decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void
  ) {
    if navigationAction.shouldPerformDownload {
      decisionHandler(.download)
      return
    }
    decisionHandler(.allow)
  }

  func webView(
    _ webView: WKWebView,
    decidePolicyFor navigationResponse: WKNavigationResponse,
    decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void
  ) {
    if let http = navigationResponse.response as? HTTPURLResponse,
       let cd = http.value(forHTTPHeaderField: "Content-Disposition")?.lowercased(),
       cd.contains("attachment") {
      decisionHandler(.download)
      return
    }
    if !navigationResponse.canShowMIMEType {
      decisionHandler(.download)
      return
    }
    decisionHandler(.allow)
  }

  func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) {
    download.delegate = self
    closeDownloadOnlyPopupIfNeeded(webView)
  }

  func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) {
    download.delegate = self
    closeDownloadOnlyPopupIfNeeded(webView)
  }

  private func uniqueDownloadsDestination(suggestedFilename: String) -> URL {
    let downloadsDir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
      ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Downloads", isDirectory: true)
    try? FileManager.default.createDirectory(at: downloadsDir, withIntermediateDirectories: true)

    let raw = URL(fileURLWithPath: suggestedFilename.trimmingCharacters(in: .whitespacesAndNewlines)).lastPathComponent
    var cleaned = raw
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "\\", with: "_")
      .replacingOccurrences(of: ":", with: "_")
      .replacingOccurrences(of: "\0", with: "")
    while cleaned.hasPrefix(".") { cleaned.removeFirst() }
    cleaned = cleaned.trimmingCharacters(in: .whitespacesAndNewlines)
    let safeName = (cleaned.isEmpty || cleaned == "." || cleaned == "..") ? "muse-file-\(nowMs())" : cleaned

    var candidate = downloadsDir.appendingPathComponent(safeName)
    if !FileManager.default.fileExists(atPath: candidate.path) {
      return candidate
    }
    let ext = candidate.pathExtension
    let base = ext.isEmpty ? safeName : String(safeName.dropLast(ext.count + 1))
    var n = 1
    while FileManager.default.fileExists(atPath: candidate.path) && n < 999 {
      let nextName = ext.isEmpty ? "\(base) (\(n))" : "\(base) (\(n)).\(ext)"
      candidate = downloadsDir.appendingPathComponent(nextName)
      n += 1
    }
    if FileManager.default.fileExists(atPath: candidate.path) {
      let tsName = ext.isEmpty ? "\(base)-\(nowMs())" : "\(base)-\(nowMs()).\(ext)"
      candidate = downloadsDir.appendingPathComponent(tsName)
    }
    return candidate
  }

  func download(
    _ download: WKDownload,
    decideDestinationUsing response: URLResponse,
    suggestedFilename: String,
    completionHandler: @escaping @MainActor (URL?) -> Void
  ) {
    let dest = uniqueDownloadsDestination(suggestedFilename: suggestedFilename)
    let dlId = UUID().uuidString.lowercased()
    activeDownloads[ObjectIdentifier(download)] = (id: dlId, url: dest)
    let expected = max(response.expectedContentLength, download.progress.totalUnitCount)
    controller?.registerDownload(
      id: dlId,
      download: download,
      filename: dest.lastPathComponent,
      path: dest.path,
      totalBytes: expected > 0 ? expected : 0
    )
    completionHandler(dest)
  }

  func downloadDidFinish(_ download: WKDownload) {
    let key = ObjectIdentifier(download)
    guard let info = activeDownloads.removeValue(forKey: key) else { return }
    controller?.completeDownload(id: info.id, url: info.url)
  }

  func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
    let key = ObjectIdentifier(download)
    guard let info = activeDownloads.removeValue(forKey: key) else {
      controller?.handleDownloadFailed(message: error.localizedDescription)
      return
    }
    controller?.failDownload(id: info.id, message: error.localizedDescription)
  }
}

@MainActor
private final class MobileMirrorView: NSObject, WKNavigationDelegate {
  let accountId: String
  let webView: WKWebView
  var ready: Bool = false
  var lastUsedMs: Int64 = nowMs()
  var openedSpacesOnce: Bool = false

  init(accountId: String, account: MuseAccountRecord, frame: NSRect) {
    self.accountId = accountId
    let uuid = deterministicDataStoreUUID(for: accountId)
    let store = WKWebsiteDataStore(forIdentifier: uuid)
    if let proxyUrl = account.proxyUrl, let proxyCfg = makeProxyConfiguration(from: proxyUrl) {
      store.proxyConfigurations = [proxyCfg]
    } else {
      store.proxyConfigurations = []
    }
    let cfg = WKWebViewConfiguration()
    cfg.websiteDataStore = store
    cfg.preferences.javaScriptCanOpenWindowsAutomatically = true
    cfg.mediaTypesRequiringUserActionForPlayback = []
    let ucc = WKUserContentController()
    if let tz = account.timezone, !tz.isEmpty {
      ucc.addUserScript(WKUserScript(source: MuseScripts.timezoneOverrideJs(tz), injectionTime: .atDocumentStart, forMainFrameOnly: false))
    }
    ucc.addUserScript(WKUserScript(source: MuseScripts.backgroundRafInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: false))
    // Inject into isolated .defaultClient world so CSP/sandbox on Muse Space iframes NEVER blocks tap/scroll handlers!
    ucc.addUserScript(WKUserScript(source: MuseScripts.mobileMirrorChildFrameJs, injectionTime: .atDocumentStart, forMainFrameOnly: false, in: .defaultClient))
    cfg.userContentController = ucc

    self.webView = WKWebView(frame: frame, configuration: cfg)
    super.init()
    self.webView.navigationDelegate = self
    self.webView.customUserAgent = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.15.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1"
    self.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
  }

  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
    ready = true
  }
}

@MainActor
final class AppController: NSObject, NSApplicationDelegate, NSWindowDelegate, WKScriptMessageHandlerWithReply, WKNavigationDelegate, WKUIDelegate, UNUserNotificationCenterDelegate {
  private var window: NSWindow!
  var mainWindow: NSWindow? { window }
  private var containerView: NSView!
  private var uiWebView: ShellWebView!
  private var hudToast = NativeHudToastView(frame: .zero)
  private var statusItem: NSStatusItem?

  let userDataDir: URL
  private let storeUrl: URL
  private let skillsDir: URL
  var store: MuseStoreFile
  let usageTracker: UsageTracker
  private let museCodeProxy = MuseCodeProxyServer()
  var dispatchApi: DispatchApiServer?
  var dispatchRecords: [String: DispatchRecord] = [:]
  // 1.13.0 approval webhook notifications (config in 0600 local file;
  // see ApprovalNotify.swift / ApprovalNotifyController.swift).
  var approvalNotifyConfig = ApprovalNotifyConfig()
  var approvalNotifySent: [String: ApprovalNotifySentRecord] = [:]
  var approvalNotifyLastResult: String?
  var approvalNotifyLastResultAtMs: Int64?
  var approvalNotifyTimer: Timer?
  var approvalNotifyInFlight: Set<String> = []
  var approvalNotifyRetryAfterMs: [String: Int64] = [:]
  // 1.13.9 account-page approval monitor state (memory only; see
  // ApprovalNotifyController.swift). Observations keyed by accountId
  // (the DOM detector surfaces at most one pending card per page).
  var accountApprovalObservations: [String: AccountApprovalObservation] = [:]
  var accountApprovalScanInFlight = false
  var accountApprovalLastProbeMs: [String: Int64] = [:]
  var accountApprovalLastWakeMs: [String: Int64] = [:]
  var accountApprovalUnavailableSinceMs: [String: Int64] = [:]
  var accountApprovalUnavailableLoggedMs: [String: Int64] = [:]
  var accountApprovalSuppressedLogged: Set<String> = []
  var accountApprovalLastColdWakeMs: Int64 = 0
  var accountApprovalColdCursor = 0
  // 1.13.2 QQ official-bot openid capture session (one-shot gateway).
  var qqBotCaptureState: String = "idle"
  var qqBotCaptureMessage: String?
  var qqBotCaptureTask: Task<Void, Never>?

  var activeSection: String = "accounts"
  private var activeAccountId: String?
  var activeGroupId: String?
  private var modalOpen: Bool = false
  private var sidebarCollapsed: Bool = false
  private var miniMode: Bool = false
  private var preMiniFrame: NSRect?
  private var splitSecondaryAccountId: String? = nil
  private var splitRatio: CGFloat = 0.5
  var notice: String?
  private var updateState: UpdateState = UpdateState.initial(
    currentVersion: (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "1.1.0"
  )

  private var warmPool: [String: WarmMuseView] = [:]
  private var accountErrors: [String: String] = [:]
  private var accountBotStates: [String: String] = [:]
  private var syncingAccountIds: Set<String> = []
  private var typedEmailHints: [String: String] = [:]
  private var busyMembers: Set<String> = []
  private var inFlightGroupCounts: [String: Int] = [:]
  private var activeMemberTurns: Set<String> = []
  private var groupRunGen: [String: Int] = [:]
  private var activeGroupTasks: [String: [UUID: Task<Void, Never>]] = [:]
  private var cooldownUntilMs: [String: Int64] = [:]
  private var lastAssignedMs: [String: Int64] = [:]
  private var stickyChannelAccount: [String: MemberKey] = [:]
  var groupContextSynced: [String: String] = [:]
  var protocolCircuits: [String: (failures: Int, openUntilMs: Int64)] = [:]

  private var probeTimer: Timer?
  private var silentSyncTimer: Timer?
  private var updateCheckTimer: Timer?
  private var relayVaultTimer: Timer?
  // Milestone D auto-sync: passphrase lives in memory only, never on
  // disk or in logs; cleared when auto-sync is turned off or on quit.
  private var autoSyncTimer: Timer?
  private var autoSyncPassphraseInMemory: String?
  // Memory backup: passphrase in memory only (same sync/backup
  // passphrase), jobs keyed by job id; see MemoryBackupService.swift.
  var memoryBackupTimer: Timer?
  var memoryBackupPassphraseInMemory: String?
  var memoryJobs: [String: MemoryJob] = [:]
  var memoryRestoreLastResult: MemoryRestoreResultInfo?
  var memoryBackupLastAttemptMs: [String: Int64] = [:]
  private var incrementalSyncInFlight = false
  private var downloadProgressTimer: Timer?
  private var relayVaultStatus: RelayVaultStatus = RelayVaultStatus.empty()
  private var relayVaultCooldowns: [String: Int64] = [:]
  private var relayVaultLatchedAccounts: Set<String> = []
  private var dispatchedEmergencyFiles: [String] = []
  private var relayVaultInFlight: Bool = false
  private var relayVaultLastScanMs: Int64 = 0
  private var downloadItems: [DownloadItemRecord] = []
  private var liveDownloads: [String: WKDownload] = [:]
  private var relayService: RelayService?
  private var relayState: RelayState = RelayState.idle()
  private var boundRpcTimestamps: [String: [Int64]] = [:]
  private var boundDispatchTimestamps: [String: [Int64]] = [:]
  private var boundDispatchInFlight: [String: Task<(ok: Bool, data: Any?, error: String?), Never>] = [:]
  // 1.13.9 remote attachment upload sessions (memory only, 30-min
  // TTL; see P1Media.swift remote-attachment section).
  var remoteUploadSessions: [String: RemoteUploadSession] = [:]
  private var relayEventTimer: Timer?
  private var lastBoundEventSignature: String = ""
  private var lastConfirmationKeys: Set<String> = []
  private var decidingConfirmationIds: Set<String> = []
  // 1.13.5 LAN decide nonces already seen (deviceId+nonce -> atMs),
  // pruned after 10 minutes; a replayed LAN decision is rejected
  // even inside the 90s timestamp window.
  private var seenLanDecideNonces: [String: Int64] = [:]
  // 1.13.7 login-sync: one-time offer created only after the user
  // ticks accounts + confirms the risk dialog on this Mac. Memory
  // only (never persisted, no cookie data), 5-minute expiry, bound
  // to one registered device, consumed by the first valid pull.
  private struct PendingLoginSyncOffer {
    var id: String
    var deviceId: String
    var accountIds: [String]
    var createdAtMs: Int64
    var expiresAtMs: Int64
  }
  private var pendingLoginSyncOffer: PendingLoginSyncOffer?
  private var seenLoginSyncNonces: [String: Int64] = [:]
  var remoteSelfTestAutoConfirm: Bool = false
  private var remoteSelfTestBoundRpcCount: Int = 0
  // --remote-selftest seedUiDemo only: canned chat for fake accounts so
  // the phone remote-host UI can be exercised end-to-end over the real
  // relay without touching real accounts. Never populated in normal use.
  private var remoteSelfTestDemoChats: [String: [[String: Any]]] = [:]
  private var remoteSelfTestDemoGenerating: Set<String> = []
  private var remoteSelfTestDemoTitles: [String: String] = [:]
  private var relayActiveUntilMs: [String: Int64] = [:]
  private var relayCleanupTask: Task<Void, Never>?
  private var childSpaceFrames: [String: [String: [String: Any]]] = [:]
  private var lastOpenedSpaceKey: [String: String] = [:]
  private var mobileMirrorWindow: NSWindow?
  private var mobileMirrorContainer: NSView?
  private var mobileMirrorPool: [String: MobileMirrorView] = [:]
  private var activeMobileMirrorAccountId: String?
  private var metaEmailProbedAtMs: [String: Int64] = [:]
  private var metaEmailProbeInflight: Set<String> = []
  private var coldSyncInflight: Bool = false
  private var prewarmInflight: Bool = false
  private var mouseDownMonitor: Any?
  private var lastWindowMouseDown: NSEvent?
  var isQuitting = false

  override init() {
    let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
    if let override = ProcessInfo.processInfo.environment["MUSE_SWITCHER_DATA_DIR"], !override.isEmpty {
      self.userDataDir = URL(fileURLWithPath: override, isDirectory: true)
    } else {
      self.userDataDir = appSupport.appendingPathComponent("MuseSwitcher", isDirectory: true)
    }
    self.storeUrl = userDataDir.appendingPathComponent("muse-switcher-store.json")
    self.skillsDir = userDataDir.appendingPathComponent("skills", isDirectory: true)
    try? FileManager.default.createDirectory(at: skillsDir, withIntermediateDirectories: true)
    self.store = StorePersistence.load(from: storeUrl)
    self.usageTracker = UsageTracker(userDataDir: userDataDir)
    super.init()

    if let last = store.lastActiveAccountId, store.accounts.contains(where: { $0.id == last }) {
      self.activeAccountId = last
    } else {
      self.activeAccountId = store.accounts.first?.id
    }
    self.activeGroupId = store.groupChats.first?.id
    // 1.13.12: restore the last update-check result/failure so the
    // settings card is accurate before any new check runs. A newer
    // failure wins over the older successful result.
    if let cache = UpdateCheckCacheStore.load(userDataDir: userDataDir) {
      let ver = currentAppVersion()
      if let err = cache.lastError,
         (err.checkedAtMs ?? 0) >= (cache.state.checkedAtMs ?? 0) {
        self.updateState = err
        self.updateState.currentVersion = ver
      } else if cache.state.status != "error" {
        self.updateState = refreshedUpdateState(cache.state, currentVersion: ver)
      } else {
        self.updateState = cache.state
        self.updateState.currentVersion = ver
      }
    }
  }

  func applicationDidFinishLaunching(_ notification: Notification) {
    setupMainMenu()
    setupTray()
    setupNotifications()
    setupMainWindow()
    startTimers()
    setupRelayService()
    setupMuseCodeProxy()
    setupDispatchApi()
    setupApprovalNotify()
    reconcileProtocolCheckpointsOnLaunch()

    if let accId = activeAccountId {
      Task { @MainActor in
        _ = try? await ensureAccountView(accId, foreground: true)
        layoutWebViews()
      }
    }

    // Startup: refresh cookie expiry immediately; give the foreground account 4s of full network/CPU priority
    // before gently prewarming eligible peers and syncing any remaining missing cold metadata.
    Task { @MainActor [weak self] in
      guard let self else { return }
      await self.refreshAllCookieExpiries()
      try? await Task.sleep(nanoseconds: 4_000_000_000)
      guard !self.isQuitting else { return }
      await self.prewarmEligibleColdAccounts()
      try? await Task.sleep(nanoseconds: 5_000_000_000)
      guard !self.isQuitting else { return }
      await self.syncMissingColdAccounts()
    }

    // Headless protocol self-test (acceptance / user re-test):
    //   MuseMux --protocol-selftest <config.json>
    // Config: {groupName, memberAliases, echoContent, approvalDecision,
    //          rounds:[{content, targetAliases, attachmentPath, waitSeconds}]}
    // Prints one JSON line per round (structural fields; content only
    // when echoContent is set, for synthetic test prompts).
    if let idx = CommandLine.arguments.firstIndex(of: "--protocol-selftest"),
       idx + 1 < CommandLine.arguments.count {
      let configPath = CommandLine.arguments[idx + 1]
      Task { @MainActor [weak self] in
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        guard let self else { exit(3) }
        let code = await self.runProtocolSelfTest(configPath: configPath)
        exit(code)
      }
    }

    // Headless bound-device self-test (see runRemoteSelfTest):
    //   MuseMux --remote-selftest <config.json>
    if let idx = CommandLine.arguments.firstIndex(of: "--remote-selftest"),
       idx + 1 < CommandLine.arguments.count {
      let configPath = CommandLine.arguments[idx + 1]
      Task { @MainActor [weak self] in
        try? await Task.sleep(nanoseconds: 1_500_000_000)
        guard let self else { exit(3) }
        let code = await self.runRemoteSelfTest(configPath: configPath)
        exit(code)
      }
    }

    if store.settings.autoCheckUpdates {
      Task { @MainActor [weak self] in
        try? await Task.sleep(nanoseconds: 3_500_000_000)
        guard let self, !self.isQuitting else { return }
        await self.performUpdateCheck(silent: true)
      }
    }
  }

  func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
    !store.settings.minimizeToTray
  }

  func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
    if !flag { window.makeKeyAndOrderFront(nil) }
    return true
  }

  func applicationWillTerminate(_ notification: Notification) {
    isQuitting = true
    probeTimer?.invalidate()
    silentSyncTimer?.invalidate()
    updateCheckTimer?.invalidate()
    relayVaultTimer?.invalidate()
    autoSyncTimer?.invalidate()
    autoSyncPassphraseInMemory = nil
    memoryBackupTimer?.invalidate()
    memoryBackupPassphraseInMemory = nil
    downloadProgressTimer?.invalidate()
    relayEventTimer?.invalidate()
    relayService?.stop()
    museCodeProxy.stop()
    dispatchApi?.stop()
    if let mon = mouseDownMonitor {
      NSEvent.removeMonitor(mon)
      mouseDownMonitor = nil
    }
  }

  func windowShouldClose(_ sender: NSWindow) -> Bool {
    if !isQuitting && store.settings.minimizeToTray {
      window.orderOut(nil)
      return false
    }
    return true
  }

  func windowDidResize(_ notification: Notification) {
    positionTrafficLights()
    layoutWebViews()
  }

  func windowDidEndLiveResize(_ notification: Notification) {
    positionTrafficLights()
  }

  // MARK: - WKUIDelegate (Native macOS confirm / alert dialogs for UI WebView)

  func webView(
    _ webView: WKWebView,
    runJavaScriptAlertPanelWithMessage message: String,
    initiatedByFrame frame: WKFrameInfo,
    completionHandler: @escaping @MainActor () -> Void
  ) {
    let alert = NSAlert()
    alert.messageText = "MuseMux"
    alert.informativeText = message
    alert.alertStyle = .informational
    alert.addButton(withTitle: "确定")
    if let win = window {
      alert.beginSheetModal(for: win) { _ in completionHandler() }
    } else {
      alert.runModal()
      completionHandler()
    }
  }

  func webView(
    _ webView: WKWebView,
    runJavaScriptConfirmPanelWithMessage message: String,
    initiatedByFrame frame: WKFrameInfo,
    completionHandler: @escaping @MainActor (Bool) -> Void
  ) {
    let alert = NSAlert()
    alert.messageText = "请确认"
    alert.informativeText = message
    alert.alertStyle = .warning
    alert.addButton(withTitle: "确定")
    alert.addButton(withTitle: "取消")
    if let win = window {
      alert.beginSheetModal(for: win) { resp in
        completionHandler(resp == .alertFirstButtonReturn)
      }
    } else {
      let resp = alert.runModal()
      completionHandler(resp == .alertFirstButtonReturn)
    }
  }

  // MARK: - Native File Upload Picker for UI WebView (group composer image button)
  // Without this, <input type="file"> clicks in the renderer UI do nothing.
  func webView(
    _ webView: WKWebView,
    runOpenPanelWith parameters: WKOpenPanelParameters,
    initiatedByFrame frame: WKFrameInfo,
    completionHandler: @escaping @MainActor ([URL]?) -> Void
  ) {
    let panel = NSOpenPanel()
    panel.canChooseFiles = true
    panel.canChooseDirectories = parameters.allowsDirectories
    panel.allowsMultipleSelection = parameters.allowsMultipleSelection
    panel.resolvesAliases = true
    if let win = webView.window ?? window {
      panel.beginSheetModal(for: win) { resp in
        completionHandler(resp == .OK ? panel.urls : nil)
      }
    } else {
      panel.begin { resp in
        completionHandler(resp == .OK ? panel.urls : nil)
      }
    }
  }

  private func positionTrafficLights() {
    let buttons: [NSWindow.ButtonType] = [.closeButton, .miniaturizeButton, .zoomButton]
    let xs: [CGFloat] = [16, 36, 56]
    for (idx, kind) in buttons.enumerated() {
      guard let btn = window?.standardWindowButton(kind) else { continue }
      var f = btn.frame
      f.origin.x = xs[idx]
      f.origin.y = 1
      btn.setFrameOrigin(f.origin)
    }
  }

  // MARK: - Window, Menu & Tray

  private func setupMainMenu() {
    let mainMenu = NSMenu()

    let appMenuItem = NSMenuItem()
    let appMenu = NSMenu(title: "MuseMux")
    appMenu.addItem(withTitle: "关于 MuseMux", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
    let checkUpdItem = NSMenuItem(title: "检查更新…", action: #selector(handleMenuCheckUpdates), keyEquivalent: "")
    checkUpdItem.target = self
    appMenu.addItem(checkUpdItem)
    appMenu.addItem(.separator())
    appMenu.addItem(withTitle: "隐藏 MuseMux", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
    appMenu.addItem(.separator())
    let quitItem = NSMenuItem(title: "退出 MuseMux", action: #selector(quitApp), keyEquivalent: "q")
    quitItem.target = self
    appMenu.addItem(quitItem)
    appMenuItem.submenu = appMenu
    mainMenu.addItem(appMenuItem)

    let editMenuItem = NSMenuItem()
    let editMenu = NSMenu(title: "编辑")
    editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
    editMenu.addItem(withTitle: "重做", action: Selector(("redo:")), keyEquivalent: "Z")
    editMenu.addItem(.separator())
    editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
    editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
    editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
    editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
    editMenuItem.submenu = editMenu
    mainMenu.addItem(editMenuItem)

    let switchMenuItem = NSMenuItem()
    let switchMenu = NSMenu(title: "账号")
    for idx in 1...9 {
      let item = NSMenuItem(title: "切换到账号 \(idx)", action: #selector(handleShortcutSwitch(_:)), keyEquivalent: "\(idx)")
      item.tag = idx
      item.target = self
      switchMenu.addItem(item)
    }
    switchMenu.addItem(.separator())
    let prevItem = NSMenuItem(title: "上一个账号", action: #selector(handleShortcutPrev), keyEquivalent: "[")
    prevItem.target = self
    switchMenu.addItem(prevItem)
    let nextItem = NSMenuItem(title: "下一个账号", action: #selector(handleShortcutNext), keyEquivalent: "]")
    nextItem.target = self
    switchMenu.addItem(nextItem)
    switchMenuItem.submenu = switchMenu
    mainMenu.addItem(switchMenuItem)

    NSApp.mainMenu = mainMenu
  }

  @objc private func quitApp() {
    isQuitting = true
    NSApp.terminate(nil)
  }

  @objc private func handleMenuCheckUpdates() {
    Task { @MainActor in
      await performUpdateCheck(silent: false)
    }
  }

  private func currentAppVersion() -> String {
    (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "1.1.0"
  }

  /// Update check against GitHub Releases (zgyi9023/musemux).
  /// Silent (auto) checks hit the network at most once per 6h and
  /// reuse the cached result; manual checks always fetch. API
  /// failure (403 rate limit etc.) degrades to the releases/latest
  /// redirect inside the updater. A newly discovered version posts
  /// one system notification (once per version, respecting the
  /// desktop-notification setting) plus the in-app prompt. Failures
  /// persist on the settings card (never toast-only), stay silent
  /// on automatic checks, never mark the app up to date, and retry
  /// on the next launch / hourly tick.
  @discardableResult
  func performUpdateCheck(silent: Bool) async -> ManagerSnapshot {
    if updateState.status == "downloading" {
      return makeSnapshot()
    }
    let ver = currentAppVersion()
    var cache = UpdateCheckCacheStore.load(userDataDir: userDataDir)
    if silent, UpdateCheckCacheStore.isFresh(cache, nowMs: nowMs()),
       let cached = cache?.state {
      // A failure newer than the fresh success stays visible.
      if let err = cache?.lastError,
         (err.checkedAtMs ?? 0) > (cached.checkedAtMs ?? 0) {
        updateState = err
        updateState.currentVersion = ver
      } else {
        updateState = refreshedUpdateState(cached, currentVersion: ver)
      }
      let snap = makeSnapshot()
      emitSnapshot(snap)
      return snap
    }
    updateState.status = "checking"
    updateState.currentVersion = ver
    updateState.message = "正在检查 GitHub 最新版本…"
    emitSnapshot()

    let res = await fetchLatestGithubRelease(currentVersion: ver)
    updateState = res
    if res.status != "error" {
      // Only successful checks refresh the 6h cache timestamp, so
      // a failure retries on the next launch/tick instead of
      // suppressing checks. Success clears any persisted failure.
      var next = UpdateCheckCache(
        state: res, notifiedVersion: cache?.notifiedVersion, lastError: nil)
      if res.hasUpdate, let latest = res.latestVersion,
         next.notifiedVersion != latest {
        postUpdateNotification(res)
        next.notifiedVersion = latest
      }
      cache = next
      UpdateCheckCacheStore.save(next, userDataDir: userDataDir)
    } else {
      // Persist the failure reason for the settings card without
      // touching the last successful result/timestamp.
      let next = UpdateCheckCache(
        state: cache?.state ?? res,
        notifiedVersion: cache?.notifiedVersion,
        lastError: res)
      cache = next
      UpdateCheckCacheStore.save(next, userDataDir: userDataDir)
    }
    if !silent {
      if res.hasUpdate {
        notice = "发现新版本 v\(res.latestVersion ?? "")，可在设置「软件更新」下载更新包（下载后手动替换，不会自动安装）"
      } else if let msg = res.message {
        notice = msg
      }
    }
    let snap = makeSnapshot()
    emitSnapshot(snap)
    return snap
  }

  private func postUpdateNotification(_ res: UpdateState) {
    guard store.settings.desktopNotifications,
          Bundle.main.bundleURL.pathExtension == "app",
          Bundle.main.bundleIdentifier != nil,
          let latest = res.latestVersion else { return }
    let summary = (res.releaseNotes ?? "")
      .split(whereSeparator: { $0.isNewline })
      .map { $0.trimmingCharacters(in: .whitespaces) }
      .first(where: { !$0.isEmpty && !$0.hasPrefix("#") }) ?? ""
    let content = UNMutableNotificationContent()
    content.title = "MuseMux 有新版本 v\(latest)"
    content.body = summary.isEmpty
      ? "点击查看更新说明并下载（不会自动安装）"
      : "\(String(summary.prefix(120)))（点击查看，不会自动安装）"
    content.sound = .default
    content.userInfo = ["openUpdate": true]
    let req = UNNotificationRequest(
      identifier: "musemux-update-\(latest)", content: content, trigger: nil)
    UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
  }

  /// Download + verify the update asset into ~/Downloads. Never
  /// self-replaces or restarts: the user unzips and replaces the
  /// app manually after confirming (guidance in the message).
  func performAutoInstallUpdate() async throws -> ManagerSnapshot {
    guard updateState.hasUpdate, let dlUrl = updateState.downloadUrl, !dlUrl.isEmpty else {
      throw AppError("当前没有可下载的新版本，请先检查更新")
    }
    guard updateState.status != "downloading" else {
      return makeSnapshot()
    }

    let ver = currentAppVersion()
    let expectedSize = updateState.assetSize
    let expectedSha = updateState.assetSha256
    let assetName = updateState.assetName
    let latest = updateState.latestVersion ?? ""
    updateState.status = "downloading"
    updateState.progress = 0.02
    updateState.message = "准备下载更新包…"
    emitSnapshot()

    do {
      let downloadsDir = FileManager.default.homeDirectoryForCurrentUser
        .appendingPathComponent("Downloads", isDirectory: true)
      let result = try await downloadUpdateAsset(
        downloadUrl: dlUrl,
        assetName: assetName,
        expectedSize: expectedSize,
        expectedSha256: expectedSha,
        currentVersion: ver,
        destinationDir: downloadsDir
      ) { [weak self] status, progress, msg in
        Task { @MainActor [weak self] in
          guard let self else { return }
          self.updateState.status = status
          self.updateState.progress = progress
          self.updateState.message = msg
          self.emitSnapshot()
        }
      }

      let shaText = result.shaVerified
        ? "SHA-256 校验通过（\(result.sha256Hex.prefix(12))…）"
        : "该版本未提供 SHA-256 校验文件，未能校验（\(result.sha256Hex.prefix(12))…）"
      updateState.status = "downloaded"
      updateState.progress = 1.0
      updateState.message =
        "更新包已下载到「下载」文件夹：\(result.fileUrl.lastPathComponent)，\(shaText)。手动替换：解压后退出 MuseMux，把 MuseMux.app 拖到「应用程序」覆盖旧版，再重新打开。不会自动安装。"
      notice = "v\(latest) 更新包已下载，\(shaText)，请按设置页说明手动替换"
      NSWorkspace.shared.activateFileViewerSelecting([result.fileUrl])
      let snap = makeSnapshot()
      emitSnapshot(snap)
      return snap
    } catch {
      updateState.status = "error"
      updateState.progress = 0
      updateState.message = error.localizedDescription
      emitSnapshot()
      throw error
    }
  }

  @objc private func handleShortcutSwitch(_ sender: NSMenuItem) {
    let idx = sender.tag - 1
    guard idx >= 0 && idx < store.accounts.count else { return }
    let accId = store.accounts[idx].id
    Task { @MainActor in _ = try? await selectAccount(accId) }
  }

  @objc private func handleShortcutPrev() { switchByOffset(-1) }
  @objc private func handleShortcutNext() { switchByOffset(1) }

  private func switchByOffset(_ delta: Int) {
    guard !store.accounts.isEmpty else { return }
    let cur = store.accounts.firstIndex(where: { $0.id == activeAccountId }) ?? 0
    let next = (cur + delta + store.accounts.count) % store.accounts.count
    let accId = store.accounts[next].id
    Task { @MainActor in _ = try? await selectAccount(accId) }
  }

  private func makeVectorTrayIcon() -> NSImage {
    // MuseMux glyph as a monochrome template: six rounded squares around the
    // toggle hub, with the toggle dot knocked out. Template tinting follows
    // the menu-bar appearance (light/dark) automatically.
    let size = NSSize(width: 18, height: 18)
    let img = NSImage(size: size, flipped: false) { _ in
      guard let ctx = NSGraphicsContext.current?.cgContext else { return false }
      ctx.setAllowsAntialiasing(true)
      ctx.setShouldAntialias(true)
      ctx.setFillColor(NSColor.black.cgColor)
      // (cx, cy) in top-left-origin fractions of the 18pt canvas; AppKit
      // drawing here is bottom-left origin, so y is flipped.
      let centers: [(CGFloat, CGFloat)] = [
        (0.50, 0.18), (0.22, 0.345), (0.78, 0.345),
        (0.22, 0.655), (0.78, 0.655), (0.50, 0.82),
      ]
      let sq: CGFloat = 18 * 0.205
      for (fx, fy) in centers {
        let rect = CGRect(x: fx * 18 - sq / 2, y: (1 - fy) * 18 - sq / 2, width: sq, height: sq)
        ctx.addPath(CGPath(roundedRect: rect, cornerWidth: sq * 0.28, cornerHeight: sq * 0.28, transform: nil))
        ctx.fillPath()
      }
      let cr: CGFloat = 18 * 0.132
      ctx.fillEllipse(in: CGRect(x: 9 - cr, y: 9 - cr, width: cr * 2, height: cr * 2))
      // Knock out the toggle dot
      ctx.saveGState()
      ctx.setBlendMode(.clear)
      let dr: CGFloat = 18 * 0.045
      ctx.fillEllipse(in: CGRect(x: 0.548 * 18 - dr, y: 9 - dr, width: dr * 2, height: dr * 2))
      ctx.restoreGState()
      return true
    }
    img.isTemplate = true
    return img
  }

  private func setupTray() {
    let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
    item.button?.image = makeVectorTrayIcon()
    item.button?.imageScaling = .scaleProportionallyDown
    item.button?.toolTip = "MuseMux"
    let menu = NSMenu()
    let toggleItem = NSMenuItem(title: "显示 / 隐藏 MuseMux", action: #selector(toggleWindow), keyEquivalent: "")
    toggleItem.target = self
    menu.addItem(toggleItem)
    let updateItem = NSMenuItem(title: "检查更新…", action: #selector(handleMenuCheckUpdates), keyEquivalent: "")
    updateItem.target = self
    menu.addItem(updateItem)
    menu.addItem(.separator())
    let quitItem = NSMenuItem(title: "退出 MuseMux", action: #selector(quitApp), keyEquivalent: "q")
    quitItem.target = self
    menu.addItem(quitItem)
    item.menu = menu
    self.statusItem = item
  }

  private func setupNotifications() {
    guard Bundle.main.bundleURL.pathExtension == "app", Bundle.main.bundleIdentifier != nil else { return }
    let center = UNUserNotificationCenter.current()
    center.delegate = self
    center.requestAuthorization(options: [.alert, .sound]) { _, _ in }
  }

  private func postDesktopNotification(title: String, body: String, accountId: String) {
    guard store.settings.desktopNotifications,
          Bundle.main.bundleURL.pathExtension == "app",
          Bundle.main.bundleIdentifier != nil else { return }
    let content = UNMutableNotificationContent()
    content.title = title
    content.body = body
    content.sound = .default
    content.userInfo = ["accountId": accountId]
    let req = UNNotificationRequest(identifier: "muse-\(accountId)-\(nowMs())", content: content, trigger: nil)
    UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
  }

  nonisolated func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    willPresent notification: UNNotification,
    withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
  ) {
    completionHandler([.banner, .sound])
  }

  func registerDownload(id: String, download: WKDownload, filename: String, path: String, totalBytes: Int64) {
    liveDownloads[id] = download
    let item = DownloadItemRecord(
      id: id,
      filename: filename,
      path: path,
      receivedBytes: max(0, download.progress.completedUnitCount),
      totalBytes: max(0, totalBytes),
      status: "downloading",
      error: nil,
      updatedAtMs: nowMs()
    )
    downloadItems.insert(item, at: 0)
    if downloadItems.count > 12 {
      downloadItems = Array(downloadItems.prefix(12))
    }
    startDownloadProgressTimerIfNeeded()
    emitSnapshot()
    // When sidebar is visible, the Telegram-style bottom-left pill cleanly shows live progress without
    // overlapping Muse's composer; when sidebar is collapsed, show the floating HUD indicator instead.
    if sidebarCollapsed {
      handleDownloadStarted(filename: filename)
    }
  }

  func completeDownload(id: String, url: URL) {
    liveDownloads.removeValue(forKey: id)
    if liveDownloads.isEmpty {
      downloadProgressTimer?.invalidate()
      downloadProgressTimer = nil
    }
    let finalSize = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
    if let idx = downloadItems.firstIndex(where: { $0.id == id }) {
      let knownTotal = max(downloadItems[idx].totalBytes, finalSize)
      downloadItems[idx].receivedBytes = knownTotal > 0 ? knownTotal : downloadItems[idx].receivedBytes
      downloadItems[idx].totalBytes = knownTotal
      downloadItems[idx].status = "done"
      downloadItems[idx].error = nil
      downloadItems[idx].updatedAtMs = nowMs()
    }
    emitSnapshot()
    handleDownloadSaved(url: url)
  }

  func failDownload(id: String, message: String) {
    liveDownloads.removeValue(forKey: id)
    if liveDownloads.isEmpty {
      downloadProgressTimer?.invalidate()
      downloadProgressTimer = nil
    }
    if let idx = downloadItems.firstIndex(where: { $0.id == id }) {
      if downloadItems[idx].status != "canceled" {
        downloadItems[idx].status = "error"
        downloadItems[idx].error = message
        downloadItems[idx].updatedAtMs = nowMs()
      }
    }
    emitSnapshot()
    handleDownloadFailed(message: message)
  }

  private func startDownloadProgressTimerIfNeeded() {
    guard downloadProgressTimer == nil, !liveDownloads.isEmpty else { return }
    downloadProgressTimer = Timer.scheduledTimer(withTimeInterval: 0.16, repeats: true) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self else { return }
        if self.liveDownloads.isEmpty {
          self.downloadProgressTimer?.invalidate()
          self.downloadProgressTimer = nil
          return
        }
        var changed = false
        for (id, dl) in self.liveDownloads {
          guard let idx = self.downloadItems.firstIndex(where: { $0.id == id }) else { continue }
          var rec = max(0, dl.progress.completedUnitCount)
          let tot = max(self.downloadItems[idx].totalBytes, max(0, dl.progress.totalUnitCount))
          if rec == 0, let attrs = try? FileManager.default.attributesOfItem(atPath: self.downloadItems[idx].path),
             let sz = (attrs[.size] as? NSNumber)?.int64Value, sz > 0 {
            rec = sz
          }
          if tot > 0 && rec > tot { rec = tot }
          if self.downloadItems[idx].receivedBytes != rec || self.downloadItems[idx].totalBytes != tot {
            self.downloadItems[idx].receivedBytes = rec
            self.downloadItems[idx].totalBytes = tot
            self.downloadItems[idx].updatedAtMs = nowMs()
            changed = true
          }
        }
        if changed {
          self.emitSnapshot()
        }
      }
    }
  }

  func handleDownloadStarted(filename: String) {
    guard let containerView else { return }
    hudToast.show(
      kind: .downloading,
      title: "正在下载文件…",
      subtitle: filename,
      revealURL: nil,
      autoDismissSeconds: nil,
      in: containerView
    )
  }

  func handleDownloadSaved(url: URL) {
    let name = url.lastPathComponent
    if let containerView {
      hudToast.show(
        kind: .saved,
        title: "已保存至「下载」文件夹",
        subtitle: name,
        revealURL: url,
        autoDismissSeconds: 6.5,
        in: containerView
      )
    }
    guard Bundle.main.bundleURL.pathExtension == "app",
          Bundle.main.bundleIdentifier != nil else { return }
    let content = UNMutableNotificationContent()
    content.title = "文件已保存"
    content.body = "已保存至「下载」：\(name)（点击在访达中显示）"
    content.sound = .default
    content.userInfo = ["revealFile": url.path]
    let req = UNNotificationRequest(identifier: "muse-dl-\(nowMs())", content: content, trigger: nil)
    UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
  }

  func handleDownloadFailed(message: String) {
    if let containerView {
      hudToast.show(
        kind: .error,
        title: "文件保存失败",
        subtitle: message,
        revealURL: nil,
        autoDismissSeconds: 6.0,
        in: containerView
      )
    }
  }

  nonisolated func userNotificationCenter(
    _ center: UNUserNotificationCenter,
    didReceive response: UNNotificationResponse,
    withCompletionHandler completionHandler: @escaping () -> Void
  ) {
    let userInfo = response.notification.request.content.userInfo
    let revealPath = userInfo["revealFile"] as? String
    let accId = userInfo["accountId"] as? String
    let openUpdate = (userInfo["openUpdate"] as? Bool) == true
    Task { @MainActor [weak self] in
      if let revealPath, FileManager.default.fileExists(atPath: revealPath) {
        NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: revealPath)])
        return
      }
      guard let self else { return }
      NSApp.activate(ignoringOtherApps: true)
      self.window?.makeKeyAndOrderFront(nil)
      if openUpdate {
        self.activeSection = "settings"
        self.emitSnapshot()
        return
      }
      if let accId, self.store.accounts.contains(where: { $0.id == accId }) {
        _ = try? await self.selectAccount(accId)
      }
    }
    completionHandler()
  }

  @objc private func toggleWindow() {
    if window.isVisible && window.isKeyWindow {
      window.orderOut(nil)
    } else {
      NSApp.activate(ignoringOtherApps: true)
      window.makeKeyAndOrderFront(nil)
    }
  }

  private func setupMainWindow() {
    let rect = NSRect(x: 0, y: 0, width: 1360, height: 880)
    window = NSWindow(
      contentRect: rect,
      styleMask: [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView],
      backing: .buffered,
      defer: false
    )
    window.title = "MuseMux"
    window.titleVisibility = .hidden
    window.titlebarAppearsTransparent = true
    window.minSize = NSSize(width: 980, height: 640)
    window.center()
    window.delegate = self

    containerView = NSView(frame: rect)
    containerView.wantsLayer = true
    containerView.autoresizingMask = [.width, .height]
    window.contentView = containerView

    let cfg = WKWebViewConfiguration()
    let ucc = WKUserContentController()
    ucc.addScriptMessageHandler(self, contentWorld: .page, name: "museBridge")
    cfg.userContentController = ucc
    cfg.preferences.setValue(true, forKey: "allowFileAccessFromFileURLs")

    uiWebView = ShellWebView(frame: containerView.bounds, configuration: cfg)
    uiWebView.autoresizingMask = [.width, .height]
    uiWebView.navigationDelegate = self
    uiWebView.uiDelegate = self
    containerView.addSubview(uiWebView)

    if let uiDir = Bundle.main.resourceURL?.appendingPathComponent("ui", isDirectory: true) {
      let indexUrl = uiDir.appendingPathComponent("index.html")
      uiWebView.loadFileURL(indexUrl, allowingReadAccessTo: uiDir)
    }

    window.makeKeyAndOrderFront(nil)
    positionTrafficLights()
    NSApp.activate(ignoringOtherApps: true)

    mouseDownMonitor = NSEvent.addLocalMonitorForEvents(matching: .leftMouseDown) { [weak self] event in
      if event.window == self?.window {
        self?.lastWindowMouseDown = event
      }
      return event
    }
  }

  private func currentStageFrame() -> NSRect {
    guard let bounds = containerView?.bounds else {
      return NSRect(x: SIDEBAR_WIDTH, y: 0, width: 1000, height: 760)
    }
    let leftW: CGFloat = (sidebarCollapsed || miniMode) ? 0 : SIDEBAR_WIDTH
    let topInset: CGFloat = miniMode ? TOP_BAR_HEIGHT : (TOP_BAR_HEIGHT + ACCOUNT_SUBBAR_HEIGHT)
    let w = max(200, bounds.width - leftW)
    let h = max(200, bounds.height - topInset)
    // AppKit origin is bottom-left: y = 0, height = bounds.height - topInset
    return NSRect(x: leftW, y: 0, width: w, height: h)
  }

  func setBackgroundSuspended(_ entry: WarmMuseView, _ suspended: Bool) {
    if !suspended {
      entry.suspendTask?.cancel()
      entry.suspendTask = nil
    }
    guard entry.bgSuspended != suspended else { return }
    entry.bgSuspended = suspended
    let js = "window.__museSetBgSuspended && window.__museSetBgSuspended(\(suspended ? "true" : "false"));"
    entry.webView.evaluateJavaScript(js, completionHandler: nil)
  }

  func evictBrokenWarmView(_ accountId: String, view: WarmMuseView) {
    guard warmPool[accountId] === view else { return }
    removeWarmEntry(accountId)
    emitSnapshot()
  }

  func scheduleBackgroundHibernate(for entry: WarmMuseView, delaySeconds: Double) {
    entry.suspendTask?.cancel()
    entry.suspendTask = nil
    guard store.settings.pauseBackgroundConnections else {
      setBackgroundSuspended(entry, false)
      return
    }
    let accId = entry.accountId
    let delayNs = UInt64(max(0.2, delaySeconds) * 1_000_000_000)
    entry.suspendTask = Task { @MainActor [weak self, weak entry] in
      try? await Task.sleep(nanoseconds: delayNs)
      guard let self, let entry, !Task.isCancelled, !self.isQuitting else { return }
      entry.suspendTask = nil
      guard self.store.settings.pauseBackgroundConnections,
            self.warmPool[accId] === entry,
            !entry.isForeground,
            !self.busyMembers.contains("muse:\(accId)"),
            (self.relayActiveUntilMs[accId] ?? 0) <= nowMs(),
            !self.syncingAccountIds.contains(accId),
            self.accountBotStates[accId] != "working" else { return }
      self.setBackgroundSuspended(entry, true)
    }
  }

  // MARK: - 1.13.9 account-page approval monitor bridges
  // warmPool and friends stay private; the monitor (in
  // ApprovalNotifyController.swift) goes through these.

  func accountApprovalWarmView(_ accountId: String) -> WarmMuseView? {
    warmPool[accountId]
  }

  func accountApprovalIsBusy(_ accountId: String) -> Bool {
    busyMembers.contains("muse:\(accountId)")
      || syncingAccountIds.contains(accountId)
      || (relayActiveUntilMs[accountId] ?? 0) > nowMs()
      || accountBotStates[accountId] == "working"
  }

  func accountApprovalHasSameProxyWarmConflict(_ account: MuseAccountRecord) -> Bool {
    hasSameProxyWarmConflict(for: account)
  }

  /// Short-lived off-screen probe view for a cold (evicted) account:
  /// shares the account's isolated data store + proxy and the same
  /// injected scripts as a warm view, but never enters warmPool, so
  /// the prewarm cap / same-proxy warm limit / hibernation policy
  /// are untouched. Caller must remove it via the paired call.
  func makeAccountApprovalColdProbeView(
    account: MuseAccountRecord
  ) -> WKWebView? {
    guard containerView != nil else { return nil }
    let uuid = deterministicDataStoreUUID(for: account.id)
    let ds = WKWebsiteDataStore(forIdentifier: uuid)
    if let proxyUrl = account.proxyUrl,
       let proxyCfg = makeProxyConfiguration(from: proxyUrl) {
      ds.proxyConfigurations = [proxyCfg]
    } else {
      ds.proxyConfigurations = []
    }
    let cfg = WKWebViewConfiguration()
    cfg.websiteDataStore = ds
    let ucc = WKUserContentController()
    if let tz = account.timezone, !tz.isEmpty {
      ucc.addUserScript(WKUserScript(
        source: MuseScripts.timezoneOverrideJs(tz),
        injectionTime: .atDocumentStart, forMainFrameOnly: false))
    }
    ucc.addUserScript(WKUserScript(
      source: MuseScripts.backgroundRafInitJs,
      injectionTime: .atDocumentStart, forMainFrameOnly: false))
    ucc.addUserScript(WKUserScript(
      source: MuseScripts.backgroundSuspendInitJs,
      injectionTime: .atDocumentStart, forMainFrameOnly: true))
    ucc.addUserScript(WKUserScript(
      source: MuseScripts.netHookInitJs,
      injectionTime: .atDocumentStart, forMainFrameOnly: true))
    ucc.addUserScript(WKUserScript(
      source: MuseScripts.runtimeInitJs,
      injectionTime: .atDocumentStart, forMainFrameOnly: true))
    cfg.userContentController = ucc
    let wv = WKWebView(
      frame: NSRect(x: -2400, y: -2400, width: 1024, height: 768),
      configuration: cfg)
    wv.isHidden = true
    wv.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
    containerView.addSubview(wv)
    return wv
  }

  func removeAccountApprovalColdProbeView(_ wv: WKWebView) {
    wv.stopLoading()
    wv.removeFromSuperview()
  }

  /// Only reloads if a foreground view is genuinely stuck on about:blank or empty after settling (never interrupts active hydration).
  private func verifyForegroundHealth(_ accountId: String, entry: WarmMuseView) {
    Task { @MainActor [weak self, weak entry] in
      try? await Task.sleep(nanoseconds: 4_500_000_000)
      guard let self, let entry, !self.isQuitting,
            self.warmPool[accountId] === entry,
            entry.isForeground,
            !entry.webView.isLoading else { return }
      let urlStr = entry.webView.url?.absoluteString ?? ""
      if urlStr.isEmpty || urlStr == "about:blank" {
        entry.ready = false
        entry.hasPaintedOnce = false
        entry.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
        return
      }
      let len = (try? await entry.webView.evaluateJavaScript("(document.body && document.body.innerText || '').trim().length")) as? Int ?? -1
      if len == 0 {
        entry.ready = false
        entry.hasPaintedOnce = false
        entry.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
      }
    }
  }

  private var isSplitActive: Bool {
    guard !miniMode,
          let secId = splitSecondaryAccountId,
          secId != activeAccountId,
          store.accounts.contains(where: { $0.id == secId }) else {
      return false
    }
    return true
  }

  func layoutWebViews() {
    guard containerView != nil, uiWebView != nil else { return }
    let showStage = activeSection == "accounts" && !modalOpen && activeAccountId != nil
    let baseFrame = currentStageFrame()
    let splitActive = showStage && isSplitActive

    let leftFrame: NSRect
    let rightFrame: NSRect
    if splitActive {
      let paneH = max(160, baseFrame.height - SPLIT_HEADER_HEIGHT)
      let usableW = max(240, baseFrame.width - SPLIT_DIVIDER_WIDTH)
      let leftW = round(usableW * splitRatio)
      let rightW = max(120, usableW - leftW)
      leftFrame = NSRect(x: baseFrame.minX, y: 0, width: leftW, height: paneH)
      rightFrame = NSRect(x: baseFrame.minX + leftW + SPLIT_DIVIDER_WIDTH, y: 0, width: rightW, height: paneH)
    } else {
      leftFrame = baseFrame
      rightFrame = baseFrame
    }

    for (accId, entry) in warmPool {
      let isPrimary = showStage && accId == activeAccountId
      let isSecondary = splitActive && accId == splitSecondaryAccountId
      let shouldShow = isPrimary || isSecondary
      let targetFrame = isSecondary ? rightFrame : leftFrame
      if (shouldShow || !entry.hasPaintedOnce) && entry.webView.frame != targetFrame {
        entry.webView.frame = targetFrame
      }
      let becameForeground = shouldShow && !entry.isForeground
      if shouldShow {
        if entry.webView.isHidden {
          entry.webView.isHidden = false
        }
        if entry.webView.superview == nil || !entry.isForeground {
          containerView.addSubview(entry.webView, positioned: .above, relativeTo: uiWebView)
        }
        entry.isForeground = true
        setBackgroundSuspended(entry, false)
        if becameForeground {
          entry.webView.needsLayout = true
          entry.webView.needsDisplay = true
          if entry.ready {
            entry.webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs, completionHandler: nil)
          }
          verifyForegroundHealth(accId, entry: entry)
        }
      } else {
        if entry.webView.superview == nil || entry.isForeground {
          containerView.addSubview(entry.webView, positioned: .below, relativeTo: uiWebView)
        }
        entry.isForeground = false
        let isGroupWorking = busyMembers.contains("muse:\(accId)")
        let isRelayActive = (relayActiveUntilMs[accId] ?? 0) > nowMs()
        // Keep isHidden = false ONLY during initial off-screen paint OR while actively executing a group-chat/relay turn
        // behind uiWebView (so macOS WebKit does not throttle JS timers / React DOM / getBoundingClientRect()!).
        // Once idle & painted, hide it to drop background GPU/CPU usage to ~0% (instant reveal on switch!).
        let shouldHide = entry.hasPaintedOnce && !isGroupWorking && !isRelayActive
        if entry.webView.isHidden != shouldHide {
          entry.webView.isHidden = shouldHide
        }
        if isGroupWorking || isRelayActive {
          setBackgroundSuspended(entry, false)
        } else if entry.ready && !entry.bgSuspended && entry.suspendTask == nil && store.settings.pauseBackgroundConnections {
          scheduleBackgroundHibernate(for: entry, delaySeconds: 2.0)
        }
      }
    }
    hudToast.reposition(in: containerView)
  }

  // MARK: - Snapshot & Push to UI

  func makeSnapshot() -> ManagerSnapshot {
    let errs = accountErrors.map { AccountPageError(accountId: $0.key, message: $0.value) }
    let botStates = accountBotStates.map { AccountBotState(accountId: $0.key, status: $0.value) }
    let adapters = mergeSiteAdapters(store.siteAdapterOverrides)
    let ovJson: String
    if store.siteAdapterOverrides.isEmpty {
      ovJson = ""
    } else {
      let enc = JSONEncoder()
      enc.outputFormatting = [.prettyPrinted]
      ovJson = String(data: (try? enc.encode(store.siteAdapterOverrides)) ?? Data(), encoding: .utf8) ?? ""
    }
    let ver = currentAppVersion()
    return ManagerSnapshot(
      platform: "darwin",
      appVersion: ver,
      activeSection: activeSection,
      accounts: store.accounts,
      activeAccountId: activeAccountId,
      warmAccountIds: warmPool.filter { $0.value.ready || $0.key == activeAccountId }.map(\.key),
      accountErrors: errs,
      accountBotStates: botStates,
      syncingAccountIds: Array(syncingAccountIds),
      groupChats: store.groupChats,
      activeGroupId: activeGroupId,
      externalAgents: store.externalAgents,
      museCodeProviders: store.museCodeProviders,
      museCodeStatus: MuseCodeManager.readStatus(
        providers: store.museCodeProviders,
        savedActiveId: store.activeMuseCodeProviderId,
        proxyStatus: museCodeProxy.status()
      ),
      usageLedger: usageTracker.snapshot(),
      skills: store.skills,
      plugins: store.plugins,
      quickPrompts: store.quickPrompts,
      siteAdapters: SiteAdaptersSnapshot(adapters: adapters, hasOverrides: !store.siteAdapterOverrides.isEmpty, overrideJson: ovJson),
      settings: store.settings,
      globalShortcutActive: true,
      globalShortcutError: nil,
      notice: notice,
      userDataDir: userDataDir.path,
      skillsDir: skillsDir.path,
      updateState: updateState,
      downloads: downloadItems,
      relayState: relayState,
      relayVaultStatus: relayVaultStatus,
      syncState: store.syncState,
      memoryBackups: store.memoryBackups.map(\.meta)
        .sorted { $0.createdAtMs > $1.createdAtMs },
      memoryBackupState: memoryBackupStateInfo(),
      directChats: store.directChats,
      activeDirectChatId: store.activeDirectChatId,
      approvalAudit: Array(store.approvalAudit.suffix(50)),
      loginSyncAudit: Array(store.loginSyncAudit.suffix(50)),
      syncedLogins: store.syncedLogins,
      loginSyncOffer: pendingLoginSyncOffer.flatMap { offer in
        offer.expiresAtMs > nowMs() ? LoginSyncOfferInfo(
          deviceId: offer.deviceId,
          deviceName: store.settings.relay.devices
            .first(where: { $0.deviceId == offer.deviceId })?.deviceName ?? "已绑定手机",
          accountAliases: offer.accountIds.compactMap { id in
            store.accounts.first(where: { $0.id == id })?.alias
          },
          expiresAtMs: offer.expiresAtMs) : nil
      },
      approvalNotify: approvalNotifyPublicState()
    )
  }

  @discardableResult
  func persistAndEmit() -> ManagerSnapshot {
    StorePersistence.saveAtomic(store, to: storeUrl)
    let snap = makeSnapshot()
    emitSnapshot(snap)
    return snap
  }

  func emitSnapshot(_ snap: ManagerSnapshot? = nil) {
    let s = snap ?? makeSnapshot()
    guard let data = try? JSONEncoder().encode(s),
          let json = String(data: data, encoding: .utf8) else { return }
    let js = "window.__museOnSnapshot && window.__museOnSnapshot(\(json));"
    uiWebView?.evaluateJavaScript(js, completionHandler: nil)
  }

  // MARK: - WKWebView Isolation & Probing

  private func effectiveSameProxyWarmLimit() -> Int {
    if store.settings.isolateSameProxyKeepAlive { return 1 }
    return max(1, min(MAX_WARM_VIEWS, store.settings.sameProxyWarmLimit))
  }

  private func normalizedProxyKey(for account: MuseAccountRecord) -> String {
    (account.proxyUrl ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
  }

  private func normalizedProxyKey(forAccountId accountId: String) -> String {
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else { return "" }
    return normalizedProxyKey(for: acc)
  }

  private func removeWarmEntry(_ accountId: String) {
    if let entry = warmPool.removeValue(forKey: accountId) {
      entry.suspendTask?.cancel()
      entry.suspendTask = nil
      entry.webView.stopLoading()
      entry.webView.removeFromSuperview()
    }
  }

  /// Enforces the per-proxy-group warm cap using LRU eviction (always keeping target, active account, and busy group members).
  private func releaseSameProxyPeers(for target: MuseAccountRecord, reservingNewSlot: Bool = false) {
    let limit = effectiveSameProxyWarmLimit()
    let tp = normalizedProxyKey(for: target)
    let targetPresent = warmPool[target.id] != nil
    let extraSlot = (reservingNewSlot && !targetPresent) ? 1 : 0

    while true {
      let groupIds = warmPool.keys.filter { normalizedProxyKey(forAccountId: $0) == tp }
      if groupIds.count + extraSlot <= limit { break }
      let evictable = groupIds
        .filter { $0 != target.id && $0 != activeAccountId && !busyMembers.contains("muse:\($0)") }
        .compactMap { warmPool[$0] }
        .min(by: { $0.lastUsedMs < $1.lastUsedMs })
      guard let victim = evictable else { break }
      removeWarmEntry(victim.accountId)
    }
  }

  func ensureAccountView(
    _ accountId: String,
    foreground: Bool,
    initialCookies: [CookieSpec]? = nil,
    clearBeforeImport: Bool = false
  ) async throws -> WarmMuseView {
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else { throw AppError("账号不存在") }
    if let existing = warmPool[accountId], initialCookies == nil {
      existing.lastUsedMs = nowMs()
      if foreground { releaseSameProxyPeers(for: acc, reservingNewSlot: false) }
      return existing
    }
    removeWarmEntry(accountId)
    releaseSameProxyPeers(for: acc, reservingNewSlot: true)
    if warmPool.count >= MAX_WARM_VIEWS {
      if let oldest = warmPool.values
        .filter({ $0.accountId != accountId && $0.accountId != activeAccountId && $0.accountId != splitSecondaryAccountId && !busyMembers.contains("muse:\($0.accountId)") })
        .min(by: { $0.lastUsedMs < $1.lastUsedMs }) {
        removeWarmEntry(oldest.accountId)
      }
    }
    let entry = WarmMuseView(accountId: accountId, account: acc, frame: currentStageFrame(), controller: self)
    warmPool[accountId] = entry
    entry.webView.isHidden = false
    if foreground {
      entry.isForeground = true
      containerView.addSubview(entry.webView, positioned: .above, relativeTo: uiWebView)
    } else {
      entry.isForeground = false
      containerView.addSubview(entry.webView, positioned: .below, relativeTo: uiWebView)
    }

    if clearBeforeImport {
      await entry.dataStore.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
    }
    if let cookies = initialCookies, !cookies.isEmpty {
      for spec in cookies {
        if let hc = makeHTTPCookie(from: spec) {
          await entry.dataStore.httpCookieStore.setCookie(hc)
        }
      }
    }

    entry.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
    layoutWebViews()
    return entry
  }

  private func hasSameProxyWarmConflict(for account: MuseAccountRecord) -> Bool {
    let limit = effectiveSameProxyWarmLimit()
    let tp = normalizedProxyKey(for: account)
    var count = warmPool.keys.filter { $0 != account.id && normalizedProxyKey(forAccountId: $0) == tp }.count
    if let activeId = activeAccountId,
       activeId != account.id,
       warmPool[activeId] == nil,
       normalizedProxyKey(forAccountId: activeId) == tp {
      count += 1
    }
    return count >= limit
  }

  /// Gently prewarms authenticated cold accounts into `warmPool` only when background hibernation is disabled
  /// (when `pauseBackgroundConnections` is on, accounts load on-demand to keep RAM footprint low).
  private func prewarmEligibleColdAccounts() async {
    guard !prewarmInflight && !isQuitting else { return }
    guard !store.settings.pauseBackgroundConnections else { return }
    prewarmInflight = true
    defer { prewarmInflight = false }

    let candidates = store.accounts.filter { acc in
      acc.authState != "logged_out" && warmPool[acc.id] == nil
    }
    for acc in candidates {
      if isQuitting || warmPool.count >= MAX_WARM_VIEWS { break }
      if warmPool[acc.id] != nil { continue }
      if hasSameProxyWarmConflict(for: acc) { continue }
      _ = try? await ensureAccountView(acc.id, foreground: false)
      emitSnapshot()
      try? await Task.sleep(nanoseconds: 1_200_000_000)
    }
  }

  /// Evicts idle background WKWebViews to release OS WebContent RAM while keeping cookies/session persisted on disk.
  @discardableResult
  private func reclaimIdleBackgroundViews(forceAll: Bool = false) -> Int {
    if !forceAll && !store.settings.pauseBackgroundConnections { return 0 }
    let now = nowMs()
    let idleThresholdMs: Int64 = forceAll ? 0 : 4 * 60 * 1000
    var toEvict: [String] = []
    for (accId, entry) in warmPool {
      if accId == activeAccountId || accId == splitSecondaryAccountId { continue }
      if entry.isForeground { continue }
      if busyMembers.contains("muse:\(accId)") { continue }
      if (relayActiveUntilMs[accId] ?? 0) > now { continue }
      if syncingAccountIds.contains(accId) { continue }
      let bot = accountBotStates[accId] ?? "idle"
      if !forceAll && (bot == "working" || bot == "needs_auth") { continue }
      if forceAll || (now - entry.lastUsedMs >= idleThresholdMs) {
        toEvict.append(accId)
      }
    }
    for id in toEvict {
      removeWarmEntry(id)
    }
    if !toEvict.isEmpty {
      layoutWebViews()
      emitSnapshot()
    }
    return toEvict.count
  }

  func syncPluginsToView(_ entry: WarmMuseView) async {
    let autoPl = store.plugins.first(where: { $0.id == "builtin-auto-approve" })
    // Phase-1: settings.autoApprove is the single source of truth; the plugin
    // record only mirrors it (kept in sync on toggle/load/updateSettings).
    let autoEnabled = store.settings.autoApprove
    let preferSingleAllow = autoPl?.config["preferSingleAllow"]?.boolValue ?? true
    let allowAllPermissions = autoPl?.config["allowAllPermissions"]?.boolValue ?? false
    let cooldownMs = autoPl?.config["cooldownMs"]?.intValue ?? 4000
    let extraDanger = autoPl?.config["extraDangerKeywords"]?.stringValue ?? ""

    let slashPl = store.plugins.first(where: { $0.id == "builtin-quick-skill-palette" })
    let slashEnabled = slashPl?.enabled ?? true
    var slashItems: [PluginSlashCommand] = []
    if slashEnabled {
      for sk in store.skills where sk.enabled && sk.scope != "group_chat" {
        slashItems.append(PluginSlashCommand(command: sk.slug, title: sk.name, description: sk.description, template: sk.content))
      }
      for pl in store.plugins where pl.enabled {
        if let cmds = pl.slashCommands { slashItems.append(contentsOf: cmds) }
      }
    }

    let cssBlocks = store.plugins.filter { $0.enabled && !($0.customCss ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }.compactMap(\.customCss).joined(separator: "\n")

    let js = """
    (() => {
      window.__museAutoApprove = \(autoEnabled ? "true" : "false");
      window.__museAutoApprovePreferAlways = \(preferSingleAllow ? "false" : "true");
      window.__museAutoApproveAllPermissions = \(allowAllPermissions ? "true" : "false");
      window.__museAutoApproveCooldownMs = \(cooldownMs);
      window.__museAutoApproveExtraDanger = \(MuseScripts.jsonString(extraDanger));
      window.__museSlashEnabled = \(slashEnabled ? "true" : "false");
      window.__museSlashItems = \(MuseScripts.jsonString(slashItems));
      let st = document.getElementById('__muse_plugin_css__');
      if (!st) { st = document.createElement('style'); st.id = '__muse_plugin_css__'; (document.head || document.documentElement).appendChild(st); }
      st.textContent = \(MuseScripts.jsonString(cssBlocks));
    })();
    """
    _ = try? await entry.webView.evaluateJavaScript(js)
  }

  func syncPluginsToAllViews() async {
    for entry in warmPool.values { await syncPluginsToView(entry) }
  }

  private func writeCookies(_ cookies: [CookieSpec], toAccountId accountId: String) async -> Int {
    let uuid = deterministicDataStoreUUID(for: accountId)
    let dataStore = warmPool[accountId]?.dataStore ?? WKWebsiteDataStore(forIdentifier: uuid)
    var count = 0
    for spec in cookies where isMuseAllowedCookieDomain(spec.domain) {
      if let hc = makeHTTPCookie(from: spec) {
        await dataStore.httpCookieStore.setCookie(hc)
        count += 1
      }
    }
    return count
  }

  func readCookies(fromAccountId accountId: String) async -> [CookieSpec] {
    let uuid = deterministicDataStoreUUID(for: accountId)
    let dataStore = warmPool[accountId]?.dataStore ?? WKWebsiteDataStore(forIdentifier: uuid)
    let all = await dataStore.httpCookieStore.allCookies()
    return all.filter { isMuseAllowedCookieDomain($0.domain) }.map(cookieSpec(from:))
  }

  func isWarmViewCurrent(_ accountId: String, view: WarmMuseView) -> Bool {
    warmPool[accountId] === view
  }

  func isActiveAccount(_ accountId: String) -> Bool {
    activeAccountId == accountId
  }

  func accountMissingQuotaOrEmail(_ accountId: String) -> Bool {
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else { return false }
    return acc.authState != "logged_out" && (acc.quotaDetail == nil || acc.email == nil || acc.avatarUrl == nil)
  }

  private func refreshAllCookieExpiries() async {
    var changed = false
    for idx in store.accounts.indices {
      let accId = store.accounts[idx].id
      if store.accounts[idx].authState == "logged_out" { continue }
      let cookies = await readCookies(fromAccountId: accId)
      if store.accounts[idx].email == nil, let hint = extractEmailHintFromCookies(cookies) {
        store.accounts[idx].email = hint
        if store.accounts[idx].autoAlias || store.accounts[idx].alias.hasPrefix("待登录账号") || store.accounts[idx].alias.hasPrefix("Muse 账号") {
          store.accounts[idx].alias = hint
        }
        changed = true
      }
      let exp = summarizeCookieExpiry(cookies)
      let expChanged: Bool = {
        switch (store.accounts[idx].cookieExpiresAtMs, exp.expiresAtMs) {
        case (nil, nil): return false
        case let (a?, b?): return abs(a - b) >= 3_600_000
        default: return true
        }
      }()
      if expChanged || store.accounts[idx].cookieSessionOnly != exp.sessionOnly {
        store.accounts[idx].cookieExpiresAtMs = exp.expiresAtMs
        store.accounts[idx].cookieSessionOnly = exp.sessionOnly
        changed = true
      }
    }
    if changed { persistAndEmit() }
  }

  func probeAccountView(_ accountId: String, forceQuota: Bool, customWebView: WKWebView? = nil) async {
    guard let targetWv = customWebView ?? warmPool[accountId]?.webView,
          store.accounts.contains(where: { $0.id == accountId }) else { return }

    let warmEntryForWake = (customWebView == nil && forceQuota) ? warmPool[accountId] : nil
    if let warmEntryForWake, warmEntryForWake.bgSuspended {
      setBackgroundSuspended(warmEntryForWake, false)
    }
    defer {
      if let warmEntryForWake, !warmEntryForWake.isForeground, store.settings.pauseBackgroundConnections {
        scheduleBackgroundHibernate(for: warmEntryForWake, delaySeconds: 2.0)
      }
    }

    if forceQuota {
      let triggerJs = """
      (() => {
        try {
          if (typeof window.__museVerifySession === 'function') window.__museVerifySession(true);
          if (typeof window.__museRefreshIdentity === 'function') window.__museRefreshIdentity();
          if (typeof window.__museRefreshBackendQuota === 'function') window.__museRefreshBackendQuota(true);
        } catch (_) {}
      })();
      """
      _ = try? await targetWv.evaluateJavaScript(triggerJs)
      // Wait up to ~3.6s until backend quota settles (handles proxy latency cleanly)
      for _ in 0..<5 {
        try? await Task.sleep(nanoseconds: 720_000_000)
        let ready = (try? await targetWv.evaluateJavaScript("Boolean(window.__museQuotaDetail && !window.__museQuotaInflight)")) as? Bool ?? false
        if ready { break }
      }
    }

    guard let raw = (try? await targetWv.evaluateJavaScript(MuseScripts.identityProbeJs)) as? String,
          let data = raw.data(using: .utf8),
          let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let idx = store.accounts.firstIndex(where: { $0.id == accountId }) else { return }

    var changed = false
    var transientChanged = false
    let pageErr = (obj["pageError"] as? String) ?? ""
    if !pageErr.isEmpty {
      if accountErrors[accountId] != pageErr { accountErrors[accountId] = pageErr; transientChanged = true }
    } else if accountErrors.removeValue(forKey: accountId) != nil {
      transientChanged = true
    }

    if let typed = obj["typed"] as? String, !typed.isEmpty {
      typedEmailHints[accountId] = typed
    }

    let nextBotStatus = (obj["botStatus"] as? String) ?? "idle"
    if updateBotStatus(accountId, nextStatus: nextBotStatus, allowNotify: customWebView == nil) {
      transientChanged = true
    }

    if (obj["loggedOut"] as? Bool) == true {
      if store.accounts[idx].authState != "logged_out" {
        store.accounts[idx].authState = "logged_out"
        store.accounts[idx].quotaText = nil
        store.accounts[idx].quotaPercent = nil
        store.accounts[idx].quotaDetail = nil
        store.accounts[idx].cookieExpiresAtMs = nil
        store.accounts[idx].cookieSessionOnly = false
        changed = true
      }
    } else if (obj["auth"] as? Bool) == true {
      if store.accounts[idx].authState != "authenticated" {
        store.accounts[idx].authState = "authenticated"
        changed = true
      }
      if store.accounts[idx].alias.hasPrefix("待登录账号") {
        let fallback = store.accounts[idx].alias.replacingOccurrences(of: "待登录账号", with: "Muse 账号")
        store.accounts[idx].alias = store.accounts[idx].email ?? typedEmailHints[accountId] ?? store.accounts[idx].displayName ?? fallback
        store.accounts[idx].autoAlias = true
        changed = true
      }
    }

    let emailAuthoritative = (obj["emailAuthoritative"] as? Bool) == true
    let typedEmail = ((obj["auth"] as? Bool) == true) ? typedEmailHints[accountId] : nil
    let detectedEmail = (obj["email"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? typedEmail
    let isAuthoritative = emailAuthoritative || (typedEmail != nil && detectedEmail == typedEmail)
    if let email = detectedEmail {
      // Never let a non-authoritative scrape from muse.ai overwrite an already-known account email!
      // Only fill when email is missing, OR when the source is truly authoritative (Meta Accounts Center / login form)
      // and the user has not manually locked a custom email in account settings.
      let canUpdate = (store.accounts[idx].email == nil) || (isAuthoritative && !store.accounts[idx].emailLocked)
      if canUpdate && store.accounts[idx].email != email {
        store.accounts[idx].email = email
        if store.accounts[idx].autoAlias || store.accounts[idx].alias.hasPrefix("待登录账号") || store.accounts[idx].alias.hasPrefix("Muse 账号") {
          store.accounts[idx].alias = email
          store.accounts[idx].autoAlias = true
        }
        changed = true
      }
    }
    if let dn = obj["displayName"] as? String, !dn.isEmpty, store.accounts[idx].displayName != dn {
      store.accounts[idx].displayName = dn
      if (store.accounts[idx].autoAlias || store.accounts[idx].alias.hasPrefix("待登录账号")) && store.accounts[idx].email == nil {
        store.accounts[idx].alias = dn
      }
      changed = true
    }
    if let av = obj["avatar"] as? String, !av.isEmpty, store.accounts[idx].avatarUrl != av {
      store.accounts[idx].avatarUrl = av
      changed = true
    }
    if let qdObj = obj["quotaDetail"], !(qdObj is NSNull),
       let qdData = try? JSONSerialization.data(withJSONObject: qdObj),
       let qd = try? JSONDecoder().decode(QuotaDetail.self, from: qdData) {
      // P1: freshness timestamp refreshes on every sniff, not only on
      // change, so the quota dashboard staleness label is trustworthy.
      store.accounts[idx].lastSyncedAtMs = nowMs()
      if store.accounts[idx].quotaDetail != qd {
        store.accounts[idx].quotaDetail = qd
        store.accounts[idx].quotaText = (obj["quotaText"] as? String) ?? qd.planValue
        store.accounts[idx].quotaPercent = obj["quotaPct"] as? Int
        if let usedPct = qd.planUsedPercent {
          _ = usageTracker.recordMuseQuota(accountId: accountId, alias: store.accounts[idx].alias, usedPercent: usedPct)
        }
        changed = true
        let updatedAcc = store.accounts[idx]
        Task { @MainActor [weak self] in
          await self?.maybeAutoRelayForAccount(updatedAcc)
        }
      }
    } else if let qt = obj["quotaText"] as? String, !qt.isEmpty, qt != "正在同步额度…", store.accounts[idx].quotaDetail == nil {
      if store.accounts[idx].quotaText != qt {
        store.accounts[idx].quotaText = qt
        store.accounts[idx].quotaPercent = obj["quotaPct"] as? Int
        changed = true
      }
    }

    let cookies = await readCookies(fromAccountId: accountId)
    if store.accounts[idx].email == nil, let hint = extractEmailHintFromCookies(cookies) {
      store.accounts[idx].email = hint
      if store.accounts[idx].autoAlias || store.accounts[idx].alias.hasPrefix("待登录账号") || store.accounts[idx].alias.hasPrefix("Muse 账号") {
        store.accounts[idx].alias = hint
      }
      changed = true
    }

    if store.accounts[idx].authState != "logged_out" {
      let exp = summarizeCookieExpiry(cookies)
      let expChanged: Bool = {
        switch (store.accounts[idx].cookieExpiresAtMs, exp.expiresAtMs) {
        case (nil, nil): return false
        case let (a?, b?): return abs(a - b) >= 3_600_000
        default: return true
        }
      }()
      if expChanged || store.accounts[idx].cookieSessionOnly != exp.sessionOnly {
        store.accounts[idx].cookieExpiresAtMs = exp.expiresAtMs
        store.accounts[idx].cookieSessionOnly = exp.sessionOnly
        changed = true
      }
    }
    if changed { persistAndEmit() }
    else if transientChanged { emitSnapshot() }

    if store.accounts[idx].authState == "authenticated" && store.accounts[idx].email == nil {
      scheduleSilentMetaEmailProbe(accountId: accountId, cookies: cookies)
    }
  }

  /// Syncs a cold (not in warmPool) Muse account via a short-lived off-screen hidden WKWebView
  /// sharing that account's isolated WKWebsiteDataStore + proxy, so ALL accounts show live quota/email/avatar!
  private func syncColdAccountInBackground(_ accountId: String) async {
    guard warmPool[accountId] == nil,
          let acc = store.accounts.first(where: { $0.id == accountId }),
          acc.authState != "logged_out" else { return }

    syncingAccountIds.insert(accountId)
    emitSnapshot()
    defer {
      syncingAccountIds.remove(accountId)
      emitSnapshot()
    }

    let uuid = deterministicDataStoreUUID(for: accountId)
    let ds = WKWebsiteDataStore(forIdentifier: uuid)
    if let proxyUrl = acc.proxyUrl, let proxyCfg = makeProxyConfiguration(from: proxyUrl) {
      ds.proxyConfigurations = [proxyCfg]
    } else {
      ds.proxyConfigurations = []
    }
    let cfg = WKWebViewConfiguration()
    cfg.websiteDataStore = ds
    let ucc = WKUserContentController()
    if let tz = acc.timezone, !tz.isEmpty {
      ucc.addUserScript(WKUserScript(source: MuseScripts.timezoneOverrideJs(tz), injectionTime: .atDocumentStart, forMainFrameOnly: false))
    }
    ucc.addUserScript(WKUserScript(source: MuseScripts.runtimeInitJs, injectionTime: .atDocumentStart, forMainFrameOnly: true))
    cfg.userContentController = ucc

    let tempWv = WKWebView(frame: NSRect(x: -2400, y: -2400, width: 1024, height: 768), configuration: cfg)
    tempWv.isHidden = true
    tempWv.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
    containerView.addSubview(tempWv)
    defer {
      tempWv.stopLoading()
      tempWv.removeFromSuperview()
    }

    tempWv.load(URLRequest(url: URL(string: "https://muse.ai/")!))

    // Wait for page hydration & Turbopack quota fetch (up to ~14s max, exits immediately once quotaDetail arrives)
    for attempt in 0..<10 {
      try? await Task.sleep(nanoseconds: attempt == 0 ? 2_200_000_000 : 1_300_000_000)
      if isQuitting || warmPool[accountId] != nil { break }
      let shouldForce = (attempt == 1 || attempt == 4)
      await probeAccountView(accountId, forceQuota: shouldForce, customWebView: tempWv)
      guard let cur = store.accounts.first(where: { $0.id == accountId }) else { break }
      if cur.authState == "logged_out" { break }
      if cur.quotaDetail != nil && cur.avatarUrl != nil { break }
    }
  }

  private func syncMissingColdAccounts() async {
    guard !coldSyncInflight else { return }
    coldSyncInflight = true
    defer { coldSyncInflight = false }

    let targets = store.accounts
      .filter { $0.authState != "logged_out" && warmPool[$0.id] == nil && ($0.quotaDetail == nil || $0.avatarUrl == nil || $0.email == nil) }
      .map(\.id)
    for id in targets {
      if isQuitting { break }
      await syncColdAccountInBackground(id)
      try? await Task.sleep(nanoseconds: 800_000_000)
    }
  }

  private func refreshAllAccounts(includeCold: Bool) async {
    await refreshAllCookieExpiries()
    for id in Array(warmPool.keys) {
      if isQuitting { break }
      syncingAccountIds.insert(id)
      emitSnapshot()
      await probeAccountView(id, forceQuota: true)
      syncingAccountIds.remove(id)
      emitSnapshot()
      try? await Task.sleep(nanoseconds: 600_000_000)
    }
    if includeCold && !coldSyncInflight {
      coldSyncInflight = true
      defer { coldSyncInflight = false }
      let coldAccounts = store.accounts.filter { $0.authState != "logged_out" && warmPool[$0.id] == nil }
      for acc in coldAccounts {
        if isQuitting { break }
        if !hasSameProxyWarmConflict(for: acc) && warmPool.count < MAX_WARM_VIEWS {
          syncingAccountIds.insert(acc.id)
          emitSnapshot()
          _ = try? await ensureAccountView(acc.id, foreground: false)
          try? await Task.sleep(nanoseconds: 2_200_000_000)
          if !isQuitting {
            await probeAccountView(acc.id, forceQuota: true)
          }
          syncingAccountIds.remove(acc.id)
          emitSnapshot()
        } else {
          await syncColdAccountInBackground(acc.id)
        }
        try? await Task.sleep(nanoseconds: 600_000_000)
      }
    }
  }

  private func scheduleSilentMetaEmailProbe(accountId: String, cookies: [CookieSpec]) {
    guard !metaEmailProbeInflight.contains(accountId) else { return }
    let now = nowMs()
    if let prev = metaEmailProbedAtMs[accountId], now - prev < 180_000 { return }
    let hasMetaCookies = cookies.contains { hostMatchesDomain($0.domain, "meta.com") }
    guard hasMetaCookies else { return }
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else { return }

    metaEmailProbeInflight.insert(accountId)
    metaEmailProbedAtMs[accountId] = now

    Task { @MainActor [weak self] in
      guard let self else { return }
      defer { self.metaEmailProbeInflight.remove(accountId) }

      let uuid = deterministicDataStoreUUID(for: accountId)
      let ds = self.warmPool[accountId]?.dataStore ?? WKWebsiteDataStore(forIdentifier: uuid)
      if let proxyUrl = acc.proxyUrl, let proxyCfg = makeProxyConfiguration(from: proxyUrl) {
        ds.proxyConfigurations = [proxyCfg]
      }
      let cfg = WKWebViewConfiguration()
      cfg.websiteDataStore = ds
      let tempWv = WKWebView(frame: NSRect(x: -2000, y: -2000, width: 800, height: 600), configuration: cfg)
      tempWv.isHidden = true
      tempWv.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"
      self.containerView.addSubview(tempWv)
      defer {
        tempWv.stopLoading()
        tempWv.removeFromSuperview()
      }

      tempWv.load(URLRequest(url: URL(string: "https://accountscenter.meta.com/")!))

      for attempt in 0..<15 {
        try? await Task.sleep(nanoseconds: attempt == 0 ? 1_000_000_000 : 700_000_000)
        guard let curIdx = self.store.accounts.firstIndex(where: { $0.id == accountId }),
              self.store.accounts[curIdx].email == nil else { break }
        guard let raw = (try? await tempWv.evaluateJavaScript(MuseScripts.identityProbeJs)) as? String,
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { continue }
        if (obj["loggedOut"] as? Bool) == true { break }
        if let email = obj["email"] as? String, !email.isEmpty {
          self.store.accounts[curIdx].email = email
          if self.store.accounts[curIdx].autoAlias || self.store.accounts[curIdx].alias.hasPrefix("待登录账号") || self.store.accounts[curIdx].alias.hasPrefix("Muse 账号") {
            self.store.accounts[curIdx].alias = email
            self.store.accounts[curIdx].autoAlias = true
          }
          self.persistAndEmit()
          break
        }
      }
    }
  }

  private func updateBotStatus(_ accountId: String, nextStatus: String, allowNotify: Bool) -> Bool {
    let prev = accountBotStates[accountId] ?? "idle"
    guard prev != nextStatus else { return false }
    accountBotStates[accountId] = nextStatus
    updateTrayTooltip()
    if prev == "working" && nextStatus == "idle",
       !activeMemberTurns.contains("muse:\(accountId)"),
       let alias = store.accounts.first(where: { $0.id == accountId })?.alias,
       let entry = warmPool[accountId], entry.ready {
      Task { @MainActor [weak self] in
        guard let self else { return }
        if let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String,
           let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
           let msgs = obj["messages"] as? [[String: Any]] {
          let lastAssistant = (msgs.last(where: { ($0["role"] as? String) == "assistant" })?["content"] as? String) ?? ""
          let lastUser = (msgs.last(where: { ($0["role"] as? String) == "user" })?["content"] as? String) ?? ""
          if !lastAssistant.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            self.usageTracker.recordMuseTurn(accountId: accountId, alias: alias, inputText: lastUser, outputText: lastAssistant)
            self.emitSnapshot()
          }
        }
      }
    }
    if allowNotify {
      let isBackgroundOrHidden = (accountId != activeAccountId) || !NSApp.isActive || !(window?.isVisible ?? true)
      if isBackgroundOrHidden, let alias = store.accounts.first(where: { $0.id == accountId })?.alias {
        if prev == "working" && nextStatus == "idle" {
          postDesktopNotification(title: "Muse 任务已完成", body: "「\(alias)」已完成回复，点击前往查看", accountId: accountId)
        } else if nextStatus == "needs_auth" {
          postDesktopNotification(title: "Muse 等待确认 / 批准", body: "「\(alias)」正在等待确认执行，点击前往处理", accountId: accountId)
        }
      }
    }
    return true
  }

  private func updateTrayTooltip() {
    let pendingCount = accountBotStates.values.filter { $0 == "needs_auth" }.count
    statusItem?.button?.toolTip = pendingCount > 0 ? "MuseMux · \(pendingCount) 个账号等待确认" : "MuseMux"
  }

  private func probeBackgroundBotStatus(_ accountId: String) async {
    guard let entry = warmPool[accountId], entry.ready else { return }
    guard let st = (try? await entry.webView.evaluateJavaScript(MuseScripts.lightBotStatusProbeJs)) as? String else { return }
    if updateBotStatus(accountId, nextStatus: st, allowNotify: true) {
      emitSnapshot()
    }
  }

  private func startTimers() {
    probeTimer?.invalidate()
    probeTimer = Timer.scheduledTimer(withTimeInterval: 5.0, repeats: true) { [weak self] _ in
      Task { @MainActor in
        guard let self else { return }
        if let id = self.activeAccountId, self.warmPool[id] != nil {
          await self.probeAccountView(id, forceQuota: false)
        }
        // Lightweight (<1ms, zero network) check on ALL ready background warm views so pending approvals are NEVER missed!
        for (bgId, entry) in self.warmPool where bgId != self.activeAccountId && entry.ready {
          await self.probeBackgroundBotStatus(bgId)
        }
        self.reclaimIdleBackgroundViews(forceAll: false)
      }
    }
    restartSilentSyncTimer()
    restartUpdateCheckTimer()
    restartRelayVaultTimer()
    restartAutoSyncTimer()
    restartMemoryBackupTimer()
    // Startup catch-up for overdue memory backups (runs only once a
    // passphrase is armed in memory; otherwise marks waiting state).
    Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: 15_000_000_000)
      guard let self, !self.isQuitting else { return }
      self.tickMemoryBackupScheduler()
    }
  }

  /// Milestone D: auto-sync is OFF by default. When the user turns it on,
  /// tick every 5 minutes; a tick only syncs after one successful manual
  /// sync in this session has armed the in-memory passphrase (the
  /// passphrase is never persisted). Ticks skip while a group dispatch
  /// or another incremental sync is in flight, and failures (e.g.
  /// offline) just record the status for the next tick to catch up.
  private func restartAutoSyncTimer() {
    autoSyncTimer?.invalidate()
    autoSyncTimer = nil
    guard store.settings.autoSyncEnabled else { return }
    autoSyncTimer = Timer.scheduledTimer(withTimeInterval: 300.0, repeats: true) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, !self.isQuitting else { return }
        await self.tickAutoSync()
      }
    }
  }

  private func tickAutoSync() async {
    guard store.settings.autoSyncEnabled,
          let pass = autoSyncPassphraseInMemory, pass.count >= 12,
          !store.settings.webdav.url.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
          !incrementalSyncInFlight,
          activeGroupTasks.isEmpty, busyMembers.isEmpty
    else { return }
    // Silent: status line only, no toast spam. Errors are recorded by
    // performIncrementalSync and retried on the next tick.
    _ = try? await performIncrementalSync(
      cfg: store.settings.webdav, passphrase: pass, forceReset: false)
  }

  /// Shared manual/auto incremental sync. Replaces the store with the
  /// merged result; on failure local account/group data is untouched
  /// (only the sync status line records the error).
  private func performIncrementalSync(
    cfg: WebDavConfig, passphrase pass: String, forceReset: Bool
  ) async throws -> SyncResultInfo {
    guard !incrementalSyncInFlight else { throw AppError("增量同步正在进行中，请稍候") }
    incrementalSyncInFlight = true
    defer { incrementalSyncInFlight = false }
    do {
      let (nextStore, result) = try await SyncEngine.syncViaWebDav(
        store: store, cfg: cfg, passphrase: pass,
        artifactsDir: userDataDir.appendingPathComponent("artifacts", isDirectory: true),
        forceReset: forceReset
      )
      store = nextStore
      if activeAccountId == nil || !store.accounts.contains(where: { $0.id == activeAccountId }) {
        activeAccountId = store.accounts.first?.id
      }
      if let ag = activeGroupId, !store.groupChats.contains(where: { $0.id == ag }) {
        activeGroupId = nil
      }
      // Arm auto-sync for this session only when the user opted in.
      if store.settings.autoSyncEnabled && pass.count >= 12 {
        autoSyncPassphraseInMemory = pass
      }
      if pass.count >= 12 {
        memoryBackupPassphraseInMemory = pass
      }
      notice = result.summary
      _ = persistAndEmit()
      return result
    } catch {
      store.syncState.lastStatus = "error"
      store.syncState.lastError = (error as? AppError)?.message ?? error.localizedDescription
      StorePersistence.saveAtomic(store, to: storeUrl)
      emitSnapshot()
      throw error
    }
  }

  private func restartRelayVaultTimer() {
    relayVaultTimer?.invalidate()
    relayVaultTimer = nil
    relayVaultTimer = Timer.scheduledTimer(withTimeInterval: 60.0, repeats: true) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, !self.isQuitting else { return }
        await self.tickRelayVaultAutomation()
      }
    }
  }

  private func restartUpdateCheckTimer() {
    updateCheckTimer?.invalidate()
    updateCheckTimer = nil
    guard store.settings.autoCheckUpdates else { return }
    // Hourly tick, but performUpdateCheck(silent:) reuses the 6h
    // cache, so GitHub is queried at most once per 6h; a failed
    // check retries on the next tick / launch.
    updateCheckTimer = Timer.scheduledTimer(withTimeInterval: 3600.0, repeats: true) { [weak self] _ in
      Task { @MainActor [weak self] in
        guard let self, !self.isQuitting, self.store.settings.autoCheckUpdates else { return }
        await self.performUpdateCheck(silent: true)
      }
    }
  }

  /// Picks the authenticated Muse account with the most remaining quota (base quota preferred, extra quota fallback).
  private func bestQuotaAccount(excluding excludedId: String?) -> MuseAccountRecord? {
    let candidates = store.accounts.filter { acc in
      acc.id != excludedId && acc.authState != "logged_out" && accountErrors[acc.id] == nil
    }
    guard !candidates.isEmpty else { return nil }
    func score(_ acc: MuseAccountRecord) -> (Int, Int, Int) {
      // Lower tuple is better: (tier: 0=base available, 1=extra fallback, 2=unknown/depleted, pct, extraPct)
      if let d = acc.quotaDetail {
        if d.planValue.contains("无限") { return (0, 0, 0) }
        if let p = d.planUsedPercent {
          if p < 100 { return (0, p, d.extraUsedPercent ?? 50) }
          if let e = d.extraUsedPercent, e < 100 { return (1, e, 100) }
          return (2, 100, 100)
        }
        return (0, 45, 50)
      }
      if let pct = acc.quotaPercent {
        // quotaPercent is remaining%
        let used = max(0, min(100, 100 - pct))
        return (used < 100 ? 0 : 2, used, 50)
      }
      return (1, 50, 50)
    }
    return candidates.min { a, b in score(a) < score(b) }
  }

  private func normalizeTags(_ raw: Any?) -> [String] {
    var list: [String] = []
    if let arr = raw as? [String] {
      list = arr
    } else if let str = raw as? String {
      list = str.components(separatedBy: CharacterSet(charactersIn: ",，、;；"))
    }
    var out: [String] = []
    var seen: Set<String> = []
    for item in list {
      let clean = String(item.trimmingCharacters(in: .whitespacesAndNewlines).prefix(16))
      if !clean.isEmpty && !seen.contains(clean.lowercased()) {
        seen.insert(clean.lowercased())
        out.append(clean)
        if out.count >= 6 { break }
      }
    }
    return out
  }

  private func restartSilentSyncTimer() {
    silentSyncTimer?.invalidate()
    silentSyncTimer = nil
    let mins = store.settings.silentSyncIntervalMins
    let keepPl = store.plugins.first(where: { $0.id == "builtin-quota-keepalive" })
    guard mins > 0 && (keepPl?.enabled ?? false) else { return }
    silentSyncTimer = Timer.scheduledTimer(withTimeInterval: TimeInterval(mins * 60), repeats: true) { [weak self] _ in
      Task { @MainActor in
        guard let self else { return }
        await self.refreshAllAccounts(includeCold: true)
      }
    }
  }

  // MARK: - Account Operations

  func selectAccount(_ accountId: String) async throws -> ManagerSnapshot {
    guard let acc = store.accounts.first(where: { $0.id == accountId }) else { throw AppError("账号不存在") }
    let prevActive = activeAccountId
    if splitSecondaryAccountId == accountId {
      splitSecondaryAccountId = (prevActive != nil && prevActive != accountId) ? prevActive : nil
    }
    activeAccountId = accountId
    store.lastActiveAccountId = accountId
    activeSection = "accounts"
    notice = nil

    // Instant warm-hit path: flip visibility & resume media synchronously (<50ms, zero page reload!)
    if let existing = warmPool[accountId] {
      existing.lastUsedMs = nowMs()
      releaseSameProxyPeers(for: acc)
      layoutWebViews()
      let snap = makeSnapshot()
      emitSnapshot(snap)
      StorePersistence.saveAtomic(store, to: storeUrl)
      Task { @MainActor [weak self] in
        guard let self, !self.isQuitting else { return }
        await self.probeAccountView(accountId, forceQuota: false)
      }
      return snap
    }

    // Cold miss path: spin up account view and immediately update UI, then gently prewarm peers in background
    _ = try await ensureAccountView(accountId, foreground: true)
    layoutWebViews()
    let snap = persistAndEmit()
    Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: 1_500_000_000)
      guard let self, !self.isQuitting else { return }
      await self.prewarmEligibleColdAccounts()
    }
    return snap
  }

  // MARK: - Shell WebView Navigation & Bridge Origin Guard

  private func isBundledUiUrl(_ url: URL?) -> Bool {
    guard let url, url.isFileURL,
          let uiDir = Bundle.main.resourceURL?.appendingPathComponent("ui", isDirectory: true).standardizedFileURL.resolvingSymlinksInPath() else {
      return false
    }
    let targetPath = url.standardizedFileURL.resolvingSymlinksInPath().path
    let basePath = uiDir.path.hasSuffix("/") ? uiDir.path : uiDir.path + "/"
    return targetPath.hasPrefix(basePath)
  }

  func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
    if webView === uiWebView {
      if isBundledUiUrl(navigationAction.request.url) {
        decisionHandler(.allow)
      } else {
        if let u = navigationAction.request.url, isSafeExternalHttpUrl(u) {
          NSWorkspace.shared.open(u)
        }
        decisionHandler(.cancel)
      }
      return
    }
    decisionHandler(.allow)
  }

  // MARK: - Bridge Router (WKScriptMessageHandlerWithReply)

  func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) async -> (Any?, String?) {
    guard message.webView === uiWebView,
          message.frameInfo.isMainFrame,
          isBundledUiUrl(message.frameInfo.request.url) else {
      return (nil, "拒绝非受信任来源的桥接调用")
    }
    guard let body = message.body as? [String: Any],
          let method = body["method"] as? String else {
      return (nil, "无效的桥接请求")
    }
    let args = (body["args"] as? [Any]) ?? []
    do {
      let result = try await dispatch(method: method, args: args)
      return (result, nil)
    } catch {
      return (nil, error.localizedDescription)
    }
  }

  func toJsonObj<T: Encodable>(_ value: T) throws -> Any {
    let data = try JSONEncoder().encode(value)
    return try JSONSerialization.jsonObject(with: data)
  }

  private func decodeArg<T: Decodable>(_ raw: Any?, as type: T.Type) throws -> T {
    guard let raw, !(raw is NSNull) else { throw AppError("缺少必要参数") }
    let data = try JSONSerialization.data(withJSONObject: raw)
    return try JSONDecoder().decode(type, from: data)
  }

  private func dispatch(method: String, args: [Any]) async throws -> Any {
    switch method {
    case "getSnapshot":
      return try toJsonObj(makeSnapshot())

    case "setSection":
      activeSection = (args.first as? String) ?? "accounts"
      notice = nil
      layoutWebViews()
      let snap = makeSnapshot()
      emitSnapshot(snap)
      return try toJsonObj(snap)

    case "setModalOpen":
      modalOpen = (args.first as? Bool) ?? false
      layoutWebViews()
      return true

    case "setSidebarCollapsed":
      sidebarCollapsed = (args.first as? Bool) ?? false
      layoutWebViews()
      return true

    case "reportStageLayout":
      // WKWebView layout already follows the window; nothing to reconcile.
      return true

    case "startWindowDrag":
      let ev = lastWindowMouseDown ?? uiWebView.lastMouseDownEvent ?? NSApp.currentEvent
      if let ev, (NSEvent.pressedMouseButtons & 1) != 0 {
        DispatchQueue.main.async { [weak self] in
          guard let self, (NSEvent.pressedMouseButtons & 1) != 0 else { return }
          self.window.performDrag(with: ev)
        }
      }
      return true

    case "toggleWindowZoom":
      window.performZoom(nil)
      return true

    case "setMiniMode":
      let next = (args.first as? Bool) ?? !miniMode
      if next != miniMode {
        miniMode = next
        if miniMode {
          preMiniFrame = window.frame
          window.minSize = NSSize(width: 360, height: 500)
          window.level = .floating
          let screenFrame = window.screen?.visibleFrame ?? NSScreen.main?.visibleFrame ?? NSRect(x: 0, y: 0, width: 1440, height: 900)
          let w: CGFloat = 420
          let h: CGFloat = min(680, screenFrame.height - 40)
          let x = screenFrame.maxX - w - 20
          let y = screenFrame.maxY - h - 20
          window.setFrame(NSRect(x: x, y: y, width: w, height: h), display: true, animate: true)
        } else {
          window.level = .normal
          window.minSize = NSSize(width: 980, height: 640)
          if let saved = preMiniFrame {
            window.setFrame(saved, display: true, animate: true)
          }
        }
        positionTrafficLights()
        layoutWebViews()
      }
      return ["mini": miniMode]

    case "setSplitView":
      let rawId = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let rawRatio = (args.count > 1 ? (args[1] as? NSNumber)?.doubleValue : nil) ?? -1
      if rawRatio > 0 {
        splitRatio = CGFloat(max(0.28, min(0.72, rawRatio)))
      }
      if rawId.isEmpty {
        splitSecondaryAccountId = nil
      } else if store.accounts.contains(where: { $0.id == rawId }), rawId != activeAccountId {
        splitSecondaryAccountId = rawId
        _ = try? await ensureAccountView(rawId, foreground: true)
      }
      layoutWebViews()
      return [
        "secondaryAccountId": splitSecondaryAccountId as Any,
        "ratio": Double(splitRatio),
      ]

    case "setActiveMuseZoom":
      let delta = (args.first as? NSNumber)?.doubleValue ?? 0
      guard let id = activeAccountId, let entry = warmPool[id] else {
        return ["zoomPercent": 100]
      }
      let nextZoom: CGFloat = delta == 0 ? 1.0 : max(0.6, min(1.8, entry.webView.pageZoom + CGFloat(delta)))
      entry.webView.pageZoom = nextZoom
      return ["zoomPercent": Int(round(nextZoom * 100))]

    case "freeBackgroundMemory":
      let freed = reclaimIdleBackgroundViews(forceAll: true)
      return ["freed": freed, "warmCount": warmPool.count]

    case "scanScheduledTasks":
      var results: [[String: Any]] = []
      var retryAccounts: [(MuseAccountRecord, WKWebView)] = []
      var seenAccounts: Set<String> = []
      for acc in store.accounts {
        guard let entry = warmPool[acc.id], (entry.ready || acc.id == activeAccountId) else { continue }
        let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.scanScheduledTasksJs)) as? String ?? "{}"
        let obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) as? [String: Any]
        let list = (obj?["tasks"] as? [[String: Any]]) ?? []
        let hasRefreshable = (obj?["hasRefreshableActions"] as? Bool) ?? false
        if list.isEmpty && hasRefreshable {
          retryAccounts.append((acc, entry.webView))
          continue
        }
        seenAccounts.insert(acc.id)
        for (idx, item) in list.enumerated() {
          results.append([
            "id": "\(acc.id)_\(idx)",
            "accountId": acc.id,
            "accountAlias": acc.alias,
            "title": (item["title"] as? String) ?? "",
            "schedule": (item["schedule"] as? String) ?? "",
            "status": (item["status"] as? String) ?? "",
            "nextRun": (item["nextRun"] as? String) ?? "",
            "source": (item["source"] as? String) ?? "dom",
          ])
        }
      }
      if !retryAccounts.isEmpty {
        try? await Task.sleep(nanoseconds: 650_000_000)
        for (acc, webView) in retryAccounts where !seenAccounts.contains(acc.id) {
          let raw = (try? await webView.evaluateJavaScript(MuseScripts.scanScheduledTasksRetryJs)) as? String ?? "{}"
          guard let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                let list = obj["tasks"] as? [[String: Any]] else { continue }
          for (idx, item) in list.enumerated() {
            results.append([
              "id": "\(acc.id)_\(idx)",
              "accountId": acc.id,
              "accountAlias": acc.alias,
              "title": (item["title"] as? String) ?? "",
              "schedule": (item["schedule"] as? String) ?? "",
              "status": (item["status"] as? String) ?? "",
              "nextRun": (item["nextRun"] as? String) ?? "",
              "source": (item["source"] as? String) ?? "action",
            ])
          }
        }
      }
      return results

    case "createAccount":
      let p = (args.first as? [String: Any]) ?? [:]
      let proxy = try normalizeAccountProxy(p["proxyUrl"] as? String)
      let tz = ((p["timezone"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let cookieText = ((p["cookieText"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let cookies = cookieText.isEmpty ? [] : try parseCookieInput(cookieText)
      let emailHint = cookies.isEmpty ? nil : extractEmailHintFromCookies(cookies)
      let id = UUID().uuidString.lowercased()
      let rawAlias = ((p["alias"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let autoAlias = rawAlias.isEmpty
      let alias = !rawAlias.isEmpty ? rawAlias : (emailHint ?? (cookies.isEmpty ? "待登录账号 \(store.accounts.count + 1)" : "Muse 账号 \(store.accounts.count + 1)"))
      let exp = cookies.isEmpty ? CookieExpirySummary(expiresAtMs: nil, sessionOnly: false) : summarizeCookieExpiry(cookies)
      let tags = normalizeTags(p["tags"])
      let pinned = (p["pinned"] as? Bool) ?? false
      let rec = MuseAccountRecord(
        id: id, alias: alias, email: emailHint, displayName: nil,
        note: String(((p["note"] as? String) ?? "").prefix(120)),
        createdAtMs: nowMs(), autoAlias: autoAlias, proxyUrl: proxy,
        timezone: tz.isEmpty ? nil : tz, avatarUrl: nil, quotaText: nil, quotaPercent: nil, quotaDetail: nil,
        authState: cookies.isEmpty ? "unknown" : "authenticated",
        cookieExpiresAtMs: exp.expiresAtMs, cookieSessionOnly: exp.sessionOnly, lastSyncedAtMs: nil,
        pinned: pinned, tags: tags
      )
      store.accounts.append(rec)
      activeAccountId = id
      store.lastActiveAccountId = id
      activeSection = "accounts"
      notice = cookies.isEmpty ? "已创建「\(alias)」，请在右侧完成登录" : "已创建「\(alias)」并导入 \(cookies.count) 条 Cookie"
      let snap = persistAndEmit()
      _ = try await ensureAccountView(id, foreground: true, initialCookies: cookies.isEmpty ? nil : cookies, clearBeforeImport: false)
      if !cookies.isEmpty && emailHint == nil {
        scheduleSilentMetaEmailProbe(accountId: id, cookies: cookies)
      }
      layoutWebViews()
      return try toJsonObj(snap)

    case "selectAccount":
      guard let id = args.first as? String else { throw AppError("缺少账号 ID") }
      return try toJsonObj(try await selectAccount(id))

    case "updateAccount":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let id = p["accountId"] as? String,
            let idx = store.accounts.firstIndex(where: { $0.id == id }) else { throw AppError("账号不存在") }
      var needsRecreate = false
      if let a = (p["alias"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !a.isEmpty {
        let nextAlias = String(a.prefix(48))
        if nextAlias != store.accounts[idx].alias && !nextAlias.hasPrefix("待登录账号") {
          store.accounts[idx].alias = nextAlias
          store.accounts[idx].autoAlias = false
        }
      }
      if let n = p["note"] as? String { store.accounts[idx].note = String(n.prefix(120)) }
      if p.keys.contains("email") {
        let rawEmail = ((p["email"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if rawEmail.isEmpty {
          store.accounts[idx].email = nil
          store.accounts[idx].emailLocked = false
          metaEmailProbedAtMs.removeValue(forKey: id)
        } else if rawEmail != store.accounts[idx].email {
          store.accounts[idx].email = String(rawEmail.prefix(120))
          store.accounts[idx].emailLocked = true
        }
      }
      if p.keys.contains("tags") { store.accounts[idx].tags = normalizeTags(p["tags"]) }
      if let pin = p["pinned"] as? Bool { store.accounts[idx].pinned = pin }
      if let pe = p["protocolEnabled"] as? Bool { store.accounts[idx].protocolEnabled = pe }
      if p.keys.contains("proxyUrl") {
        let np = try normalizeAccountProxy(p["proxyUrl"] as? String)
        if store.accounts[idx].proxyUrl != np { store.accounts[idx].proxyUrl = np; needsRecreate = true }
      }
      if p.keys.contains("timezone") {
        let ntz = ((p["timezone"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanTz = ntz.isEmpty ? nil : ntz
        if store.accounts[idx].timezone != cleanTz { store.accounts[idx].timezone = cleanTz; needsRecreate = true }
      }
      var importedCookies: [CookieSpec]? = nil
      if let ck = (p["cookieText"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !ck.isEmpty {
        let parsed = try parseCookieInput(ck)
        importedCookies = parsed
        let eh = extractEmailHintFromCookies(parsed)
        store.accounts[idx].email = eh
        store.accounts[idx].displayName = nil
        store.accounts[idx].avatarUrl = nil
        store.accounts[idx].quotaText = nil
        store.accounts[idx].quotaPercent = nil
        store.accounts[idx].quotaDetail = nil
        if store.accounts[idx].autoAlias || store.accounts[idx].alias.hasPrefix("待登录账号") {
          let fallback = store.accounts[idx].alias.replacingOccurrences(of: "待登录账号", with: "Muse 账号")
          store.accounts[idx].alias = eh ?? fallback
          store.accounts[idx].autoAlias = true
        }
        let exp = summarizeCookieExpiry(parsed)
        store.accounts[idx].cookieExpiresAtMs = exp.expiresAtMs
        store.accounts[idx].cookieSessionOnly = exp.sessionOnly
        store.accounts[idx].authState = "authenticated"
        accountErrors.removeValue(forKey: id)
        notice = "已清空旧会话并为「\(store.accounts[idx].alias)」导入 \(parsed.count) 条 Cookie"
        needsRecreate = true
      }
      if let importedCookies {
        metaEmailProbedAtMs.removeValue(forKey: id)
        _ = try await ensureAccountView(id, foreground: activeAccountId == id, initialCookies: importedCookies, clearBeforeImport: true)
        if store.accounts[idx].email == nil {
          scheduleSilentMetaEmailProbe(accountId: id, cookies: importedCookies)
        }
      } else if needsRecreate, let old = warmPool.removeValue(forKey: id) {
        old.webView.removeFromSuperview()
        if activeAccountId == id || splitSecondaryAccountId == id {
          _ = try await ensureAccountView(id, foreground: true)
        }
      }
      return try toJsonObj(persistAndEmit())

    case "deleteAccount":
      guard let id = args.first as? String,
            let idx = store.accounts.firstIndex(where: { $0.id == id }) else { throw AppError("账号不存在") }
      let removed = store.accounts.remove(at: idx)
      if let entry = warmPool.removeValue(forKey: id) { entry.webView.removeFromSuperview() }
      if let mv = mobileMirrorPool.removeValue(forKey: id) { mv.webView.stopLoading(); mv.webView.removeFromSuperview() }
      let uuid = deterministicDataStoreUUID(for: id)
      try? await WKWebsiteDataStore.remove(forIdentifier: uuid)
      accountErrors.removeValue(forKey: id)
      let key = MemberKey(kind: "muse", id: id)
      for i in store.groupChats.indices {
        store.groupChats[i].members.removeAll { $0 == key }
        store.groupChats[i].memberRoles.removeAll { $0.member == key }
        store.groupChats[i].threadBindings.removeAll { $0.member == key }
      }
      store.settings.relayVault.relayChainAccountIds.removeAll { $0 == id }
      store.settings.relayVault.peerRules.removeAll { $0.readerAccountId == id || $0.sourceAccountId == id }
      store.settings.relayVault.accountProfiles.removeAll { $0.accountId == id }
      relayVaultCooldowns.removeValue(forKey: id)
      relayVaultLatchedAccounts.remove(id)
      if splitSecondaryAccountId == id {
        splitSecondaryAccountId = nil
      }
      if activeAccountId == id {
        activeAccountId = store.accounts.first?.id
        store.lastActiveAccountId = activeAccountId
        if let nextId = activeAccountId { _ = try? await ensureAccountView(nextId, foreground: true) }
      }
      notice = "已删除账号「\(removed.alias)」"
      layoutWebViews()
      return try toJsonObj(persistAndEmit())

    case "clearAccountSession":
      guard let id = args.first as? String,
            let idx = store.accounts.firstIndex(where: { $0.id == id }) else { throw AppError("账号不存在") }
      let uuid = deterministicDataStoreUUID(for: id)
      let ds = warmPool[id]?.dataStore ?? WKWebsiteDataStore(forIdentifier: uuid)
      await ds.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
      store.accounts[idx].authState = "logged_out"
      store.accounts[idx].email = nil
      store.accounts[idx].emailLocked = false
      store.accounts[idx].displayName = nil
      store.accounts[idx].avatarUrl = nil
      store.accounts[idx].quotaText = nil
      store.accounts[idx].quotaPercent = nil
      store.accounts[idx].quotaDetail = nil
      store.accounts[idx].cookieExpiresAtMs = nil
      store.accounts[idx].cookieSessionOnly = false
      accountErrors.removeValue(forKey: id)
      warmPool[id]?.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
      if let mv = mobileMirrorPool.removeValue(forKey: id) { mv.webView.stopLoading(); mv.webView.removeFromSuperview() }
      notice = "已清理「\(store.accounts[idx].alias)」会话数据，请重新登录"
      return try toJsonObj(persistAndEmit())

    case "reorderAccounts":
      let orderedIds = (args.first as? [String]) ?? []
      guard !orderedIds.isEmpty else { return try toJsonObj(makeSnapshot()) }
      var byId: [String: MuseAccountRecord] = [:]
      for acc in store.accounts { byId[acc.id] = acc }
      var next: [MuseAccountRecord] = []
      var seen: Set<String> = []
      for id in orderedIds {
        if let acc = byId[id], !seen.contains(id) {
          next.append(acc)
          seen.insert(id)
        }
      }
      for acc in store.accounts where !seen.contains(acc.id) {
        next.append(acc)
      }
      store.accounts = next
      return try toJsonObj(persistAndEmit())

    case "refreshAccountQuota":
      if let id = args.first as? String, !id.isEmpty {
        syncingAccountIds.insert(id)
        emitSnapshot()
        _ = try await ensureAccountView(id, foreground: id == activeAccountId)
        await probeAccountView(id, forceQuota: true)
        syncingAccountIds.remove(id)
        notice = "已同步当前账号额度、头像与状态"
        return try toJsonObj(persistAndEmit())
      } else {
        notice = "正在逐个同步所有账号的额度、邮箱与状态…"
        let snap = makeSnapshot()
        emitSnapshot(snap)
        Task { @MainActor [weak self] in
          guard let self else { return }
          await self.refreshAllAccounts(includeCold: true)
          self.notice = "已完成全部 \(self.store.accounts.count) 个账号的额度与状态同步"
          self.persistAndEmit()
        }
        return try toJsonObj(snap)
      }

    case "copyAccountCookies":
      guard let id = args.first as? String else { throw AppError("缺少账号 ID") }
      let fmt = (args.count > 1 ? args[1] as? String : nil) ?? "netscape"
      let cookies = await readCookies(fromAccountId: id)
      guard !cookies.isEmpty else { throw AppError("该账号隔离容器内暂无 Muse/Meta Cookie") }
      let text: String
      if fmt == "json" {
        let enc = JSONEncoder(); enc.outputFormatting = [.prettyPrinted]
        text = String(data: try enc.encode(cookies), encoding: .utf8) ?? "[]"
      } else if fmt == "header" {
        text = formatCookiesAsHeader(cookies)
      } else {
        text = formatCookiesAsNetscape(cookies)
      }
      NSPasteboard.general.clearContents()
      NSPasteboard.general.setString(text, forType: .string)
      notice = "已复制 \(cookies.count) 条 Cookie（\(fmt.uppercased())）"
      emitSnapshot()
      return ["count": cookies.count, "format": fmt]

    case "testProxy":
      let res = try await testAccountProxy(args.first as? String)
      return try toJsonObj(res)

    case "togglePinAccount":
      guard let id = args.first as? String,
            let idx = store.accounts.firstIndex(where: { $0.id == id }) else { throw AppError("账号不存在") }
      store.accounts[idx].pinned.toggle()
      notice = store.accounts[idx].pinned ? "已置顶账号「\(store.accounts[idx].alias)」" : "已取消置顶「\(store.accounts[idx].alias)」"
      return try toJsonObj(persistAndEmit())

    case "reloadActiveMuse":
      if let id = activeAccountId { warmPool[id]?.webView.reloadFromOrigin() }
      return true

    case "navigateActiveMuse":
      let action = (args.first as? String) ?? "home"
      guard let id = activeAccountId, let wv = warmPool[id]?.webView else { return false }
      if action == "back" {
        if wv.canGoBack { wv.goBack() }
      } else if action == "forward" {
        if wv.canGoForward { wv.goForward() }
      } else {
        wv.load(URLRequest(url: URL(string: "https://muse.ai/")!))
      }
      return true

    case "copyActiveMuseUrl":
      guard let id = activeAccountId, let wv = warmPool[id]?.webView else { throw AppError("请先选中一个 Muse 账号") }
      let url = wv.url?.absoluteString ?? "https://muse.ai/"
      NSPasteboard.general.clearContents()
      NSPasteboard.general.setString(url, forType: .string)
      notice = "已复制当前 Muse 页面链接"
      emitSnapshot()
      return ["url": url]

    case "switchToBestQuotaAccount":
      guard let best = bestQuotaAccount(excluding: activeAccountId) else {
        throw AppError("暂无其他可用的已登录账号")
      }
      _ = try await selectAccount(best.id)
      notice = "已切换至额度最充裕的「\(best.alias)」"
      return try toJsonObj(persistAndEmit())

    case "continueConversationOnBestAccount":
      guard let curId = activeAccountId, let curEntry = warmPool[curId] else {
        throw AppError("请先打开正在聊天的 Muse 账号")
      }
      guard let best = bestQuotaAccount(excluding: curId) else {
        throw AppError("暂无其他可用的已登录账号可接力续聊")
      }
      var raw = (try? await curEntry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
      var obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      var msgs = (obj["messages"] as? [[String: Any]]) ?? []
      if msgs.isEmpty {
        raw = (try? await curEntry.webView.evaluateJavaScript(MuseScripts.exportConversationJs)) as? String ?? "{}"
        obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        msgs = (obj["messages"] as? [[String: Any]]) ?? []
      }
      guard !msgs.isEmpty else {
        throw AppError("当前页面未提取到对话记录，请先在对话页使用续聊")
      }
      let recent = msgs.suffix(8)
      var chunks: [String] = []
      for m in recent {
        let role = ((m["role"] as? String) ?? "message").uppercased()
        let content = ((m["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if content.isEmpty { continue }
        chunks.append("[\(role)]: \(String(content.prefix(900)))")
      }
      let joined = String(chunks.joined(separator: "\n\n").prefix(3600))
      let handoff = """
      以下是我在上一个会话中正在进行的上下文，请直接承接并继续协助（无需重复总结背景）：

      \(joined)

      ---
      请确认已了解以上背景，接下来我继续提问：
      """
      NSPasteboard.general.clearContents()
      NSPasteboard.general.setString(handoff, forType: .string)

      _ = try await selectAccount(best.id)
      if let targetEntry = warmPool[best.id] {
        for _ in 0..<24 where !targetEntry.ready {
          try? await Task.sleep(nanoseconds: 250_000_000)
        }
        try? await Task.sleep(nanoseconds: 350_000_000)
        let injectJs = MuseScripts.buildInjectComposerJs(text: handoff, autoSubmit: false)
        for _ in 0..<8 {
          if let resRaw = (try? await targetEntry.webView.evaluateJavaScript(injectJs)) as? String,
             let resObj = (try? JSONSerialization.jsonObject(with: Data(resRaw.utf8)) as? [String: Any]),
             (resObj["ok"] as? Bool) == true {
            break
          }
          try? await Task.sleep(nanoseconds: 350_000_000)
        }
      }
      notice = "已切至「\(best.alias)」并将最近对话上下文填入输入框（同时已备份到剪贴板）"
      return try toJsonObj(persistAndEmit())

    case "upsertQuickPrompt":
      let p = (args.first as? [String: Any]) ?? [:]
      let label = ((p["label"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let content = ((p["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !label.isEmpty, !content.isEmpty else { throw AppError("指令名称与内容不能为空") }
      if let eid = p["id"] as? String, !eid.isEmpty, let idx = store.quickPrompts.firstIndex(where: { $0.id == eid }) {
        store.quickPrompts[idx].label = String(label.prefix(20))
        store.quickPrompts[idx].content = String(content.prefix(2000))
      } else {
        store.quickPrompts.append(QuickPromptRecord(id: "qp-\(UUID().uuidString.prefix(8).lowercased())", label: String(label.prefix(20)), content: String(content.prefix(2000))))
      }
      notice = "已保存常用指令「\(label)」"
      return try toJsonObj(persistAndEmit())

    case "deleteQuickPrompt":
      guard let id = args.first as? String else { throw AppError("缺少指令 ID") }
      store.quickPrompts.removeAll { $0.id == id }
      notice = "已删除常用指令"
      return try toJsonObj(persistAndEmit())

    case "openMetaAccountCenter":
      guard let id = args.first as? String else { throw AppError("缺少账号 ID") }
      if let idx = store.accounts.firstIndex(where: { $0.id == id }) {
        store.accounts[idx].emailLocked = false
      }
      activeAccountId = id
      activeSection = "accounts"
      let entry = try await ensureAccountView(id, foreground: true)
      entry.webView.load(URLRequest(url: URL(string: "https://accountscenter.meta.com/")!))
      layoutWebViews()
      notice = "已打开 Meta 账户中心（将自动同步真实登录邮箱）"
      return try toJsonObj(persistAndEmit())

    case "openMuseSpaces":
      guard let id = args.first as? String else { throw AppError("缺少账号 ID") }
      activeAccountId = id
      activeSection = "accounts"
      let entry = try await ensureAccountView(id, foreground: true)
      entry.webView.load(URLRequest(url: URL(string: "https://muse.ai/spaces")!))
      layoutWebViews()
      return try toJsonObj(persistAndEmit())

    case "openExternalUrl":
      if let s = args.first as? String, let u = URL(string: s), isSafeExternalHttpUrl(u) {
        NSWorkspace.shared.open(u)
      }
      return true

    case "revealDownload":
      let p = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      if !p.isEmpty && FileManager.default.fileExists(atPath: p) {
        NSWorkspace.shared.activateFileViewerSelecting([URL(fileURLWithPath: p)])
      } else {
        let dlDir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first
          ?? FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Downloads", isDirectory: true)
        NSWorkspace.shared.open(dlDir)
      }
      return true

    case "cancelDownload":
      guard let id = args.first as? String else { return try toJsonObj(makeSnapshot()) }
      if let idx = downloadItems.firstIndex(where: { $0.id == id }) {
        downloadItems[idx].status = "canceled"
        downloadItems[idx].updatedAtMs = nowMs()
      }
      if let dl = liveDownloads.removeValue(forKey: id) {
        _ = await dl.cancel()
      }
      if liveDownloads.isEmpty {
        downloadProgressTimer?.invalidate()
        downloadProgressTimer = nil
      }
      return try toJsonObj(makeSnapshot())

    case "clearFinishedDownloads":
      downloadItems.removeAll { $0.status != "downloading" }
      return try toJsonObj(makeSnapshot())

    case "updateRelayConfig":
      let p = (args.first as? [String: Any]) ?? [:]
      if let allow = p["allowRemoteApproval"] as? Bool {
        store.settings.relay.allowRemoteApproval = allow
        // Flag-only patch: persist without applyConfig so the bound
        // session is not dropped by toggling approval permission.
        if p.count == 1 {
          notice = allow
            ? "已允许已绑定手机审批确认卡（决定留痕，绝不自动批准）"
            : "已关闭手机远程审批，确认卡只能在本机处理"
          return try toJsonObj(persistAndEmit())
        }
      }
      if let en = p["enabled"] as? Bool { store.settings.relay.enabled = en }
      if let port = p["port"] as? Int, port >= 1024 && port <= 65535 { store.settings.relay.port = port }
      if let rUrl = p["relayUrl"] as? String {
        let trimmed = rUrl.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty {
          store.settings.relay.relayUrl = ""
        } else if let norm = RelayService.normalizeRelayBaseUrl(trimmed) {
          store.settings.relay.relayUrl = norm.wsBase
        } else {
          store.settings.relay.relayUrl = trimmed
        }
      }
      if let mBase = p["mobileBaseUrl"] as? String {
        let trimmed = mBase.trimmingCharacters(in: .whitespacesAndNewlines)
        store.settings.relay.mobileBaseUrl = trimmed
      }
      // Manually enabling with no relay URL configured uses the default
      // custom-domain relay; an explicit empty relayUrl in the patch
      // (user cleared the field) is respected.
      if store.settings.relay.enabled,
         store.settings.relay.relayUrl.isEmpty,
         p["relayUrl"] == nil {
        store.settings.relay.relayUrl = defaultRelayUrl
      }
      relayService?.applyConfig(store.settings.relay)
      notice = store.settings.relay.enabled ? "已开启手机互联（Muse Relay）" : "已关闭手机互联"
      return try toJsonObj(persistAndEmit())

    case "testRelayEndpoint":
      let rawUrl = ((args.first as? String) ?? store.settings.relay.relayUrl).trimmingCharacters(in: .whitespacesAndNewlines)
      return await RelayService.testRelayEndpoint(rawUrl: rawUrl)

    case "resetRelaySecrets":
      store.settings.relay.token = generateRandomHex(16)
      store.settings.relay.roomId = generateRandomHex(16)
      store.settings.relay.e2eeKey = generateRelayE2EEKey()
      // Bound devices are tied to the old room + host identity: drop the
      // registry and identity so every phone must re-pair from scratch.
      store.settings.relay.devices = []
      store.settings.relay.pendingRelayRevokes = []
      store.settings.relay.dispatchDedupe = []
      relayService?.resetBoundIdentity()
      relayService?.applyConfig(store.settings.relay)
      notice = "已重置配对密钥，旧二维码与已绑定设备均已作废，需重新配对"
      return try toJsonObj(persistAndEmit())

    case "startRelayPairing":
      if let err = relayService?.startAndroidPairing() {
        throw AppError(err)
      }
      if let svc = relayService { relayState = svc.currentState() }
      return try toJsonObj(makeSnapshot())

    case "cancelRelayPairing":
      relayService?.cancelAndroidPairing()
      if let svc = relayService { relayState = svc.currentState() }
      return try toJsonObj(makeSnapshot())

    case "confirmRelayPairing":
      if let err = relayService?.confirmPendingPairing() {
        throw AppError(err)
      }
      if let svc = relayService { relayState = svc.currentState() }
      return try toJsonObj(makeSnapshot())

    case "rejectRelayPairing":
      if let err = relayService?.rejectPendingPairing() {
        throw AppError(err)
      }
      if let svc = relayService { relayState = svc.currentState() }
      return try toJsonObj(makeSnapshot())

    case "revokeRelayDevice":
      let deviceId = ((args.first as? String) ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
      guard !deviceId.isEmpty else { throw AppError("缺少设备 ID") }
      let deviceName = store.settings.relay.devices
        .first(where: { $0.deviceId == deviceId })?.deviceName ?? "设备"
      store.settings.relay.devices.removeAll { $0.deviceId == deviceId }
      let sent = relayService?.revokeBoundDevice(deviceId) ?? false
      if !sent, !store.settings.relay.pendingRelayRevokes.contains(deviceId) {
        // Relay offline: queue the revoke for the next host connection.
        // Local registry is already gone, so the device cannot handshake
        // here even while its relay allow record still exists.
        store.settings.relay.pendingRelayRevokes.append(deviceId)
      }
      if let svc = relayService { relayState = svc.currentState() }
      notice = "已撤销设备「\(deviceName)」的远程派活权限"
      return try toJsonObj(persistAndEmit())

    case "createLoginSyncOffer":
      // Renderer has already shown the per-account tick list + risk
      // confirmation; this is the explicit Mac-side confirmation.
      // Default is OFF: nothing is ever offered automatically.
      let p = (args.first as? [String: Any]) ?? [:]
      let deviceId = ((p["deviceId"] as? String) ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
      let accountIds = (p["accountIds"] as? [String] ?? [])
        .map { $0.trimmingCharacters(in: .whitespaces) }
        .filter { !$0.isEmpty }
      try createLoginSyncOffer(deviceId: deviceId, accountIds: accountIds)
      return try toJsonObj(persistAndEmit())

    case "cancelLoginSyncOffer":
      pendingLoginSyncOffer = nil
      notice = "已取消待接收的登录态同步"
      return try toJsonObj(makeSnapshot())

    case "requestPhoneLogout":
      // {deviceId, accountId} for one, {deviceId, all:true} for all
      // synced accounts on that device. Only accounts present in the
      // synced registry can be targeted (never-synced = rejected).
      let p = (args.first as? [String: Any]) ?? [:]
      let deviceId = ((p["deviceId"] as? String) ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
      if (p["all"] as? Bool) == true {
        let n = try requestPhoneLogoutAll(deviceId: deviceId)
        notice = n > 0
          ? "已下发 \(n) 个手机登出指令（手机上线后执行并回报）"
          : "该设备没有可登出的已同步账号"
      } else {
        let accountId = ((p["accountId"] as? String) ?? "")
          .trimmingCharacters(in: .whitespacesAndNewlines)
        try requestPhoneLogout(deviceId: deviceId, accountId: accountId)
        notice = "已下发手机登出指令（手机上线后执行并回报；不影响 Mac 登录）"
      }
      return try toJsonObj(persistAndEmit())

    case "saveRelayVaultConfig":
      guard let raw = args.first else { throw AppError("缺少共享接力库配置") }
      let data = try JSONSerialization.data(withJSONObject: raw)
      var decoded = try JSONDecoder().decode(RelayVaultConfig.self, from: data)
      let prev = store.settings.relayVault
      let prevTargetKey = relayVaultStorageKey(prev)
      let nextTargetKey = relayVaultStorageKey(decoded)
      decoded.lastDailyBackupDate = (prevTargetKey == nextTargetKey) ? prev.lastDailyBackupDate : ""
      let prevBackupMap = Dictionary(
        prev.accountProfiles.compactMap { p -> (String, Int64)? in
          guard let ts = p.lastBackupAtMs else { return nil }
          return (p.accountId, ts)
        },
        uniquingKeysWith: { max($0, $1) }
      )
      for i in decoded.accountProfiles.indices {
        let aid = decoded.accountProfiles[i].accountId
        if let prevTs = prevBackupMap[aid] {
          let curTs = decoded.accountProfiles[i].lastBackupAtMs ?? 0
          decoded.accountProfiles[i].lastBackupAtMs = max(prevTs, curTs)
        }
      }
      if prevTargetKey != nextTargetKey || prev.relayThresholdRemainingPct != decoded.relayThresholdRemainingPct {
        relayVaultLatchedAccounts.removeAll()
      }
      store.settings.relayVault = decoded
      notice = decoded.enabled ? "已保存共享记忆库与自动接力配置" : "已保存共享记忆库配置（当前未启用自动任务）"
      return try toJsonObj(persistAndEmit())

    case "pickRelayVaultFolder":
      let panel = NSOpenPanel()
      panel.canChooseFiles = false
      panel.canChooseDirectories = true
      panel.canCreateDirectories = true
      panel.allowsMultipleSelection = false
      panel.prompt = "选择共享目录"
      if panel.runModal() == .OK, let url = panel.url {
        _ = try RelayVaultService.resolveSafeLocalVaultRoot(url.path, createIfMissing: false)
        return ["path": url.path]
      }
      return ["path": NSNull()]

    case "backupRelayVaultNow":
      guard !relayVaultInFlight else { throw AppError("共享接力库正忙，请稍后再试") }
      relayVaultInFlight = true
      defer { relayVaultInFlight = false }
      let targetAccId = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let res = try await runRelayVaultBackup(onlyAccountId: targetAccId.isEmpty ? nil : targetAccId)
      return [
        "snapshot": try toJsonObj(persistAndEmit()),
        "backedUpCount": res.count,
        "targetLabel": res.targetLabel,
        "message": res.message,
      ]

    case "readPeerVaultAndInject":
      let ruleId = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let autoSub = (args.count > 1 ? args[1] as? Bool : nil) ?? false
      guard let rule = store.settings.relayVault.peerRules.first(where: { $0.id == ruleId }) else {
        throw AppError("未找到对应的账号互读规则")
      }
      guard let reader = store.accounts.first(where: { $0.id == rule.readerAccountId }),
            let source = store.accounts.first(where: { $0.id == rule.sourceAccountId }) else {
        throw AppError("互读规则中的账号已不存在，请先更新规则")
      }
      let slug = RelayVaultService.sanitizeVaultSlug(alias: source.alias, accountId: source.id)
      let docs = try await RelayVaultService.readAccountDocuments(
        slug: slug,
        cfg: store.settings.relayVault,
        webdav: store.settings.webdav
      )
      guard docs.soul != nil || docs.skills != nil || docs.agents != nil || docs.tasks != nil else {
        throw AppError("共享库中尚未找到「\(source.alias)」的备份档案，请先执行一次立即备份")
      }
      let prompt = RelayVaultService.buildPeerSharePrompt(
        sourceAlias: source.alias,
        rule: rule,
        soulMd: docs.soul,
        skillsMd: docs.skills,
        agentsMd: docs.agents,
        tasksMd: docs.tasks
      )
      activeAccountId = reader.id
      store.lastActiveAccountId = reader.id
      activeSection = "accounts"
      _ = try await ensureAccountView(reader.id, foreground: true)
      layoutWebViews()
      let ok = await injectTextWithWait(accountId: reader.id, foreground: true, text: prompt, autoSubmit: autoSub, maxWaitMs: 12_000)
      let msg = ok
        ? "已将「\(source.alias)」共享记忆注入「\(reader.alias)」\(autoSub ? "并自动发送" : "输入框")"
        : "已切换到「\(reader.alias)」，但等待页面就绪超时，请确认已登录后重试"
      relayVaultStatus.lastMessage = msg
      notice = msg
      return [
        "snapshot": try toJsonObj(persistAndEmit()),
        "injected": ok,
        "message": msg,
      ]

    case "triggerEmergencyRelay":
      guard !relayVaultInFlight else { throw AppError("共享接力库正忙，请稍后再试") }
      relayVaultInFlight = true
      defer { relayVaultInFlight = false }
      let sourceId = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let explicitTarget = (args.count > 1 ? (args[1] as? String) : nil)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      let reason = (args.count > 2 ? (args[2] as? String) : nil)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? "手动触发任务接力"
      let res = try await runEmergencyHandoff(
        sourceAccountId: sourceId,
        explicitTargetId: explicitTarget.isEmpty ? nil : explicitTarget,
        reason: reason.isEmpty ? "手动触发任务接力" : reason
      )
      return [
        "snapshot": try toJsonObj(persistAndEmit()),
        "dispatched": res.dispatched,
        "targetAlias": res.targetAlias ?? NSNull(),
        "fileName": res.fileName ?? NSNull(),
        "message": res.message,
      ]

    case "scanEmergencyHandoffNow":
      guard !relayVaultInFlight else { throw AppError("共享接力库正忙，请稍后再试") }
      relayVaultInFlight = true
      defer { relayVaultInFlight = false }
      let autoDispatch = (args.first as? Bool) ?? true
      let res = try await runEmergencyScan(autoDispatch: autoDispatch)
      return [
        "snapshot": try toJsonObj(persistAndEmit()),
        "pendingCount": res.pendingCount,
        "dispatchedCount": res.dispatchedCount,
        "status": try toJsonObj(relayVaultStatus),
        "message": res.message,
      ]

    case "injectTextToActiveMuse":
      guard let id = activeAccountId else { return ["ok": false, "error": "未选中 Muse 账号"] }
      let text = (args.first as? String) ?? ""
      let autoSub = (args.count > 1 ? args[1] as? Bool : nil) ?? false
      let entry = try await ensureAccountView(id, foreground: true)
      let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildInjectComposerJs(text: text, autoSubmit: autoSub))) as? String ?? "{\"ok\":false,\"error\":\"注入失败\"}"
      if autoSub, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
         let acc = store.accounts.first(where: { $0.id == id }) {
        usageTracker.recordMuseTurn(accountId: id, alias: acc.alias, inputText: text, outputText: "")
      }
      return (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) ?? ["ok": false]

    case "injectTextToAccount":
      let id = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !id.isEmpty, store.accounts.contains(where: { $0.id == id }) else {
        return ["ok": false, "error": "账号不存在"]
      }
      let text = (args.count > 1 ? args[1] as? String : nil) ?? ""
      let autoSub = (args.count > 2 ? args[2] as? Bool : nil) ?? false
      let isFg = id == activeAccountId || id == splitSecondaryAccountId
      let entry = try await ensureAccountView(id, foreground: isFg)
      let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildInjectComposerJs(text: text, autoSubmit: autoSub))) as? String ?? "{\"ok\":false,\"error\":\"注入失败\"}"
      if autoSub, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
         let acc = store.accounts.first(where: { $0.id == id }) {
        usageTracker.recordMuseTurn(accountId: id, alias: acc.alias, inputText: text, outputText: "")
      }
      return (try? JSONSerialization.jsonObject(with: Data(raw.utf8))) ?? ["ok": false]

    case "readActiveMuseLatestReply":
      guard let id = activeAccountId else { return ["ok": false, "text": "", "error": "未选中 Muse 账号"] }
      let entry = try await ensureAccountView(id, foreground: false)
      let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
      let obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      let msgs = (obj["messages"] as? [[String: Any]]) ?? []
      let latest = msgs.last(where: { ($0["role"] as? String) == "assistant" }) ?? msgs.last
      let text = ((latest?["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      return ["ok": !text.isEmpty, "text": text, "accountId": id]

    case "exportActiveConversation":
      if let expPl = store.plugins.first(where: { $0.id == "builtin-conversation-exporter" }), !expPl.enabled {
        throw AppError("请先在「技能插件」中启用「Muse 对话导出 Markdown」插件")
      }
      guard let id = activeAccountId, let entry = warmPool[id] else { throw AppError("请先打开一个 Muse 账号") }
      var raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
      var obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      var msgs = (obj["messages"] as? [[String: Any]]) ?? []
      if msgs.isEmpty {
        raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.exportConversationJs)) as? String ?? "{}"
        obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        msgs = (obj["messages"] as? [[String: Any]]) ?? []
      }
      guard !msgs.isEmpty else {
        throw AppError("当前页面没有可导出的对话内容")
      }
      let accName = store.accounts.first(where: { $0.id == id })?.alias ?? "Muse"
      var lines = ["# \((obj["title"] as? String) ?? "Muse Conversation")", "", "- 账号：\(accName)", "- 页面：\((obj["url"] as? String) ?? "https://muse.ai/")", "", "---", ""]
      for m in msgs {
        lines.append("### \((m["role"] as? String ?? "MESSAGE").uppercased())")
        lines.append("")
        lines.append((m["content"] as? String) ?? "")
        lines.append("")
      }
      let panel = NSSavePanel()
      panel.nameFieldStringValue = "muse-chat.md"
      panel.allowedContentTypes = [.plainText]
      if panel.runModal() == .OK, let url = panel.url {
        try lines.joined(separator: "\n").write(to: url, atomically: true, encoding: .utf8)
        notice = "已导出 \(msgs.count) 段对话至 \(url.lastPathComponent)"
        emitSnapshot()
        return ["savedPath": url.path, "messageCount": msgs.count]
      }
      return ["messageCount": msgs.count]

    // MARK: Group Chat
    case "selectGroupChat":
      activeSection = "groups"
      store.activeDirectChatId = nil
      if let gid = args.first as? String, store.groupChats.contains(where: { $0.id == gid }) { activeGroupId = gid }
      else { activeGroupId = store.groupChats.first?.id }
      layoutWebViews()
      let snap = makeSnapshot()
      emitSnapshot(snap)
      return try toJsonObj(snap)

    case "createGroupChat":
      let name = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !name.isEmpty else { throw AppError("群聊名称不能为空") }
      let members = try decodeArg(args.count > 1 ? args[1] : nil, as: [MemberKey].self)
      guard !members.isEmpty else { throw AppError("请至少选择 1 位群成员") }
      let gid = UUID().uuidString.lowercased()
      store.groupChats.append(GroupChatRecord(
        id: gid, name: String(name.prefix(32)), members: members, createdAtMs: nowMs(),
        messages: [], sharedContext: "", sharedSkills: [], memberRoles: [],
        workflowMode: "parallel", maxRelayHops: 2, threadBindings: []
      ))
      activeGroupId = gid
      activeSection = "groups"
      layoutWebViews()
      return try toJsonObj(persistAndEmit())

    case "updateGroupChat":
      guard let gid = args.first as? String, args.count >= 3, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在或参数缺失") }
      let name = ((args[1] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let members = try decodeArg(args[2], as: [MemberKey].self)
      guard !name.isEmpty, !members.isEmpty else { throw AppError("名称与成员均不能为空") }
      store.groupChats[idx].name = String(name.prefix(32))
      store.groupChats[idx].members = members
      return try toJsonObj(persistAndEmit())

    case "deleteGroupChat":
      guard let gid = args.first as? String, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      cancelGroupTasksOnly(groupId: gid)
      store.groupChats.remove(at: idx)
      if activeGroupId == gid { activeGroupId = store.groupChats.first?.id }
      return try toJsonObj(persistAndEmit())

    case "updateGroupKnowledge":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      store.groupChats[idx].sharedContext = String(((p["sharedContext"] as? String) ?? "").prefix(8000))
      if let skRaw = p["sharedSkills"] { store.groupChats[idx].sharedSkills = try decodeArg(skRaw, as: [GroupSharedSkill].self) }
      if let rlRaw = p["memberRoles"] { store.groupChats[idx].memberRoles = try decodeArg(rlRaw, as: [GroupMemberRole].self) }
      groupContextSynced = groupContextSynced.filter { !$0.key.hasPrefix("\(gid)|") }
      return try toJsonObj(persistAndEmit())

    case "updateGroupBrief":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String,
            let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else {
        throw AppError("群聊不存在")
      }
      let text = String(((p["text"] as? String) ?? "").prefix(8000))
      let prev = store.groupChats[idx].brief
      if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        store.groupChats[idx].brief = nil
        store.groupChats[idx].briefAcks = []
        notice = "团队共享简报已清空"
      } else if prev?.text != text {
        store.groupChats[idx].brief = GroupBrief(
          version: (prev?.version ?? 0) + 1, text: text,
          prevText: prev?.text, updatedAtMs: nowMs(), updatedBy: "我")
        notice = "团队共享简报已更新至 v\(store.groupChats[idx].brief!.version)，下次派活增量投递给各成员"
      }
      return try toJsonObj(persistAndEmit())

    case "appendGroupSharedContext":
      guard let gid = args.first as? String, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      if store.groupChats[idx].memoryIsolated {
        throw AppError("该群聊已开启记忆隔离，不沉淀到共享上下文（先关闭隔离再沉淀）")
      }
      let snippet = ((args.count > 1 ? args[1] as? String : nil) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !snippet.isEmpty else { throw AppError("沉淀内容不能为空") }
      let prev = store.groupChats[idx].sharedContext.trimmingCharacters(in: .whitespacesAndNewlines)
      store.groupChats[idx].sharedContext = String((prev.isEmpty ? snippet : "\(prev)\n\n\(snippet)").suffix(8000))
      groupContextSynced = groupContextSynced.filter { !$0.key.hasPrefix("\(gid)|") }
      notice = "已沉淀到共享上下文"
      return try toJsonObj(persistAndEmit())

    case "pinLatestRoundConclusion":
      guard let gid = args.first as? String, let g = store.groupChats.first(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      guard let sum = summarizeLatestRound(g) else { throw AppError("最近一轮暂无已完成回复可沉淀") }
      return try await dispatch(method: "appendGroupSharedContext", args: [gid, sum])

    case "updateGroupWorkflow":
      guard let gid = args.first as? String, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      let rawMode = (args.count > 1 ? args[1] as? String : nil) ?? "parallel"
      let validModes = Set(["parallel", "review", "a2a_relay", "commander"])
      store.groupChats[idx].workflowMode = validModes.contains(rawMode) ? rawMode : "parallel"
      store.groupChats[idx].maxRelayHops = max(1, min(3, (args.count > 2 ? args[2] as? Int : nil) ?? 2))
      return try toJsonObj(persistAndEmit())

    case "startGroupNewTopic":
      guard let gid = args.first as? String, let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("群聊不存在") }
      let keep = (args.count > 1 ? args[1] as? Bool : nil) ?? true
      cancelGroupTasksOnly(groupId: gid)
      store.groupChats[idx].messages = []
      store.groupChats[idx].threadBindings = []
      store.groupChats[idx].protocolSessions = []
      store.groupChats[idx].protocolTopicEpoch += 1
      if !keep { store.groupChats[idx].sharedContext = "" }
      groupContextSynced = groupContextSynced.filter { !$0.key.hasPrefix("\(gid)|") }
      notice = keep ? "已开启新话题（保留共享上下文）" : "已开启新话题"
      return try toJsonObj(persistAndEmit())

    case "sendGroupMessage":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String else { throw AppError("缺少群聊 ID") }
      let content = ((p["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let targets = p["targetMembers"] != nil ? (try? decodeArg(p["targetMembers"], as: [MemberKey].self)) : nil
      let channels = p["autoChannels"] as? [String]
      let rawAttachments = p["attachments"] != nil ? (try? decodeArg(p["attachments"], as: [GroupChatAttachment].self)) : nil
      let quote = p["quote"] != nil ? (try? decodeArg(p["quote"], as: GroupQuoteRef.self)) : nil
      let discussionRounds = (p["discussionRounds"] as? NSNumber)?.intValue ?? 1
      return try toJsonObj(try await sendGroupMessage(
        groupId: gid,
        content: content,
        targetMembers: targets,
        autoChannels: channels,
        attachments: rawAttachments,
        quote: quote,
        discussionRounds: discussionRounds
      ))

    // MARK: P1 direct chats
    case "createDirectChat":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let member = try? decodeArg(p["member"], as: MemberKey.self) else {
        throw AppError("缺少单聊成员")
      }
      return try toJsonObj(try createDirectChat(member: member))

    case "selectDirectChat":
      return try toJsonObj(selectDirectChat(id: args.first as? String))

    case "deleteDirectChat":
      guard let id = args.first as? String else { throw AppError("缺少单聊 ID") }
      return try toJsonObj(deleteDirectChat(id: id))

    case "setDirectChatModel":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let id = p["chatId"] as? String else { throw AppError("缺少单聊 ID") }
      return try toJsonObj(setDirectChatModel(id: id, model: p["model"] as? String))

    case "setChatIsolation":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let kind = p["kind"] as? String, let cid = p["id"] as? String else {
        throw AppError("缺少对话参数")
      }
      _ = try setChatIsolation(
        kind: kind, id: cid,
        sync: p["sync"] as? Bool, isolated: p["isolated"] as? Bool,
        deleteRemoteCopy: p["deleteRemoteCopy"] as? Bool)
      return try toJsonObj(makeSnapshot())

    case "sendDirectMessage":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let id = p["chatId"] as? String else { throw AppError("缺少单聊 ID") }
      let rawAttachments = p["attachments"] != nil
        ? (try? decodeArg(p["attachments"], as: [GroupChatAttachment].self)) : nil
      return try toJsonObj(try sendDirectMessage(
        chatId: id, content: (p["content"] as? String) ?? "",
        attachments: rawAttachments))

    case "setGroupMemberModel":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String,
            let member = try? decodeArg(p["member"], as: MemberKey.self),
            let gIdx = store.groupChats.firstIndex(where: { $0.id == gid }) else {
        throw AppError("缺少群聊或成员")
      }
      let model = ((p["model"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      store.groupChats[gIdx].memberModels.removeAll(where: { $0.member == member })
      if !model.isEmpty {
        store.groupChats[gIdx].memberModels.append(
          GroupMemberModel(member: member, model: model, updatedAtMs: nowMs()))
      }
      return try toJsonObj(persistAndEmit())

    case "fetchExternalModels":
      guard let agentId = args.first as? String else { throw AppError("缺少外部成员 ID") }
      return try await fetchExternalModels(agentId: agentId)

    case "stopDirectChat":
      guard let id = args.first as? String else { throw AppError("缺少单聊 ID") }
      return try toJsonObj(stopDirectChat(id: id))

    case "decideDirectApproval":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let id = p["chatId"] as? String, let mid = p["messageId"] as? String,
            let decision = p["decision"] as? String else { throw AppError("缺少审批参数") }
      return try toJsonObj(try await decideDirectApproval(chatId: id, msgId: mid, decision: decision))

    case "stopGroupGeneration":
      guard let gid = args.first as? String else { throw AppError("缺少群聊 ID") }
      return try toJsonObj(stopGroupGeneration(groupId: gid))

    case "saveGroupShareImage":
      guard let dataUrl = args.first as? String else { throw AppError("缺少图片数据") }
      let suggestedRaw = (args.count > 1 ? args[1] as? String : nil) ?? "muse-group-share.png"
      return try saveGroupShareImage(dataUrl: dataUrl, suggestedName: suggestedRaw)

    case "decideGroupApproval":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String, let mid = p["messageId"] as? String,
            let decision = p["decision"] as? String else { throw AppError("缺少审批参数") }
      return try toJsonObj(try await decideGroupApproval(groupId: gid, msgId: mid, decision: decision))

    case "retryGroupMessage":
      guard let gid = args.first as? String, args.count > 1, let mid = args[1] as? String else { throw AppError("缺少参数") }
      return try toJsonObj(try await retryGroupMessage(groupId: gid, messageId: mid))

    // MARK: P1 video / large-file attachments & artifacts
    case "pickGroupAttachments":
      return try p1PickAttachments()

    case "uploadAttachmentChunk":
      return try p1UploadAttachmentChunk((args.first as? [String: Any]) ?? [:])

    case "getArtifactPreview":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let mid = p["messageId"] as? String else { throw AppError("缺少消息 ID") }
      return try p1ArtifactPreview(messageId: mid, index: (p["index"] as? NSNumber)?.intValue ?? 0)

    case "exportGroupChat":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String else { throw AppError("缺少群聊 ID") }
      return try p1ExportGroupChat(groupId: gid, format: (p["format"] as? String) ?? "md")

    case "archiveGroupMessages":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let gid = p["groupId"] as? String else { throw AppError("缺少群聊 ID") }
      guard (p["backupConfirmed"] as? Bool) == true else {
        throw AppError("修剪前请先导出备份并确认")
      }
      return try toJsonObj(try p1ArchiveGroupMessages(
        groupId: gid,
        keepDays: (p["keepDays"] as? NSNumber)?.intValue ?? store.settings.groupArchiveKeepDays,
        keepCount: (p["keepCount"] as? NSNumber)?.intValue ?? store.settings.groupArchiveKeepMessagesPerGroup))

    case "saveGroupArtifact":
      let p = (args.first as? [String: Any]) ?? [:]
      guard let mid = p["messageId"] as? String else { throw AppError("缺少消息 ID") }
      return try p1SaveArtifact(messageId: mid, index: (p["index"] as? NSNumber)?.intValue ?? 0)

    // MARK: External Agents
    case "upsertExternalAgent":
      let p = (args.first as? [String: Any]) ?? [:]
      let kind = (p["kind"] as? String) ?? "openai_api"
      let name = ((p["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !name.isEmpty else { throw AppError("外部成员名称不能为空") }
      let id = (p["id"] as? String) ?? UUID().uuidString.lowercased()
      let rec: ExternalAgentRecord
      if kind == "openai_api" {
        let baseUrl = ((p["baseUrl"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let model = ((p["model"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !baseUrl.isEmpty, !model.isEmpty else { throw AppError("Base URL 和 Model 不能为空") }
        rec = ExternalAgentRecord(id: id, kind: kind, name: name, baseUrl: baseUrl, apiKey: (p["apiKey"] as? String) ?? "", model: model, command: "", args: [], workdir: nil, createdAtMs: nowMs())
      } else {
        let cmd = ((p["command"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cmd.isEmpty else { throw AppError("CLI 命令不能为空") }
        // P1: CLI keeps its configured model + selector presets.
        rec = ExternalAgentRecord(id: id, kind: kind, name: name, baseUrl: "", apiKey: "", model: ((p["model"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines), command: cmd, args: (p["args"] as? [String]) ?? [], workdir: p["workdir"] as? String, createdAtMs: nowMs())
      }
      var recWithPresets = rec
      recWithPresets.modelPresets = (p["modelPresets"] as? [String])
        ?? store.externalAgents.first(where: { $0.id == id })?.modelPresets ?? []
      if let idx = store.externalAgents.firstIndex(where: { $0.id == id }) { store.externalAgents[idx] = recWithPresets }
      else { store.externalAgents.append(recWithPresets) }
      return try toJsonObj(persistAndEmit())

    case "deleteExternalAgent":
      guard let id = args.first as? String, let idx = store.externalAgents.firstIndex(where: { $0.id == id }) else { throw AppError("外部成员不存在") }
      let key = store.externalAgents.remove(at: idx).memberKey
      for i in store.groupChats.indices { store.groupChats[i].members.removeAll { $0 == key } }
      return try toJsonObj(persistAndEmit())

    // MARK: Muse Code Providers
    case "getMuseCodeStatus":
      let status = MuseCodeManager.readStatus(
        providers: store.museCodeProviders,
        savedActiveId: store.activeMuseCodeProviderId,
        proxyStatus: museCodeProxy.status()
      )
      return try toJsonObj(status)

    case "upsertMuseCodeProvider":
      let p = (args.first as? [String: Any]) ?? [:]
      let name = ((p["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let baseUrl = MuseCodeManager.normalizeBaseUrl((p["baseUrl"] as? String) ?? "")
      guard !name.isEmpty else { throw AppError("供应商名称不能为空") }
      guard !baseUrl.isEmpty else { throw AppError("Base URL 不能为空") }
      let id = ((p["id"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        ? UUID().uuidString.lowercased()
        : (p["id"] as! String)
      let preset = (p["preset"] as? String) ?? "custom"
      let apiKey = (p["apiKey"] as? String) ?? ""
      let model = ((p["model"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let authMode = ((p["authMode"] as? String) == "none") ? "none" : "bearer"
      let latency = p["lastLatencyMs"] as? Int
      let models = (p["availableModels"] as? [String]) ?? []
      let existing = store.museCodeProviders.first(where: { $0.id == id })
      let rec = MuseCodeProviderRecord(
        id: id,
        name: String(name.prefix(48)),
        preset: preset,
        baseUrl: baseUrl,
        apiKey: apiKey,
        model: model,
        authMode: authMode,
        lastLatencyMs: latency ?? existing?.lastLatencyMs,
        availableModels: models.isEmpty ? (existing?.availableModels ?? []) : models,
        updatedAtMs: nowMs()
      )
      if let idx = store.museCodeProviders.firstIndex(where: { $0.id == id }) {
        store.museCodeProviders[idx] = rec
      } else {
        store.museCodeProviders.append(rec)
      }
      if store.activeMuseCodeProviderId == id {
        museCodeProxy.setActiveProvider(rec)
        let proxyUrl = store.museCodeProxyEnabled ? museCodeProxy.status().baseUrl : nil
        try? MuseCodeManager.applyProvider(rec, proxyBaseUrl: proxyUrl)
      }
      return try toJsonObj(persistAndEmit())

    case "deleteMuseCodeProvider":
      guard let id = args.first as? String,
            let idx = store.museCodeProviders.firstIndex(where: { $0.id == id }) else {
        throw AppError("供应商不存在")
      }
      store.museCodeProviders.remove(at: idx)
      if store.activeMuseCodeProviderId == id {
        store.activeMuseCodeProviderId = "official"
        museCodeProxy.setActiveProvider(nil)
        try? MuseCodeManager.applyProvider(nil)
      }
      return try toJsonObj(persistAndEmit())

    case "applyMuseCodeProvider":
      let id = ((args.first as? String) ?? "official").trimmingCharacters(in: .whitespacesAndNewlines)
      if id.isEmpty || id == "official" {
        try MuseCodeManager.applyProvider(nil)
        store.activeMuseCodeProviderId = "official"
        museCodeProxy.setActiveProvider(nil)
        notice = "已切回 Muse Code 官方默认模式"
      } else {
        guard let rec = store.museCodeProviders.first(where: { $0.id == id }) else {
          throw AppError("供应商不存在")
        }
        museCodeProxy.setActiveProvider(rec)
        if store.museCodeProxyEnabled {
          museCodeProxy.configure(enabled: true, port: store.museCodeProxyPort, activeProvider: rec)
          try MuseCodeManager.applyProvider(rec, proxyBaseUrl: museCodeProxy.status().baseUrl)
          notice = "Muse Code 已通过本机回环热切到 \(rec.name)（Key 不落盘 + 精确用量统计）"
        } else {
          try MuseCodeManager.applyProvider(rec, proxyBaseUrl: nil)
          notice = "Muse Code 已直连切换到 \(rec.name)"
        }
        store.activeMuseCodeProviderId = rec.id
      }
      return try toJsonObj(persistAndEmit())

    case "setMuseCodeProxyConfig":
      let p = (args.first as? [String: Any]) ?? [:]
      let enabled = (p["enabled"] as? Bool) ?? store.museCodeProxyEnabled
      let port = (p["port"] as? Int) ?? store.museCodeProxyPort
      store.museCodeProxyEnabled = enabled
      if (1024...65535).contains(port) { store.museCodeProxyPort = port }
      let activeRec = store.museCodeProviders.first(where: { $0.id == store.activeMuseCodeProviderId })
      museCodeProxy.configure(enabled: store.museCodeProxyEnabled, port: store.museCodeProxyPort, activeProvider: activeRec)
      if let activeRec {
        let proxyUrl = store.museCodeProxyEnabled ? museCodeProxy.status().baseUrl : nil
        try? MuseCodeManager.applyProvider(activeRec, proxyBaseUrl: proxyUrl)
      }
      notice = store.museCodeProxyEnabled
        ? "已开启 Muse Code 本机回环转发（127.0.0.1:\(store.museCodeProxyPort)）"
        : "已关闭本机回环转发，切回直连配置模式"
      return try toJsonObj(persistAndEmit())

    case "resetUsageStats":
      let scope = (args.first as? String) ?? "all"
      usageTracker.reset(scope: scope)
      notice = scope == "muse" ? "已清空 Muse 账号统计" : scope == "byok" ? "已清空站外 BYOK 统计" : "已清空全部用量统计"
      return try toJsonObj(persistAndEmit())

    case "testMuseCodeProvider":
      let p = (args.first as? [String: Any]) ?? [:]
      let baseUrl = (p["baseUrl"] as? String) ?? ""
      let apiKey = (p["apiKey"] as? String) ?? ""
      let authMode = ((p["authMode"] as? String) == "none") ? "none" : "bearer"
      let res = await MuseCodeManager.testProvider(baseUrl: baseUrl, apiKey: apiKey, authMode: authMode)
      if let pid = p["id"] as? String,
         let idx = store.museCodeProviders.firstIndex(where: { $0.id == pid }) {
        if res.ok {
          store.museCodeProviders[idx].lastLatencyMs = res.latencyMs
          if !res.models.isEmpty {
            store.museCodeProviders[idx].availableModels = res.models
          }
          store.museCodeProviders[idx].updatedAtMs = nowMs()
          _ = persistAndEmit()
        }
      }
      return try toJsonObj(res)

    case "restoreMuseCodeBackup":
      try MuseCodeManager.restoreBackup()
      store.activeMuseCodeProviderId = nil
      notice = "已从自动备份恢复 Muse Code 原始 settings.json"
      return try toJsonObj(persistAndEmit())

    case "openMuseCodeSettingsFile":
      let (ok, path) = MuseCodeManager.openSettingsFile()
      return ["ok": ok, "path": path]

    // MARK: Skills & Plugins
    case "upsertSkill":
      let p = (args.first as? [String: Any]) ?? [:]
      let name = ((p["name"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      let content = ((p["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      guard !name.isEmpty, !content.isEmpty else { throw AppError("技能名称与内容均不能为空") }
      let slug = slugifySkillName(((p["slug"] as? String) ?? "").isEmpty ? name : (p["slug"] as! String))
      if let eid = p["id"] as? String, let idx = store.skills.firstIndex(where: { $0.id == eid }) {
        store.skills[idx].name = String(name.prefix(48))
        store.skills[idx].slug = slug
        store.skills[idx].description = String(((p["description"] as? String) ?? "").prefix(160))
        store.skills[idx].category = String(((p["category"] as? String) ?? "自定义").prefix(24))
        store.skills[idx].scope = (p["scope"] as? String) ?? store.skills[idx].scope
        store.skills[idx].content = String(content.prefix(6000))
        store.skills[idx].updatedAtMs = nowMs()
      } else {
        store.skills.insert(SkillRecord(
          id: UUID().uuidString.lowercased(), name: String(name.prefix(48)), slug: slug,
          description: String(((p["description"] as? String) ?? "").prefix(160)),
          category: String(((p["category"] as? String) ?? "自定义").prefix(24)),
          content: String(content.prefix(6000)), enabled: (p["enabled"] as? Bool) ?? true,
          scope: (p["scope"] as? String) ?? "global", sourcePath: nil, pluginId: nil, updatedAtMs: nowMs()
        ), at: 0)
      }
      await syncPluginsToAllViews()
      return try toJsonObj(persistAndEmit())

    case "toggleSkill":
      guard let id = args.first as? String, let idx = store.skills.firstIndex(where: { $0.id == id }) else { throw AppError("技能不存在") }
      store.skills[idx].enabled = (args.count > 1 ? args[1] as? Bool : nil) ?? true
      await syncPluginsToAllViews()
      return try toJsonObj(persistAndEmit())

    case "deleteSkill":
      guard let id = args.first as? String else { throw AppError("技能不存在") }
      store.skills.removeAll { $0.id == id }
      await syncPluginsToAllViews()
      return try toJsonObj(persistAndEmit())

    case "importSkillMarkdownFiles":
      let panel = NSOpenPanel()
      panel.allowsMultipleSelection = true
      panel.canChooseFiles = true
      panel.allowedContentTypes = [.plainText]
      var imported = 0
      if panel.runModal() == .OK {
        for url in panel.urls {
          if let raw = try? String(contentsOf: url, encoding: .utf8),
             let rec = try? parseSkillMarkdown(raw, fallbackName: url.deletingPathExtension().lastPathComponent, sourcePath: url.path) {
            if let idx = store.skills.firstIndex(where: { $0.slug == rec.slug }) { store.skills[idx] = rec }
            else { store.skills.insert(rec, at: 0) }
            imported += 1
          }
        }
        await syncPluginsToAllViews()
        notice = "已导入 \(imported) 个 SKILL.md"
      }
      return ["snapshot": try toJsonObj(persistAndEmit()), "imported": imported]

    case "scanLocalSkillsFolder":
      var targetUrl: URL? = nil
      if let p = args.first as? String, !p.isEmpty { targetUrl = URL(fileURLWithPath: p) }
      else {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        if panel.runModal() == .OK { targetUrl = panel.url }
      }
      guard let dir = targetUrl else { return ["snapshot": try toJsonObj(makeSnapshot()), "imported": 0, "dirPath": NSNull()] }
      let found = scanLocalSkillsDirectory(dir)
      for rec in found {
        if let idx = store.skills.firstIndex(where: { $0.slug == rec.slug }) { store.skills[idx] = rec }
        else { store.skills.insert(rec, at: 0) }
      }
      store.settings.skillsWatchDir = dir.path
      await syncPluginsToAllViews()
      notice = found.isEmpty ? "目录中未发现 .md / SKILL.md" : "从 \(dir.lastPathComponent) 扫描导入 \(found.count) 个 Skill"
      return ["snapshot": try toJsonObj(persistAndEmit()), "imported": found.count, "dirPath": dir.path]

    case "exportSkillMarkdown":
      guard let id = args.first as? String, let sk = store.skills.first(where: { $0.id == id }) else { throw AppError("技能不存在") }
      let panel = NSSavePanel()
      panel.nameFieldStringValue = "\(sk.slug)-SKILL.md"
      if panel.runModal() == .OK, let url = panel.url {
        try serializeSkillMarkdown(sk).write(to: url, atomically: true, encoding: .utf8)
        notice = "已导出 \(url.lastPathComponent)"
        emitSnapshot()
        return ["savedPath": url.path]
      }
      return ["savedPath": NSNull()]

    case "attachSkillToGroup":
      guard let sid = args.first as? String, args.count > 1, let gid = args[1] as? String,
            let sk = store.skills.first(where: { $0.id == sid }),
            let idx = store.groupChats.firstIndex(where: { $0.id == gid }) else { throw AppError("技能或群聊不存在") }
      if let sIdx = store.groupChats[idx].sharedSkills.firstIndex(where: { $0.name == sk.name }) {
        store.groupChats[idx].sharedSkills[sIdx].content = sk.content
        store.groupChats[idx].sharedSkills[sIdx].enabled = true
      } else {
        store.groupChats[idx].sharedSkills.append(GroupSharedSkill(id: UUID().uuidString.lowercased(), name: sk.name, description: sk.description, content: sk.content, enabled: true, globalSkillId: sk.id))
      }
      notice = "已将「\(sk.name)」挂载到群聊「\(store.groupChats[idx].name)」"
      return try toJsonObj(persistAndEmit())

    case "togglePlugin":
      guard let pid = args.first as? String, let idx = store.plugins.firstIndex(where: { $0.id == pid }) else { throw AppError("插件不存在") }
      let enabled = (args.count > 1 ? args[1] as? Bool : nil) ?? true
      store.plugins[idx].enabled = enabled
      if pid == "builtin-auto-approve" { store.settings.autoApprove = enabled }
      if pid == "builtin-quota-keepalive" { restartSilentSyncTimer() }
      for i in store.skills.indices where store.skills[i].pluginId == pid { store.skills[i].enabled = enabled }
      await syncPluginsToAllViews()
      return try toJsonObj(persistAndEmit())

    case "updatePluginConfig":
      guard let pid = args.first as? String, let idx = store.plugins.firstIndex(where: { $0.id == pid }) else { throw AppError("插件不存在") }
      if args.count > 1, let cfgRaw = args[1] as? [String: Any] {
        for (k, v) in cfgRaw {
          if let b = v as? Bool { store.plugins[idx].config[k] = .bool(b) }
          else if let i = v as? Int { store.plugins[idx].config[k] = .int(i) }
          else if let d = v as? Double { store.plugins[idx].config[k] = .double(d) }
          else if let s = v as? String { store.plugins[idx].config[k] = .string(s) }
        }
      }
      if args.count > 2, let css = args[2] as? String { store.plugins[idx].customCss = css }
      if pid == "builtin-quota-keepalive" {
        if let iv = store.plugins[idx].config["intervalMins"]?.intValue {
          store.settings.silentSyncIntervalMins = max(0, min(120, iv))
          restartSilentSyncTimer()
        }
        if let iso = store.plugins[idx].config["isolateSameProxy"]?.boolValue {
          let prev = store.settings.isolateSameProxyKeepAlive
          store.settings.isolateSameProxyKeepAlive = iso
          if iso && !prev, let activeId = activeAccountId, let activeAcc = store.accounts.first(where: { $0.id == activeId }) {
            releaseSameProxyPeers(for: activeAcc)
          } else if !iso && prev {
            Task { @MainActor [weak self] in
              guard let self, !self.isQuitting else { return }
              await self.prewarmEligibleColdAccounts()
            }
          }
        }
      }
      await syncPluginsToAllViews()
      notice = "已保存插件「\(store.plugins[idx].name)」配置"
      return try toJsonObj(persistAndEmit())

    case "installCustomPlugin":
      let raw = (args.first as? String) ?? ""
      let pl = try validateCustomPluginManifest(raw)
      if let idx = store.plugins.firstIndex(where: { $0.id == pl.id }) { store.plugins[idx] = pl }
      else { store.plugins.append(pl) }
      if let bundled = pl.bundledSkills {
        store.skills.removeAll { $0.pluginId == pl.id }
        for bs in bundled {
          store.skills.insert(SkillRecord(
            id: UUID().uuidString.lowercased(), name: bs.name, slug: bs.slug ?? slugifySkillName(bs.name),
            description: bs.description, category: bs.category ?? pl.name, content: bs.content,
            enabled: pl.enabled, scope: "global", sourcePath: nil, pluginId: pl.id, updatedAtMs: nowMs()
          ), at: 0)
        }
      }
      await syncPluginsToAllViews()
      notice = "已安装插件「\(pl.name) v\(pl.version)」"
      return try toJsonObj(persistAndEmit())

    case "importPluginJsonFile":
      let panel = NSOpenPanel()
      panel.allowedContentTypes = [.json]
      if panel.runModal() == .OK, let url = panel.url, let raw = try? String(contentsOf: url, encoding: .utf8) {
        let pl = try validateCustomPluginManifest(raw)
        let snap = try await dispatch(method: "installCustomPlugin", args: [raw])
        return ["snapshot": snap, "pluginName": pl.name]
      }
      return ["snapshot": try toJsonObj(makeSnapshot()), "pluginName": NSNull()]

    case "exportPluginJson":
      guard let pid = args.first as? String, let pl = store.plugins.first(where: { $0.id == pid }) else { throw AppError("插件不存在") }
      let panel = NSSavePanel()
      panel.nameFieldStringValue = "\(pl.id).muse-plugin.json"
      if panel.runModal() == .OK, let url = panel.url {
        let enc = JSONEncoder(); enc.outputFormatting = [.prettyPrinted]
        try enc.encode(pl).write(to: url)
        notice = "已导出插件「\(pl.name)」"
        emitSnapshot()
        return ["savedPath": url.path]
      }
      return ["savedPath": NSNull()]

    case "deletePlugin":
      guard let pid = args.first as? String, let idx = store.plugins.firstIndex(where: { $0.id == pid }) else { throw AppError("插件不存在") }
      if store.plugins[idx].builtin { throw AppError("内置插件不支持删除") }
      let name = store.plugins.remove(at: idx).name
      store.skills.removeAll { $0.pluginId == pid }
      await syncPluginsToAllViews()
      notice = "已卸载插件「\(name)」"
      return try toJsonObj(persistAndEmit())

    case "runPluginWebhook":
      guard let pid = args.first as? String, args.count > 1, let wid = args[1] as? String,
            let pl = store.plugins.first(where: { $0.id == pid && $0.enabled }),
            let action = pl.webhooks?.first(where: { $0.id == wid }) else { throw AppError("Webhook 动作不可用") }
      let input = (args.count > 2 ? args[2] as? String : nil) ?? ""
      let accName = store.accounts.first(where: { $0.id == activeAccountId })?.alias ?? ""
      let curUrl = activeAccountId.flatMap { warmPool[$0]?.webView.url?.absoluteString } ?? "https://muse.ai/"
      let out = try await executePluginWebhook(action: action, input: input, account: accName, url: curUrl)
      if action.insertMode == "copy" {
        NSPasteboard.general.clearContents(); NSPasteboard.general.setString(out, forType: .string)
        notice = "Webhook 结果已复制"
      } else if action.insertMode == "append_composer", activeAccountId != nil {
        _ = try? await dispatch(method: "injectTextToActiveMuse", args: [out, false])
        notice = "Webhook 结果已填入 Muse 输入框"
      } else {
        notice = "Webhook「\(action.name)」执行成功"
      }
      emitSnapshot()
      return ["output": out]

    // MARK: Settings & Adapters
    case "saveSiteAdapterOverrides":
      let raw = ((args.first as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      if raw.isEmpty {
        store.siteAdapterOverrides = []
      } else {
        guard let d = raw.data(using: .utf8), let arr = try? JSONDecoder().decode([SiteAdapterConfig].self, from: d) else {
          throw AppError("站点适配 JSON 格式无效，请填写 SiteAdapterConfig 数组")
        }
        store.siteAdapterOverrides = arr
      }
      notice = "已更新站点适配规则"
      return try toJsonObj(persistAndEmit())

    case "resetSiteAdapterOverrides":
      store.siteAdapterOverrides = []
      notice = "已恢复默认 Muse 站点适配规则"
      return try toJsonObj(persistAndEmit())

    case "updateSettings":
      let p = (args.first as? [String: Any]) ?? [:]
      if let t = p["theme"] as? String { store.settings.theme = t }
      if let m = p["minimizeToTray"] as? Bool { store.settings.minimizeToTray = m }
      if let g = p["globalShortcut"] as? String { store.settings.globalShortcut = g }
      if let a = p["autoApprove"] as? Bool {
        store.settings.autoApprove = a
        if let i = store.plugins.firstIndex(where: { $0.id == "builtin-auto-approve" }) { store.plugins[i].enabled = a }
      }
      var warmLimitChanged = false
      if let lim = p["sameProxyWarmLimit"] as? Int {
        let clamped = max(1, min(MAX_WARM_VIEWS, lim))
        if store.settings.sameProxyWarmLimit != clamped {
          store.settings.sameProxyWarmLimit = clamped
          store.settings.isolateSameProxyKeepAlive = (clamped <= 1)
          warmLimitChanged = true
        }
      } else if let iso = p["isolateSameProxyKeepAlive"] as? Bool {
        if store.settings.isolateSameProxyKeepAlive != iso {
          store.settings.isolateSameProxyKeepAlive = iso
          store.settings.sameProxyWarmLimit = iso ? 1 : max(2, store.settings.sameProxyWarmLimit)
          warmLimitChanged = true
        }
      }
      if warmLimitChanged {
        if let kIdx = store.plugins.firstIndex(where: { $0.id == "builtin-quota-keepalive" }) {
          store.plugins[kIdx].config["isolateSameProxy"] = .bool(store.settings.isolateSameProxyKeepAlive)
        }
        // Enforce new cap across all warm proxy groups
        for acc in store.accounts where warmPool[acc.id] != nil {
          releaseSameProxyPeers(for: acc, reservingNewSlot: false)
        }
        if effectiveSameProxyWarmLimit() > 1 {
          Task { @MainActor [weak self] in
            guard let self, !self.isQuitting else { return }
            await self.prewarmEligibleColdAccounts()
          }
        }
      }
      if let pbg = p["pauseBackgroundConnections"] as? Bool {
        store.settings.pauseBackgroundConnections = pbg
        for (_, entry) in warmPool {
          if !pbg {
            setBackgroundSuspended(entry, false)
          } else if !entry.isForeground && entry.ready {
            scheduleBackgroundHibernate(for: entry, delaySeconds: 0.5)
          }
        }
      }
      if let dn = p["desktopNotifications"] as? Bool { store.settings.desktopNotifications = dn }
      if let iv = p["silentSyncIntervalMins"] as? Int { store.settings.silentSyncIntervalMins = max(0, min(120, iv)) }
      if let acu = p["autoCheckUpdates"] as? Bool { store.settings.autoCheckUpdates = acu }
      if let pg = p["protocolGroupEnabled"] as? Bool { store.settings.protocolGroupEnabled = pg }
      if let da = p["dispatchApiEnabled"] as? Bool { store.settings.dispatchApiEnabled = da; setupDispatchApi() }
      if let ase = p["artifactSyncEnabled"] as? Bool { store.settings.artifactSyncEnabled = ase }
      if let v = (p["artifactSyncMaxFileBytes"] as? NSNumber)?.intValue {
        store.settings.artifactSyncMaxFileBytes = max(1024 * 1024, min(64 * 1024 * 1024, v))
      }
      if let v = (p["artifactSyncMaxTotalBytes"] as? NSNumber)?.intValue {
        store.settings.artifactSyncMaxTotalBytes = max(1024 * 1024, min(2 * 1024 * 1024 * 1024, v))
      }
      if let v = (p["quotaAvoidThresholdPercent"] as? NSNumber)?.intValue {
        store.settings.quotaAvoidThresholdPercent = max(1, min(100, v))
      }
      if let v = (p["groupArchiveKeepDays"] as? NSNumber)?.intValue {
        store.settings.groupArchiveKeepDays = max(0, min(3650, v))
      }
      if let v = (p["groupArchiveKeepMessagesPerGroup"] as? NSNumber)?.intValue {
        store.settings.groupArchiveKeepMessagesPerGroup = max(0, min(100000, v))
      }
      if let ase2 = p["autoSyncEnabled"] as? Bool {
        store.settings.autoSyncEnabled = ase2
        if !ase2 { autoSyncPassphraseInMemory = nil }
        restartAutoSyncTimer()
      }
      if let mbi = p["memoryBackupInterval"] as? String,
         ["off", "6h", "daily", "weekly"].contains(mbi) {
        store.settings.memoryBackupInterval = mbi
        restartMemoryBackupTimer()
      }
      if let mbk = (p["memoryBackupKeep"] as? NSNumber)?.intValue {
        store.settings.memoryBackupKeep = MemoryBackupCore.clampKeep(mbk)
        store.memoryBackups = MemoryBackupCore.prune(
          store.memoryBackups, keep: store.settings.memoryBackupKeep).kept
      }
      restartSilentSyncTimer()
      restartUpdateCheckTimer()
      await syncPluginsToAllViews()
      return try toJsonObj(persistAndEmit())

    case "updateApprovalNotify":
      let p = (args.first as? [String: Any]) ?? [:]
      try updateApprovalNotify(p)
      emitSnapshot()
      return try toJsonObj(makeSnapshot())

    case "testApprovalNotify":
      let channel = (args.first as? String) ?? ""
      try await testApprovalNotify(channelRaw: channel)
      emitSnapshot()
      return try toJsonObj(makeSnapshot())

    case "getQqBotAddQr":
      // Local renderer only, on demand: the add link / QR image are
      // kept out of the snapshot (configured-flags only there).
      return [
        "addLink": approvalNotifyConfig.qqBotAddLink,
        "qrImageDataUrl": approvalNotifyConfig.qqBotQrImageDataUrl,
      ]

    case "captureQqBotOpenId":
      // true = start one-shot gateway capture, false = stop it.
      if (args.first as? Bool) == true {
        try startQqBotCapture()
      } else {
        stopQqBotCapture()
      }
      emitSnapshot()
      return try toJsonObj(makeSnapshot())

    case "checkForUpdates":
      let silent = (args.first as? Bool) ?? false
      return try toJsonObj(await performUpdateCheck(silent: silent))

    case "installUpdate":
      return try toJsonObj(try await performAutoInstallUpdate())

    // MARK: Sync & Backup
    case "exportEncryptedBackup":
      let pass = (args.first as? String) ?? ""
      let payload = await buildBackupPayload()
      let env = try encryptBackupPayload(payload, passphrase: pass)
      let panel = NSSavePanel()
      panel.nameFieldStringValue = "musemux-backup.musebackup"
      if panel.runModal() == .OK, let url = panel.url {
        let enc = JSONEncoder(); enc.outputFormatting = [.prettyPrinted]
        try enc.encode(env).write(to: url, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        notice = "已加密导出 \(env.summary.accountCount) 个账号"
        emitSnapshot()
        return ["savedPath": url.path, "accountCount": env.summary.accountCount, "cookieAccountCount": env.summary.cookieAccountCount]
      }
      return ["savedPath": NSNull(), "accountCount": env.summary.accountCount, "cookieAccountCount": env.summary.cookieAccountCount]

    case "importEncryptedBackup":
      let pass = (args.first as? String) ?? ""
      let panel = NSOpenPanel()
      if panel.runModal() == .OK, let url = panel.url {
        let raw = try Data(contentsOf: url)
        let payload = try decryptBackupEnvelope(raw, passphrase: pass)
        let summary = await mergeBackupPayload(payload)
        notice = "增量导入完成：新增 \(summary.addedAccounts) 个账号、\(summary.mergedSkills) 个技能"
        let snap = persistAndEmit()
        Task { @MainActor [weak self] in
          try? await Task.sleep(nanoseconds: 1_000_000_000)
          await self?.prewarmEligibleColdAccounts()
        }
        return ["snapshot": try toJsonObj(snap), "summary": try toJsonObj(summary)]
      }
      return ["snapshot": try toJsonObj(makeSnapshot()), "summary": NSNull()]

    case "importLegacyChromeExport":
      let panel = NSOpenPanel()
      panel.allowedContentTypes = [.json]
      if panel.runModal() == .OK, let url = panel.url {
        let raw = try Data(contentsOf: url)
        let accounts = try parseLegacyChromeExtensionExport(raw)
        for item in accounts {
          let id = UUID().uuidString.lowercased()
          let exp = summarizeCookieExpiry(item.cookies)
          store.accounts.append(MuseAccountRecord(
            id: id, alias: item.alias, email: extractEmailHintFromCookies(item.cookies), displayName: nil,
            note: item.note, createdAtMs: item.savedAt, autoAlias: false, proxyUrl: nil, timezone: nil,
            avatarUrl: nil, quotaText: nil, quotaPercent: nil, quotaDetail: nil,
            authState: item.cookies.isEmpty ? "unknown" : "authenticated",
            cookieExpiresAtMs: exp.expiresAtMs, cookieSessionOnly: exp.sessionOnly, lastSyncedAtMs: nil
          ))
          if !item.cookies.isEmpty { _ = await writeCookies(item.cookies, toAccountId: id) }
        }
        if activeAccountId == nil { activeAccountId = store.accounts.first?.id }
        notice = "已从旧版 Chrome 扩展迁移 \(accounts.count) 个 Muse 账号"
        let snap = persistAndEmit()
        Task { @MainActor [weak self] in
          try? await Task.sleep(nanoseconds: 1_000_000_000)
          await self?.prewarmEligibleColdAccounts()
        }
        return ["snapshot": try toJsonObj(snap), "imported": accounts.count]
      }
      return ["snapshot": try toJsonObj(makeSnapshot()), "imported": 0]

    case "testWebDav":
      let cfg = try decodeArg(args.first, as: WebDavConfig.self)
      store.settings.webdav = cfg
      StorePersistence.saveAtomic(store, to: storeUrl)
      return try toJsonObj(try await testWebDavConnection(cfg))

    case "pushWebDav":
      let cfg = try decodeArg(args.first, as: WebDavConfig.self)
      let pass = (args.count > 1 ? args[1] as? String : nil) ?? ""
      store.settings.webdav = cfg
      StorePersistence.saveAtomic(store, to: storeUrl)
      let res = try await pushEncryptedWebDav(cfg, payload: await buildBackupPayload(), passphrase: pass)
      notice = "已加密上传 \(res.accountCount) 个账号至 WebDAV"
      emitSnapshot()
      return try toJsonObj(res)

    case "pullWebDav":
      let cfg = try decodeArg(args.first, as: WebDavConfig.self)
      let pass = (args.count > 1 ? args[1] as? String : nil) ?? ""
      store.settings.webdav = cfg
      StorePersistence.saveAtomic(store, to: storeUrl)
      let payload = try await pullEncryptedWebDav(cfg, passphrase: pass)
      let summary = await mergeBackupPayload(payload)
      notice = "WebDAV 拉取合并完成：新增 \(summary.addedAccounts) 账号"
      return ["snapshot": try toJsonObj(persistAndEmit()), "summary": try toJsonObj(summary)]

    // MARK: Milestone C incremental sync (manifest + per-record shards;
    // cookies/login state never sync, each device logs in by itself)
    case "syncNow":
      let cfg = try decodeArg(args.first, as: WebDavConfig.self)
      let pass = (args.count > 1 ? args[1] as? String : nil) ?? ""
      let forceReset = (args.count > 2 ? args[2] as? Bool : nil) ?? false
      store.settings.webdav = cfg
      let result = try await performIncrementalSync(cfg: cfg, passphrase: pass, forceReset: forceReset)
      return ["snapshot": try toJsonObj(makeSnapshot()), "result": try toJsonObj(result)]

    // Milestone D: conflict-copy management (index -1 clears all).
    case "dismissSyncConflict":
      let idx = (args.first as? NSNumber)?.intValue ?? -2
      if idx == -1 {
        store.syncState.conflicts.removeAll()
        notice = "已清空全部冲突副本"
      } else if store.syncState.conflicts.indices.contains(idx) {
        store.syncState.conflicts.remove(at: idx)
        notice = "已清除该冲突副本"
      }
      return try toJsonObj(persistAndEmit())

    case "exportSyncPackage":
      let pass = (args.first as? String) ?? ""
      let data = try SyncEngine.exportPackage(
        store: store, passphrase: pass,
        artifactsDir: userDataDir.appendingPathComponent("artifacts", isDirectory: true)
      )
      let panel = NSSavePanel()
      panel.nameFieldStringValue = "musemux-sync.musesync"
      if panel.runModal() == .OK, let url = panel.url {
        try data.write(to: url, options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
        notice = "已导出增量同步包（不含 Cookie/登录态）"
        emitSnapshot()
        return ["savedPath": url.path]
      }
      return ["savedPath": NSNull()]

    case "importSyncPackage":
      let pass = (args.first as? String) ?? ""
      let panel = NSOpenPanel()
      if panel.runModal() == .OK, let url = panel.url {
        let raw = try Data(contentsOf: url)
        let (nextStore, result) = try SyncEngine.importPackage(
          store: store, raw: raw, passphrase: pass,
          artifactsDir: userDataDir.appendingPathComponent("artifacts", isDirectory: true)
        )
        store = nextStore
        if activeAccountId == nil || !store.accounts.contains(where: { $0.id == activeAccountId }) {
          activeAccountId = store.accounts.first?.id
        }
        notice = result.summary
        return ["snapshot": try toJsonObj(persistAndEmit()), "result": try toJsonObj(result)]
      }
      return ["snapshot": try toJsonObj(makeSnapshot()), "result": NSNull()]

    // MARK: Memory backup （记忆备份）
    case "setMemoryBackupPassphrase":
      let pass = (args.first as? String) ?? ""
      if pass.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        memoryBackupPassphraseInMemory = nil
        notice = "已清除内存中的同步/备份口令（定时记忆备份将暂停等待口令）"
      } else {
        memoryBackupPassphraseInMemory = try MemoryBackupCore.requireBackupPassphrase(pass)
        notice = "同步/备份口令已保存在内存（不落盘，重启后需重新输入）"
      }
      let snap = persistAndEmit()
      tickMemoryBackupScheduler()
      return try toJsonObj(snap)

    case "memoryBackupNow":
      let accountId = (args.first as? String) ?? ""
      let pass = args.count > 1 ? args[1] as? String : nil
      return try toJsonObj(try startMemoryBackup(accountId: accountId, passphrase: pass))

    case "setMemoryBackupEnabled":
      let accountId = (args.first as? String) ?? ""
      let enabled = (args.count > 1 ? args[1] as? Bool : nil) ?? true
      guard let idx = store.accounts.firstIndex(where: { $0.id == accountId }) else {
        throw AppError("账号不存在")
      }
      store.accounts[idx].memoryBackupEnabled = enabled
      return try toJsonObj(persistAndEmit())

    case "deleteMemoryBackup":
      return try toJsonObj(try deleteMemoryBackup(backupId: (args.first as? String) ?? ""))

    case "previewMemoryBackup":
      let backupId = (args.first as? String) ?? ""
      let pass = args.count > 1 ? args[1] as? String : nil
      return try previewMemoryBackup(backupId: backupId, passphrase: pass)

    case "exportMemoryBackup":
      let backupId = (args.first as? String) ?? ""
      let pass = args.count > 1 ? args[1] as? String : nil
      return try exportMemoryBackup(backupId: backupId, passphrase: pass)

    case "restoreMemoryBackup":
      let payload = (args.first as? [String: Any]) ?? [:]
      return try toJsonObj(try startMemoryRestore(
        backupId: (payload["backupId"] as? String) ?? "",
        targetAccountId: (payload["targetAccountId"] as? String) ?? "",
        mode: (payload["mode"] as? String) ?? "merge",
        passphrase: payload["passphrase"] as? String))

    case "decideMemoryBackupApproval":
      let payload = (args.first as? [String: Any]) ?? [:]
      return try toJsonObj(try await decideMemoryApproval(
        jobId: (payload["jobId"] as? String) ?? "",
        decision: (payload["decision"] as? String) ?? ""))

    default:
      throw AppError("未知方法: \(method)")
    }
  }

  // MARK: - Group Chat Execution

  func eligibleMembers(for group: GroupChatRecord) -> [EligibleMember] {
    var out: [EligibleMember] = []
    for m in group.members {
      if m.kind == "muse" {
        if let acc = store.accounts.first(where: { $0.id == m.id }), acc.authState != "logged_out", accountErrors[acc.id] == nil {
          out.append(EligibleMember(key: m, alias: acc.alias))
        }
      } else if let ext = store.externalAgents.first(where: { $0.id == m.id }) {
        out.append(EligibleMember(key: m, alias: ext.name))
      }
    }
    return out
  }

  private func pickAutoChannel(group: GroupChatRecord, channel: String, eligible: [EligibleMember], excluded: [MemberKey]) throws -> EligibleMember {
    let now = nowMs()
    let cands = eligible.filter { $0.key.kind == channel && !excluded.contains($0.key) }
    guard !cands.isEmpty else { throw AppError("渠道「\(channel)」下暂无可用成员") }
    var usable: [(member: EligibleMember, cooldown: Bool, busy: Bool, eval: AccountQuotaEval, last: Int64)] = []
    for m in cands {
      var ev = AccountQuotaEval(depleted: false, stickyOk: true, tier: 3, effectiveUsedPercent: 50)
      if m.key.kind == "muse" {
        guard let acc = store.accounts.first(where: { $0.id == m.key.id }), acc.authState != "logged_out" else { continue }
        if accountBotStates[acc.id] == "needs_auth" { continue }
        ev = evaluateAccountQuota(acc)
      }
      if ev.depleted { continue }
      let k = m.key.keyId
      usable.append((m, (cooldownUntilMs[k] ?? 0) > now, busyMembers.contains(k), ev, lastAssignedMs[k] ?? 0))
    }
    guard !usable.isEmpty else { throw AppError("渠道「\(channel)」下所有账号额度已耗尽") }
    // P1: drop at/above-threshold accounts when alternatives exist.
    let threshold = store.settings.quotaAvoidThresholdPercent
    let belowThreshold = usable.filter { $0.eval.effectiveUsedPercent < threshold }
    if !belowThreshold.isEmpty { usable = belowThreshold }
    if let sticky = stickyChannelAccount["\(group.id):\(channel)"],
       let hit = usable.first(where: { $0.member.key == sticky && !$0.busy && !$0.cooldown && $0.eval.stickyOk }) {
      return hit.member
    }
    usable.sort {
      if $0.cooldown != $1.cooldown { return !$0.cooldown }
      if $0.busy != $1.busy { return !$0.busy }
      if $0.eval.tier != $1.eval.tier { return $0.eval.tier < $1.eval.tier }
      if $0.eval.effectiveUsedPercent != $1.eval.effectiveUsedPercent { return $0.eval.effectiveUsedPercent < $1.eval.effectiveUsedPercent }
      return $0.last < $1.last
    }
    return usable[0].member
  }

  /// Phase-1 quota-aware dispatch: why a muse member should not be assigned
  /// right now (nil = assignable). Only depleted / needs-auth trigger a swap.
  private func memberBlockReason(_ member: EligibleMember) -> String? {
    guard member.key.kind == "muse",
          let acc = store.accounts.first(where: { $0.id == member.key.id }) else { return nil }
    if accountBotStates[acc.id] == "needs_auth" { return "待授权" }
    let ev = evaluateAccountQuota(acc)
    if ev.depleted { return "额度耗尽" }
    // P1: avoid nearly-exhausted accounts (configurable threshold).
    let threshold = store.settings.quotaAvoidThresholdPercent
    if ev.effectiveUsedPercent >= threshold {
      return "额度已用 \(ev.effectiveUsedPercent)%≥阈值 \(threshold)%"
    }
    return nil
  }

  func isGroupRunCancelled(_ groupId: String, expectedGen: Int) -> Bool {
    Task.isCancelled || (groupRunGen[groupId] ?? 0) != expectedGen
  }

  private func trackGroupTask(groupId: String, _ work: @escaping @MainActor () async -> Void) {
    let token = UUID()
    let task = Task { @MainActor [weak self] in
      defer {
        if let self {
          self.activeGroupTasks[groupId]?.removeValue(forKey: token)
          if self.activeGroupTasks[groupId]?.isEmpty == true {
            self.activeGroupTasks.removeValue(forKey: groupId)
          }
        }
      }
      await work()
    }
    var bucket = activeGroupTasks[groupId] ?? [:]
    bucket[token] = task
    activeGroupTasks[groupId] = bucket
  }

  private func cancelGroupTasksOnly(groupId: String) {
    groupRunGen[groupId, default: 0] += 1
    if let tasks = activeGroupTasks.removeValue(forKey: groupId) {
      for (_, t) in tasks { t.cancel() }
    }
    if let g = store.groupChats.first(where: { $0.id == groupId }) {
      let museIds = Set(
        g.messages
          .filter { $0.role == "assistant" && ($0.status == "sending" || $0.status == "streaming" || $0.status == "waiting_approval") }
          .compactMap { $0.sender?.kind == "muse" ? $0.sender?.id : nil }
      )
      for accId in museIds {
        if let entry = warmPool[accId] {
          let host = entry.webView.url?.host ?? "muse.ai"
          let adapter = resolveAdapterForHost(store.siteAdapterOverrides, host: host)
          let stopJs = MuseScripts.buildStopGroupWebViewJs(adapter: adapter)
          entry.webView.evaluateJavaScript(stopJs, completionHandler: nil)
        }
      }
    }
  }

  private func stopGroupGeneration(groupId: String) -> ManagerSnapshot {
    cancelGroupTasksOnly(groupId: groupId)
    if let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) {
      for i in store.groupChats[gIdx].messages.indices {
        let st = store.groupChats[gIdx].messages[i].status
        if store.groupChats[gIdx].messages[i].role == "assistant" && (st == "queued" || st == "sending" || st == "streaming" || st == "waiting_approval") {
          store.groupChats[gIdx].messages[i].status = "stopped"
          store.groupChats[gIdx].messages[i].error = nil
          store.groupChats[gIdx].messages[i].protocolApproval = nil
        }
      }
    }
    notice = "已停止本轮群聊生成"
    return persistAndEmit()
  }

  private func saveGroupShareImage(dataUrl: String, suggestedName: String) throws -> [String: Any] {
    let trimmed = dataUrl.trimmingCharacters(in: .whitespacesAndNewlines)
    guard trimmed.lowercased().hasPrefix("data:image/png;base64,"),
          let comma = trimmed.firstIndex(of: ",") else {
      throw AppError("仅支持保存 PNG 图片")
    }
    let b64 = String(trimmed[trimmed.index(after: comma)...])
    let pngMagic: [UInt8] = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]
    guard b64.count <= 34_000_000,
          let pngData = Data(base64Encoded: b64),
          pngData.count >= 8,
          pngData.starts(with: pngMagic) else {
      throw AppError("图片数据无效、非 PNG 格式或超出大小限制")
    }
    let cleanBase = String(
      suggestedName
        .replacingOccurrences(of: #"[^a-zA-Z0-9_\-\u4e00-\u9fa5\.]+"#, with: "-", options: .regularExpression)
        .replacingOccurrences(of: #"\.{2,}"#, with: ".", options: .regularExpression)
        .trimmingCharacters(in: CharacterSet(charactersIn: ".-"))
        .prefix(80)
    )
    let fileName = cleanBase.isEmpty ? "muse-group-share.png" : (cleanBase.lowercased().hasSuffix(".png") ? cleanBase : "\(cleanBase).png")
    let panel = NSSavePanel()
    panel.allowedContentTypes = [.png]
    panel.nameFieldStringValue = fileName
    panel.canCreateDirectories = true
    if panel.runModal() == .OK, let url = panel.url {
      try pngData.write(to: url, options: .atomic)
      notice = "长图已保存至 \(url.lastPathComponent)"
      emitSnapshot()
      return ["savedPath": url.path]
    }
    return ["canceled": true]
  }

  /// Mac-local attachments keep the P1 caps (<=4, <=200MB total).
  /// Remote (phone-uploaded, already channel-validated) attachments
  /// are exempt from those caps — LAN uploads are size-unlimited and
  /// a message may carry up to 10 — so the downstream member
  /// forwarding never re-blocks or silently drops them. Path, size
  /// and sha256 verification still apply to every item.
  func validateGroupAttachments(
    _ raw: [GroupChatAttachment]?, remoteExempt: Bool = false
  ) -> [GroupChatAttachment] {
    guard let raw, !raw.isEmpty else { return [] }
    var out: [GroupChatAttachment] = []
    var total = 0
    let maxCount = remoteExempt
      ? RemoteAttachmentCore.maxCount : P1_ATTACH_MAX_COUNT
    for item in raw.prefix(maxCount) {
      let safeName = String(item.name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(120))
      // P1 large/video/file attachment: must live under artifacts/ with
      // verified size + sha256 (path traversal guard).
      if let localPath = item.localPath, !localPath.isEmpty {
        let artifactsRoot = userDataDir.appendingPathComponent("artifacts").path
        guard localPath.hasPrefix(artifactsRoot + "/"),
              FileManager.default.fileExists(atPath: localPath) else { continue }
        let attrs = try? FileManager.default.attributesOfItem(atPath: localPath)
        let size = (attrs?[.size] as? NSNumber)?.intValue ?? 0
        guard size > 0,
              remoteExempt || total + size <= P1_ATTACH_TOTAL_MAX_BYTES
        else { continue }
        guard let sha = p1Sha256HexOfFile(URL(fileURLWithPath: localPath)) else { continue }
        if let expected = item.sha256, !expected.isEmpty,
           expected.lowercased() != sha.lowercased() { continue }
        total += size
        let mime = item.mimeType.isEmpty ? p1MimeForFileName(safeName) : item.mimeType
        out.append(GroupChatAttachment(
          id: item.id.isEmpty ? UUID().uuidString.lowercased() : String(item.id.prefix(64)),
          name: safeName.isEmpty ? "file-\(out.count + 1)" : safeName,
          mimeType: mime, dataUrl: "", sizeBytes: size,
          kind: p1ClassifyKind(mimeType: mime, name: safeName),
          localPath: localPath, sha256: sha))
        continue
      }
      guard isValidGroupImageDataUrl(item.dataUrl) else { continue }
      let mime = item.mimeType.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
      let safeMime = ["image/png", "image/jpeg", "image/jpg", "image/webp", "image/gif"].contains(mime) ? mime : "image/png"
      let size = item.sizeBytes ?? (item.dataUrl.count * 3 / 4)
      guard remoteExempt || total + size <= P1_ATTACH_TOTAL_MAX_BYTES
      else { continue }
      total += size
      out.append(GroupChatAttachment(
        id: item.id.isEmpty ? UUID().uuidString.lowercased() : String(item.id.prefix(64)),
        name: safeName.isEmpty ? "image-\(out.count + 1).png" : safeName,
        mimeType: safeMime,
        dataUrl: item.dataUrl.trimmingCharacters(in: .whitespacesAndNewlines),
        sizeBytes: item.sizeBytes, kind: "image", localPath: nil, sha256: item.sha256
      ))
    }
    return out
  }

  private func effectiveGroupPrompt(content: String, quote: GroupQuoteRef?, hasAttachments: Bool) -> String {
    let base = content.trimmingCharacters(in: .whitespacesAndNewlines)
    let text = base.isEmpty && hasAttachments ? "请查看并分析附图内容。" : base
    guard let quote else { return text }
    let who = quote.senderName.trimmingCharacters(in: .whitespacesAndNewlines)
    let snip = String(quote.snippet.trimmingCharacters(in: .whitespacesAndNewlines).prefix(320))
    guard !snip.isEmpty else { return text }
    return "[引用「\(who.isEmpty ? "历史消息" : who)」的发言]\n\(snip)\n\n\(text)"
  }

  func sendGroupMessage(
    groupId: String,
    content: String,
    targetMembers: [MemberKey]?,
    autoChannels: [String]?,
    attachments rawAttachments: [GroupChatAttachment]? = nil,
    quote rawQuote: GroupQuoteRef? = nil,
    discussionRounds rawRounds: Int = 1,
    remoteAttachments: Bool = false
  ) async throws -> ManagerSnapshot {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { throw AppError("未找到群聊") }
    let attachments = validateGroupAttachments(
      rawAttachments, remoteExempt: remoteAttachments)
    // Remote attachments must never be silently dropped downstream:
    // if validation removed any, fail the send explicitly.
    if remoteAttachments, let rawAttachments,
       attachments.count != rawAttachments.count {
      throw AppError("附件校验失败（文件缺失或哈希不符），本条未发送，请重新上传附件后重试")
    }
    guard !content.isEmpty || !attachments.isEmpty else { throw AppError("发送内容不能为空") }
    let g = store.groupChats[gIdx]
    let eligible = eligibleMembers(for: g)
    guard !eligible.isEmpty else { throw AppError("当前群聊没有可用的在线成员") }
    let totalRounds = g.workflowMode == "a2a_relay" ? 1 : max(1, min(5, rawRounds))
    let cleanQuote: GroupQuoteRef? = rawQuote.flatMap { q in
      let snip = String(q.snippet.trimmingCharacters(in: .whitespacesAndNewlines).prefix(320))
      guard !snip.isEmpty else { return nil }
      return GroupQuoteRef(
        messageId: String(q.messageId.prefix(64)),
        senderName: String(q.senderName.trimmingCharacters(in: .whitespacesAndNewlines).prefix(48)),
        snippet: snip
      )
    }

    let parsed = parseAtMentions(content, eligible: eligible)
    var dispatchList: [(member: EligibleMember, autoChannel: String?)] = []
    if parsed.mentionAll {
      dispatchList = eligible.map { ($0, nil) }
    } else {
      let explicit = !parsed.keys.isEmpty ? parsed.keys : (targetMembers ?? [])
      for k in explicit {
        if let hit = eligible.first(where: { $0.key == k }), !dispatchList.contains(where: { $0.member.key == k }) {
          dispatchList.append((hit, nil))
        }
      }
      let allChannels = Array(Set((autoChannels ?? []) + parsed.channels))
      for ch in allChannels where !dispatchList.contains(where: { $0.member.key.kind == ch }) {
        let picked = try pickAutoChannel(group: g, channel: ch, eligible: eligible, excluded: dispatchList.map(\.member.key))
        lastAssignedMs[picked.key.keyId] = nowMs()
        dispatchList.append((picked, ch))
      }
      if dispatchList.isEmpty { dispatchList = eligible.map { ($0, nil) } }
    }

    // Phase-1: explicit/commander/review assignments also get quota precheck.
    // Only depleted or needs-auth members are swapped for the best same-channel
    // member, annotated on the message; ordinary failures never swap.
    var substitutionNotes: [Int: String] = [:]
    for idx in dispatchList.indices {
      let item = dispatchList[idx]
      guard let reason = memberBlockReason(item.member) else { continue }
      let excluded = dispatchList.map(\.member.key)
      let pickedCandidate = try? pickAutoChannel(group: g, channel: item.member.key.kind, eligible: eligible, excluded: excluded)
      let pickedIsBetter: Bool = {
        guard let pickedCandidate, pickedCandidate.key != item.member.key else { return false }
        if reason == "额度耗尽" || reason == "待授权" { return true }
        guard let acc = store.accounts.first(where: { $0.id == pickedCandidate.key.id }) else { return true }
        return evaluateAccountQuota(acc).effectiveUsedPercent < store.settings.quotaAvoidThresholdPercent
      }()
      if let picked = pickedCandidate, pickedIsBetter {
        substitutionNotes[idx] = "原「\(item.member.alias)」\(reason)，已换「\(picked.alias)」"
        dispatchList[idx] = (picked, item.autoChannel)
        lastAssignedMs[picked.key.keyId] = nowMs()
      } else {
        substitutionNotes[idx] = "「\(item.member.alias)」\(reason)，无可替换成员，仍派给该成员"
      }
    }

    let ts = nowMs()
    store.groupChats[gIdx].messages.append(GroupChatMessage(
      id: UUID().uuidString.lowercased(), role: "user", sender: nil, senderName: "我",
      content: content, createdAtMs: ts, status: "done", targets: dispatchList.map(\.member.key),
      error: nil, stageLabel: totalRounds >= 2 ? "托管讨论 \(totalRounds) 轮" : nil, hopDepth: 0, autoRoutedChannel: nil,
      attachments: attachments.isEmpty ? nil : attachments, quote: cleanQuote
    ))

    var jobs: [(member: EligibleMember, msgId: String, autoCh: String?)] = []
    let total = dispatchList.count
    for (idx, item) in dispatchList.enumerated() {
      var stage: String? = nil
      if g.workflowMode == "commander" && total >= 2 {
        stage = idx == 0 ? "指挥官派活" : "专家执行"
      } else if g.workflowMode == "review" && total >= 2 {
        if idx == 0 { stage = "方案初稿" }
        else if idx == total - 1 && total >= 3 { stage = "综合定稿" }
        else { stage = "交叉评审" }
      } else if totalRounds >= 2 {
        stage = "托管讨论 1/\(totalRounds)"
      }
      if let note = substitutionNotes[idx] {
        stage = stage.map { "\($0) · \(note)" } ?? note
      }
      let mid = UUID().uuidString.lowercased()
      store.groupChats[gIdx].messages.append(GroupChatMessage(
        id: mid, role: "assistant", sender: item.member.key, senderName: item.member.alias,
        content: "", createdAtMs: ts + Int64(idx + 1), status: "queued", targets: [],
        error: nil, stageLabel: stage, hopDepth: 0, autoRoutedChannel: item.autoChannel
      ))
      jobs.append((item.member, mid, item.autoChannel))
    }
    let snap = persistAndEmit()
    let runGen = groupRunGen[groupId] ?? 0
    let promptText = effectiveGroupPrompt(content: content, quote: cleanQuote, hasAttachments: !attachments.isEmpty)

    if g.workflowMode == "commander" && jobs.count >= 2 {
      trackGroupTask(groupId: groupId) { [weak self] in
        guard let self else { return }
        let round1Replies = await self.runCommanderPipeline(groupId: groupId, rawContent: promptText, jobs: jobs, attachments: attachments, expectedGen: runGen)
        if totalRounds >= 2 && !round1Replies.isEmpty && !self.isGroupRunCancelled(groupId, expectedGen: runGen) {
          await self.runExtraDiscussionRounds(groupId: groupId, rawContent: promptText, participants: jobs.map { ($0.member, $0.autoCh) }, initialReplies: round1Replies, totalRounds: totalRounds, expectedGen: runGen)
        }
      }
    } else if g.workflowMode == "review" && jobs.count >= 2 {
      trackGroupTask(groupId: groupId) { [weak self] in
        guard let self else { return }
        let round1Replies = await self.runReviewPipeline(groupId: groupId, rawContent: promptText, jobs: jobs, attachments: attachments, expectedGen: runGen)
        if totalRounds >= 2 && !round1Replies.isEmpty && !self.isGroupRunCancelled(groupId, expectedGen: runGen) {
          await self.runExtraDiscussionRounds(groupId: groupId, rawContent: promptText, participants: jobs.map { ($0.member, $0.autoCh) }, initialReplies: round1Replies, totalRounds: totalRounds, expectedGen: runGen)
        }
      }
    } else if g.workflowMode == "a2a_relay" {
      let visited = jobs.map(\.member.key)
      for job in jobs where job.member.key.kind == "muse" {
        retainGroupMember(job.member.key.keyId)
      }
      layoutWebViews()
      for job in jobs {
        trackGroupTask(groupId: groupId) { [weak self] in
          guard let self else { return }
          defer { if job.member.key.kind == "muse" { self.releaseGroupMember(job.member.key.keyId) } }
          await self.runA2aChain(groupId: groupId, member: job.member, msgId: job.msgId, rawContent: promptText, hopDepth: 0, visited: visited, autoCh: job.autoCh, attachments: attachments, expectedGen: runGen)
        }
      }
    } else {
      // Reserve all parallel Muse members upfront so sameProxyWarmLimit never evicts a peer mid-flight
      for job in jobs where job.member.key.kind == "muse" {
        retainGroupMember(job.member.key.keyId)
      }
      layoutWebViews()
      trackGroupTask(groupId: groupId) { [weak self] in
        guard let self else { return }
        defer {
          for job in jobs where job.member.key.kind == "muse" {
            self.releaseGroupMember(job.member.key.keyId)
          }
        }
        var round1Replies: [(String, String)] = []
        await withTaskGroup(of: (String, String)?.self) { tg in
          for job in jobs {
            tg.addTask { @MainActor in
              if let res = await self.runMemberTurnWithFailover(groupId: groupId, member: job.member, msgId: job.msgId, rawContent: promptText, stageInstr: nil, hopDepth: 0, autoCh: job.autoCh, attachments: attachments, expectedGen: runGen) {
                return (res.member.alias, res.reply)
              }
              return nil
            }
          }
          for await item in tg {
            if let item { round1Replies.append(item) }
          }
        }
        if totalRounds >= 2 && !round1Replies.isEmpty && !self.isGroupRunCancelled(groupId, expectedGen: runGen) {
          await self.runExtraDiscussionRounds(groupId: groupId, rawContent: promptText, participants: jobs.map { ($0.member, $0.autoCh) }, initialReplies: round1Replies, totalRounds: totalRounds, expectedGen: runGen)
        }
      }
    }
    return snap
  }

  private func retryGroupMessage(groupId: String, messageId: String) async throws -> ManagerSnapshot {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }),
          let mIdx = store.groupChats[gIdx].messages.firstIndex(where: { $0.id == messageId && $0.role == "assistant" }),
          let sender = store.groupChats[gIdx].messages[mIdx].sender else { throw AppError("未找到可重试消息") }
    let origUser = store.groupChats[gIdx].messages[..<mIdx].last(where: { $0.role == "user" })
    let userContent = origUser?.content ?? ""
    let attachments = origUser?.attachments ?? []
    guard !userContent.isEmpty || !attachments.isEmpty else { throw AppError("缺少原始提问") }
    let promptText = effectiveGroupPrompt(content: userContent, quote: origUser?.quote, hasAttachments: !attachments.isEmpty)
    let alias = store.groupChats[gIdx].messages[mIdx].senderName
    let autoCh = store.groupChats[gIdx].messages[mIdx].autoRoutedChannel
    store.groupChats[gIdx].messages[mIdx].status = "queued"
    store.groupChats[gIdx].messages[mIdx].content = ""
    store.groupChats[gIdx].messages[mIdx].error = nil
    store.groupChats[gIdx].messages[mIdx].protocolApproval = nil
    store.groupChats[gIdx].messages[mIdx].channel = nil
    let snap = persistAndEmit()
    let runGen = groupRunGen[groupId] ?? 0
    trackGroupTask(groupId: groupId) { [weak self] in
      guard let self else { return }
      _ = await self.runMemberTurnWithFailover(groupId: groupId, member: EligibleMember(key: sender, alias: alias), msgId: messageId, rawContent: promptText, stageInstr: nil, hopDepth: 0, autoCh: autoCh, attachments: attachments, expectedGen: runGen)
    }
    return snap
  }

  func updateMsg(groupId: String, msgId: String, status: String? = nil, content: String? = nil, error: String?? = nil, sender: MemberKey? = nil, senderName: String? = nil, stageLabel: String? = nil, artifacts: [GroupArtifact]? = nil, channel: String? = nil, protocolApproval: GroupApprovalRecord?? = nil, model: String?? = nil, persist: Bool = false) {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }),
          let mIdx = store.groupChats[gIdx].messages.firstIndex(where: { $0.id == msgId }) else { return }
    if let status { store.groupChats[gIdx].messages[mIdx].status = status }
    if let content { store.groupChats[gIdx].messages[mIdx].content = content }
    if let error { store.groupChats[gIdx].messages[mIdx].error = error }
    if let sender { store.groupChats[gIdx].messages[mIdx].sender = sender }
    if let senderName { store.groupChats[gIdx].messages[mIdx].senderName = senderName }
    if let stageLabel { store.groupChats[gIdx].messages[mIdx].stageLabel = stageLabel }
    if let artifacts { store.groupChats[gIdx].messages[mIdx].artifacts = artifacts }
    if let channel { store.groupChats[gIdx].messages[mIdx].channel = channel }
    if let protocolApproval { store.groupChats[gIdx].messages[mIdx].protocolApproval = protocolApproval }
    if let model { store.groupChats[gIdx].messages[mIdx].model = model }
    if persist { persistAndEmit() } else { emitSnapshot() }
  }

  private func runCommanderPipeline(
    groupId: String,
    rawContent: String,
    jobs: [(member: EligibleMember, msgId: String, autoCh: String?)],
    attachments: [GroupChatAttachment],
    expectedGen: Int
  ) async -> [(String, String)] {
    let commanderJob = jobs[0]
    let workerJobs = Array(jobs.dropFirst())
    let rolesMap: [String: String] = {
      guard let g = store.groupChats.first(where: { $0.id == groupId }) else { return [:] }
      return Dictionary(
        g.memberRoles.map { ($0.member.keyId, $0.role.trimmingCharacters(in: .whitespacesAndNewlines)) },
        uniquingKeysWith: { _, new in new }
      )
    }()
    let peers = workerJobs.map { (alias: $0.member.alias, role: rolesMap[$0.member.key.keyId] ?? "") }

    guard let planRes = await runMemberTurnWithFailover(
      groupId: groupId,
      member: commanderJob.member,
      msgId: commanderJob.msgId,
      rawContent: rawContent,
      stageInstr: buildCommanderStageInstruction(stage: "dispatch", commanderAlias: commanderJob.member.alias, peers: peers),
      hopDepth: 0,
      autoCh: commanderJob.autoCh,
      attachments: attachments,
      expectedGen: expectedGen
    ) else {
      if !isGroupRunCancelled(groupId, expectedGen: expectedGen) {
        for rest in workerJobs { updateMsg(groupId: groupId, msgId: rest.msgId, status: "error", error: .some("指挥官派活失败，专家任务已跳过"), persist: true) }
      }
      return []
    }
    guard !isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return [(planRes.member.alias, planRes.reply)] }

    for wj in workerJobs where wj.member.key.kind == "muse" {
      retainGroupMember(wj.member.key.keyId)
    }
    layoutWebViews()
    var workerResults: [(String, String)] = []
    await withTaskGroup(of: (String, String)?.self) { tg in
      for wj in workerJobs {
        let wRole = rolesMap[wj.member.key.keyId] ?? ""
        let execInstr = buildCommanderStageInstruction(
          stage: "execute",
          commanderAlias: planRes.member.alias,
          peers: peers,
          planText: planRes.reply,
          workerAlias: wj.member.alias,
          workerRole: wRole
        )
        tg.addTask { @MainActor in
          if let res = await self.runMemberTurnWithFailover(groupId: groupId, member: wj.member, msgId: wj.msgId, rawContent: rawContent, stageInstr: execInstr, hopDepth: 0, autoCh: wj.autoCh, attachments: attachments, expectedGen: expectedGen) {
            return (res.member.alias, res.reply)
          }
          return nil
        }
      }
      for await item in tg {
        if let item { workerResults.append(item) }
      }
    }
    for wj in workerJobs where wj.member.key.kind == "muse" {
      releaseGroupMember(wj.member.key.keyId)
    }

    var allReplies = [(planRes.member.alias, planRes.reply)] + workerResults
    guard !workerResults.isEmpty, !isGroupRunCancelled(groupId, expectedGen: expectedGen),
          let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else {
      return allReplies
    }

    let synthMsgId = UUID().uuidString.lowercased()
    store.groupChats[gIdx].messages.append(GroupChatMessage(
      id: synthMsgId, role: "assistant", sender: planRes.member.key, senderName: planRes.member.alias,
      content: "", createdAtMs: nowMs(), status: "queued", targets: [], error: nil,
      stageLabel: "指挥官拍板", hopDepth: 0, autoRoutedChannel: commanderJob.autoCh
    ))
    persistAndEmit()
    let synthInstr = buildCommanderStageInstruction(
      stage: "synthesize",
      commanderAlias: planRes.member.alias,
      peers: peers,
      planText: planRes.reply,
      workerResults: workerResults
    )
    if let synthRes = await runMemberTurnWithFailover(groupId: groupId, member: planRes.member, msgId: synthMsgId, rawContent: rawContent, stageInstr: synthInstr, hopDepth: 0, autoCh: commanderJob.autoCh, attachments: [], expectedGen: expectedGen) {
      allReplies.append((synthRes.member.alias, synthRes.reply))
    }
    return allReplies
  }

  private func runExtraDiscussionRounds(
    groupId: String,
    rawContent: String,
    participants: [(member: EligibleMember, autoCh: String?)],
    initialReplies: [(String, String)],
    totalRounds: Int,
    expectedGen: Int
  ) async {
    var prevReplies = initialReplies
    guard totalRounds >= 2, !participants.isEmpty else { return }
    for roundIdx in 2...totalRounds {
      guard !isGroupRunCancelled(groupId, expectedGen: expectedGen), !prevReplies.isEmpty else { break }
      guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { break }
      var roundJobs: [(member: EligibleMember, msgId: String, autoCh: String?)] = []
      let baseTs = nowMs()
      for (i, p) in participants.enumerated() {
        let mid = UUID().uuidString.lowercased()
        store.groupChats[gIdx].messages.append(GroupChatMessage(
          id: mid, role: "assistant", sender: p.member.key, senderName: p.member.alias,
          content: "", createdAtMs: baseTs + Int64(i), status: "queued", targets: [], error: nil,
          stageLabel: "托管讨论 \(roundIdx)/\(totalRounds)", hopDepth: 0, autoRoutedChannel: p.autoCh
        ))
        roundJobs.append((p.member, mid, p.autoCh))
      }
      persistAndEmit()

      for job in roundJobs where job.member.key.kind == "muse" {
        retainGroupMember(job.member.key.keyId)
      }
      layoutWebViews()
      var nextReplies: [(String, String)] = []
      await withTaskGroup(of: (String, String)?.self) { tg in
        for job in roundJobs {
          let instr = buildDiscussionRoundInstruction(roundIndex: roundIdx, totalRounds: totalRounds, memberAlias: job.member.alias, prevRoundReplies: prevReplies)
          tg.addTask { @MainActor in
            if let res = await self.runMemberTurnWithFailover(groupId: groupId, member: job.member, msgId: job.msgId, rawContent: rawContent, stageInstr: instr, hopDepth: 0, autoCh: job.autoCh, attachments: [], expectedGen: expectedGen) {
              return (res.member.alias, res.reply)
            }
            return nil
          }
        }
        for await item in tg {
          if let item { nextReplies.append(item) }
        }
      }
      for job in roundJobs where job.member.key.kind == "muse" {
        releaseGroupMember(job.member.key.keyId)
      }
      prevReplies = nextReplies
    }
  }

  private func runReviewPipeline(groupId: String, rawContent: String, jobs: [(member: EligibleMember, msgId: String, autoCh: String?)], attachments: [GroupChatAttachment], expectedGen: Int) async -> [(String, String)] {
    let draftJob = jobs[0]
    guard let draftRes = await runMemberTurnWithFailover(
      groupId: groupId, member: draftJob.member, msgId: draftJob.msgId, rawContent: rawContent,
      stageInstr: buildReviewStageInstruction(stage: "draft", draftText: "", draftAuthor: draftJob.member.alias),
      hopDepth: 0, autoCh: draftJob.autoCh, attachments: attachments, expectedGen: expectedGen
    ) else {
      if !isGroupRunCancelled(groupId, expectedGen: expectedGen) {
        for rest in jobs.dropFirst() { updateMsg(groupId: groupId, msgId: rest.msgId, status: "error", error: .some("初稿失败，评审已跳过"), persist: true) }
      }
      return []
    }
    var collected = [(draftRes.member.alias, draftRes.reply)]
    guard !isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return collected }
    let hasSynth = jobs.count >= 3
    let critiqueJobs = hasSynth ? Array(jobs[1..<(jobs.count - 1)]) : Array(jobs[1...])
    let critInstr = buildReviewStageInstruction(stage: "critique", draftText: draftRes.reply, draftAuthor: draftRes.member.alias)
    var critiques: [(String, String)] = []
    for cj in critiqueJobs {
      if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return collected }
      if let res = await runMemberTurnWithFailover(groupId: groupId, member: cj.member, msgId: cj.msgId, rawContent: rawContent, stageInstr: critInstr, hopDepth: 0, autoCh: cj.autoCh, attachments: attachments, expectedGen: expectedGen) {
        critiques.append((res.member.alias, res.reply))
        collected.append((res.member.alias, res.reply))
      }
    }
    if hasSynth, !isGroupRunCancelled(groupId, expectedGen: expectedGen), let synthJob = jobs.last {
      let synthInstr = buildReviewStageInstruction(stage: "synthesis", draftText: draftRes.reply, draftAuthor: draftRes.member.alias, critiques: critiques)
      if let synthRes = await runMemberTurnWithFailover(groupId: groupId, member: synthJob.member, msgId: synthJob.msgId, rawContent: rawContent, stageInstr: synthInstr, hopDepth: 0, autoCh: synthJob.autoCh, attachments: [], expectedGen: expectedGen) {
        collected.append((synthRes.member.alias, synthRes.reply))
      }
    }
    return collected
  }

  private func runA2aChain(groupId: String, member: EligibleMember, msgId: String, rawContent: String, hopDepth: Int, visited: [MemberKey], autoCh: String?, attachments: [GroupChatAttachment], expectedGen: Int) async {
    guard !isGroupRunCancelled(groupId, expectedGen: expectedGen),
          let res = await runMemberTurnWithFailover(groupId: groupId, member: member, msgId: msgId, rawContent: rawContent, stageInstr: nil, hopDepth: hopDepth, autoCh: autoCh, attachments: hopDepth == 0 ? attachments : [], expectedGen: expectedGen),
          !isGroupRunCancelled(groupId, expectedGen: expectedGen),
          let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }),
          hopDepth < store.groupChats[gIdx].maxRelayHops else { return }
    let eligible = eligibleMembers(for: store.groupChats[gIdx])
    let parsed = parseAtMentions(res.reply, eligible: eligible)
    let nextKeys = parsed.keys.filter { !visited.contains($0) }.prefix(2)
    for nk in nextKeys {
      guard !isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return }
      guard let curIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { return }
      guard let nextM = eligible.first(where: { $0.key == nk }) else { continue }
      let nextMsgId = UUID().uuidString.lowercased()
      store.groupChats[curIdx].messages.append(GroupChatMessage(
        id: nextMsgId, role: "assistant", sender: nextM.key, senderName: nextM.alias,
        content: "", createdAtMs: nowMs(), status: "queued", targets: [], error: nil,
        stageLabel: "A2A 接力 #\(hopDepth + 1)", hopDepth: hopDepth + 1, autoRoutedChannel: nil
      ))
      persistAndEmit()
      let handoff = "前序成员「\(res.member.alias)」向你接力：\n---\n\(res.reply.prefix(3200))\n---\n原始问题：\(rawContent)"
      await runA2aChain(groupId: groupId, member: nextM, msgId: nextMsgId, rawContent: handoff, hopDepth: hopDepth + 1, visited: visited + [nk], autoCh: nil, attachments: [], expectedGen: expectedGen)
    }
  }

  private func runMemberTurnWithFailover(groupId: String, member: EligibleMember, msgId: String, rawContent: String, stageInstr: String?, hopDepth: Int, autoCh: String?, attachments: [GroupChatAttachment], expectedGen: Int) async -> (member: EligibleMember, reply: String)? {
    if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return nil }
    let first = await runSingleMemberTurn(groupId: groupId, member: member, msgId: msgId, rawContent: rawContent, stageInstr: stageInstr, hopDepth: hopDepth, attachments: attachments, expectedGen: expectedGen)
    if let reply = first.reply {
      stickyChannelAccount["\(groupId):\(member.key.kind)"] = member.key
      cooldownUntilMs.removeValue(forKey: member.key.keyId)
      return (member, reply)
    }
    if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return nil }
    if first.failKind != "waiting_approval" && first.failKind != "needs_auth" {
      cooldownUntilMs[member.key.keyId] = nowMs() + AUTO_ROUTE_COOLDOWN_MS
    }
    // Phase-1 policy: swap only when the member was blocked before anything
    // was sent (depleted / needs-auth / logged-out). Ordinary failures and
    // unknown send outcomes never re-send through another member, so a task
    // can never be generated twice. (WaitingApproval suspend/resume semantics
    // adapted from ldjx7/multi-agent-account-manager, Apache-2.0.)
    guard first.failKind == "pre_send_blocked",
          let g = store.groupChats.first(where: { $0.id == groupId }),
          let nextM = try? pickAutoChannel(group: g, channel: member.key.kind, eligible: eligibleMembers(for: g), excluded: [member.key]) else { return nil }
    lastAssignedMs[nextM.key.keyId] = nowMs()
    let prevStage = store.groupChats.first(where: { $0.id == groupId })?.messages.first(where: { $0.id == msgId })?.stageLabel
    let note = "原「\(member.alias)」待授权/额度耗尽，已换「\(nextM.alias)」"
    updateMsg(groupId: groupId, msgId: msgId, status: "queued", content: "", error: .some(nil), sender: nextM.key, senderName: nextM.alias, stageLabel: prevStage.map { "\($0) · \(note)" } ?? note, persist: true)
    let second = await runSingleMemberTurn(groupId: groupId, member: nextM, msgId: msgId, rawContent: rawContent, stageInstr: stageInstr, hopDepth: hopDepth, attachments: attachments, expectedGen: expectedGen)
    if let reply2 = second.reply {
      stickyChannelAccount["\(groupId):\(nextM.key.kind)"] = nextM.key
      return (nextM, reply2)
    }
    return nil
  }

  private func retainGroupMember(_ busyKey: String) {
    inFlightGroupCounts[busyKey, default: 0] += 1
    busyMembers.insert(busyKey)
  }

  private func releaseGroupMember(_ busyKey: String) {
    let next = (inFlightGroupCounts[busyKey] ?? 1) - 1
    if next <= 0 {
      inFlightGroupCounts.removeValue(forKey: busyKey)
      busyMembers.remove(busyKey)
    } else {
      inFlightGroupCounts[busyKey] = next
    }
    layoutWebViews()
  }

  private func wakeAndSettleGroupWebView(_ entry: WarmMuseView) async {
    let evalWake: () async -> Bool = {
      guard let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.wakeGroupWebViewJs)) as? String,
            let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] else { return false }
      return (obj["connecting"] as? Bool) == true
    }
    let connecting = await evalWake()
    try? await Task.sleep(nanoseconds: 380_000_000)
    if connecting {
      for _ in 0..<7 {
        if Task.isCancelled { return }
        try? await Task.sleep(nanoseconds: 450_000_000)
        if !(await evalWake()) { break }
      }
    }
  }


  // MARK: - Phase-2 group thread binding / incremental context / artifacts

  private func isThreadUrlString(_ urlStr: String, adapter: SiteAdapterConfig) -> Bool {
    let lower = urlStr.lowercased()
    if lower.contains("/login") || lower.contains("/auth") || lower.contains("/signin") { return false }
    return adapter.threadUrlPatterns.contains { !$0.isEmpty && lower.contains($0.lowercased()) }
  }

  private func setThreadBinding(groupId: String, member: MemberKey, url: String?) {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { return }
    store.groupChats[gIdx].threadBindings.removeAll { $0.member == member }
    if let url, !url.isEmpty {
      store.groupChats[gIdx].threadBindings.append(
        GroupThreadBinding(member: member, threadUrl: url, updatedAtMs: nowMs()))
    }
 persistAndEmit()
}

/// A real dedicated-thread path. "/thread/new" is only the placeholder
/// shown before the server assigns an id — binding to it (the old bug)
/// makes every later dispatch open another fresh unnamed chat.
private func isRealThreadPath(_ path: String) -> Bool {
!path.isEmpty && path != "/" && path != "/thread/new"
&& !path.lowercased().contains("/login")
}

/// Capture the current real thread URL as this group's binding as soon
/// as it appears (during polling, not only on done), so a later stall
/// or timeout does not lose the dedicated thread.
@discardableResult
private func captureThreadBinding(groupId: String, member: MemberKey, entry: WarmMuseView, reason: String) -> Bool {
guard let url = entry.webView.url, isRealThreadPath(url.path) else { return false}
let existing = store.groupChats.first(where: { $0.id == groupId})?
.threadBindings.first(where: { $0.member == member})?.threadUrl
if existing != url.absoluteString {
setThreadBinding(groupId: groupId, member: member, url: url.absoluteString)
phase2Log("thread binding captured reason=\(reason) group=\(groupId) member=\(member.keyId) path=\(url.path)")
}
return true
}

/// Best-effort rename of the just-created dedicated side chat to a
/// clear title (e.g. "Switcher群聊·示例群") via the page's rename
/// affordance. Only acts when exactly one rename control is visible
/// (ambiguous lists are left alone); failure never blocks dispatch
/// and is logged structurally.
private func attemptRenameThreadTitle(entry: WarmMuseView, title: String, groupId: String, member: MemberKey) async {
let clickJs = #"""
(() => {
try {
const clean = (s) => String(s || '').replace(/\s+/g, ' ').trim();
const vis = (el) => { const r = el.getBoundingClientRect(); return r.width >= 12 && r.height >= 12;};
const RE = /(重命名|改名|rename)/i;
const els = Array.from(document.querySelectorAll(
'button, a, [role="button"], [role="menuitem"], [aria-label], [title]')).filter(vis);
const label = (el) => clean(el.getAttribute('aria-label') || el.getAttribute('title') || el.innerText || '');
const hits = els.filter((el) => RE.test(label(el)) && label(el).length <= 24);
if (hits.length === 0) return JSON.stringify({ kind: 'no-rename-control'});
if (hits.length > 1) return JSON.stringify({ kind: 'ambiguous-' + hits.length});
hits[0].click();
return JSON.stringify({ kind: 'clicked'});
} catch (e) { return JSON.stringify({ kind: 'error'});}
})();
"""#
var kind = "eval-failed"
if let raw = (try? await entry.webView.evaluateJavaScript(clickJs)) as? String,
let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
let k = obj["kind"] as? String { kind = k}
guard kind == "clicked" else {
phase2Log("thread rename skipped kind=\(kind) group=\(groupId) member=\(member.keyId)")
return
}
try? await Task.sleep(nanoseconds: 700_000_000)
let titleJson = MuseScripts.jsonString(title)
let fillJs = """
(() => {
try {
const title = \(titleJson);
const vis = (el) => { const r = el.getBoundingClientRect(); return r.width >= 60 && r.height >= 16;};
const inputs = Array.from(document.querySelectorAll('input, textarea, [contenteditable="true"]'))
.filter((el) => vis(el) && !el.disabled && !el.readOnly);
const scored = inputs.map((el) => {
const hint = ((el.getAttribute('placeholder') || '') + ' ' + (el.getAttribute('aria-label') || '')).toLowerCase();
let s = 0;
if (/标题|名称|title|name/.test(hint)) s += 3;
if ((el.value || el.innerText || '').trim()) s += 1;
return { el, s};
}).sort((a, b) => b.s - a.s);
const target = scored.length && scored[0].s > 0? scored[0].el: null;
if (!target) return JSON.stringify({ kind: 'no-title-input'});
target.focus();
if ('value' in target) {
const proto = target.tagName === 'TEXTAREA'? HTMLTextAreaElement.prototype: HTMLInputElement.prototype;
const setter = Object.getOwnPropertyDescriptor(proto, 'value');
if (setter && setter.set) setter.set.call(target, title); else target.value = title;
} else { target.innerText = title;}
target.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertText', data: title}));
target.dispatchEvent(new Event('change', { bubbles: true}));
const clean = (s) => String(s || '').replace(/\\s+/g, ' ').trim();
const btns = Array.from(document.querySelectorAll('button, [role="button"]')).filter(vis);
const ok = btns.filter((b) => /^(保存|确定|完成|save|ok|done)$/i.test(clean(b.innerText || b.getAttribute('aria-label') || '')))
.sort((a, b) => (a.getBoundingClientRect().width * a.getBoundingClientRect().height)
- (b.getBoundingClientRect().width * b.getBoundingClientRect().height))[0];
if (ok) { ok.click(); return JSON.stringify({ kind: 'renamed-confirm'});}
target.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true, cancelable: true}));
target.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true}));
return JSON.stringify({ kind: 'renamed-enter'});
} catch (e) { return JSON.stringify({ kind: 'error'});}
})();
"""
var kind2 = "eval-failed"
if let raw = (try? await entry.webView.evaluateJavaScript(fillJs)) as? String,
let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
let k = obj["kind"] as? String { kind2 = k}
phase2Log("thread rename result kind=\(kind2) group=\(groupId) member=\(member.keyId)")
}

/// Wait until a composer is present (or a login wall is detected).
  /// Returns "composer" | "login" | "timeout".
  private func waitForComposer(entry: WarmMuseView, adapter: SiteAdapterConfig, timeoutSec: Double) async -> String {
    let selJson = MuseScripts.jsonString(adapter.composerSelectors)
    let js = """
    (() => {
      try {
        const sels = \(selJson);
        for (const sel of sels) {
          try {
            const els = Array.from(document.querySelectorAll(sel)).filter((el) => {
              const r = el.getBoundingClientRect();
              return r.width >= 80 && r.height >= 16 && !el.disabled;
            });
            if (els.length > 0) return JSON.stringify({ state: 'composer', url: location.href });
          } catch (_) {}
        }
        const href = location.href.toLowerCase();
        const bodyTxt = (document.body && document.body.innerText) ? document.body.innerText.slice(0, 2000) : '';
        if (/\\/login|\\/auth|\\/signin/.test(href) || /登录以继续|sign in to continue|log in to continue/i.test(bodyTxt)) {
          return JSON.stringify({ state: 'login', url: location.href });
        }
        return JSON.stringify({ state: 'waiting', url: location.href });
      } catch (e) { return JSON.stringify({ state: 'waiting', url: location.href }); }
    })();
    """
    let deadline = Date().addingTimeInterval(timeoutSec)
    while Date() < deadline {
      if let raw = (try? await entry.webView.evaluateJavaScript(js)) as? String,
         let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
         let state = obj["state"] as? String, state != "waiting" {
        return state
      }
      try? await Task.sleep(nanoseconds: 450_000_000)
    }
    return "timeout"
  }


  /// Phase-2 structured log: NSLog alone is not retrievable over SSH,
  /// so also append to Application Support/MuseSwitcher/phase2.log.
  /// Structural fields only — never chat content or credentials.
  func phase2Log(_ line: String) {
    NSLog("[phase2] %@", line)
    let url = userDataDir.appendingPathComponent("phase2.log")
    let stamp = ISO8601DateFormatter().string(from: Date())
    let data = Data("\(stamp) [phase2] \(line)\n".utf8)
    if let fh = try? FileHandle(forWritingTo: url) {
      defer { try? fh.close() }
      _ = try? fh.seekToEnd()
      try? fh.write(contentsOf: data)
    } else {
      try? data.write(to: url)
      try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url.path)
    }
  }

  /// Probe page state for thread establishment: url path, composer
  /// presence, and visible history message count (structural only).
  private func probeThreadState(entry: WarmMuseView, adapter: SiteAdapterConfig) async -> (path: String, composer: Bool, history: Int, login: Bool) {
    let selJson = MuseScripts.jsonString(adapter.composerSelectors)
    let histJson = MuseScripts.jsonString(adapter.assistantMessageSelectors + ["[data-message-author-role=\"user\"]"])
    let js = """
    (() => {
      try {
        const vis = (el) => { const r = el.getBoundingClientRect(); return r.width >= 40 && r.height >= 12; };
        let composer = false;
        for (const sel of \(selJson)) {
          try { if (Array.from(document.querySelectorAll(sel)).some((el) => vis(el) && !el.disabled)) { composer = true; break; } } catch (_) {}
        }
        let history = 0;
        for (const sel of \(histJson)) {
          try { history = Math.max(history, Array.from(document.querySelectorAll(sel)).filter(vis).length); } catch (_) {}
        }
        const href = location.href.toLowerCase();
        return JSON.stringify({ path: location.pathname || '/', composer, history,
          login: href.includes("/login") || href.includes("/auth") || href.includes("/signin") });
      } catch (e) { return JSON.stringify({ path: location.pathname || '/', composer: false, history: -1, login: false }); }
    })();
    """
    guard let raw = (try? await entry.webView.evaluateJavaScript(js)) as? String,
          let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] else {
      return ("/", false, -1, false)
    }
    return ((obj["path"] as? String) ?? "/",
            (obj["composer"] as? Bool) ?? false,
            (obj["history"] as? Int) ?? -1,
            (obj["login"] as? Bool) ?? false)
  }

  /// Click the "new side chat" affordance (opening the side-chat panel
  /// first if needed). Returns (clickedNew, kind, candidateLabels).
  /// Matching is contains-based over aria-label/title/text of many
  /// element kinds; candidate labels (button text only, truncated)
  /// are returned for structured logging when nothing matches.
  private func clickNewSideChat(entry: WarmMuseView) async -> (Bool, String, [String]) {
    let js = #"""
    (() => {
      try {
        const clean = (s) => String(s || '').replace(/\s+/g, ' ').trim();
        const vis = (el) => { const r = el.getBoundingClientRect(); return r.width >= 12 && r.height >= 12 && r.bottom > 0 && r.right > 0; };
        const NEW_RE = /(新建旁聊|新旁聊|开始旁聊|发起旁聊|新建对话|新对话|创建旁聊|new\s*side\s*chat|new\s*thread|new\s*chat|start\s*(a\s*)?side\s*chat)/i;
        const SIDE_RE = /(旁聊|子对话|侧边对话|side\s*chats?|side\s*threads?)/i;
        const els = Array.from(document.querySelectorAll(
          'button, a, [role="button"], [role="tab"], [role="menuitem"], [role="link"], summary, div[tabindex], span[tabindex], [aria-label], [title]')).filter(vis);
        const label = (el) => clean(el.getAttribute('aria-label') || el.getAttribute('title') || el.innerText || el.textContent || '');
        const seen = new Set(); const cands = [];
        for (const el of els) {
          const l = label(el).slice(0, 40);
          if (l && !seen.has(l)) { seen.add(l); if (cands.length < 60) cands.push(l); }
        }
        // Prefer the smallest element whose label matches (avoid containers).
        const bySize = (a, b) => {
          const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
          return (ra.width * ra.height) - (rb.width * rb.height);
        };
        const fresh = els.filter((el) => NEW_RE.test(label(el))).sort(bySize)[0];
        if (fresh) { fresh.click(); return JSON.stringify({ clicked: true, kind: 'new', label: label(fresh).slice(0, 40), cands }); }
        const panel = els.filter((el) => SIDE_RE.test(label(el)) && !NEW_RE.test(label(el))).sort(bySize)[0];
        if (panel && panel.getAttribute('aria-expanded') !== 'true') {
          panel.click(); return JSON.stringify({ clicked: false, kind: 'panel', label: label(panel).slice(0, 40), cands });
        }
        return JSON.stringify({ clicked: false, kind: panel ? 'panel-open' : 'none', cands });
      } catch (e) { return JSON.stringify({ clicked: false, kind: 'error', cands: [] }); }
    })();
    """#
    guard let raw = (try? await entry.webView.evaluateJavaScript(js)) as? String,
          let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] else {
      return (false, "eval-failed", [])
    }
    let cands = (obj["cands"] as? [String]) ?? []
    let kind = (obj["kind"] as? String) ?? "unknown"
    if let lbl = obj["label"] as? String, !lbl.isEmpty {
      return ((obj["clicked"] as? Bool) == true, kind + ":" + lbl, cands)
    }
    return ((obj["clicked"] as? Bool) == true, kind, cands)
  }

  /// Phase-2 ① (fixed): establish this group's dedicated thread before
  /// dispatch — foreground included; no cross-talk outranks not
  /// disturbing the page. Returns (threadUrlForFingerprint,
  /// bindAfterTurn, established). When established is false the caller
  /// must NOT send: landing in an existing/manual chat is exactly the
  /// cross-talk failure this prevents.
 private func navigateToGroupThread(groupId: String, member: EligibleMember, entry: WarmMuseView, adapter: SiteAdapterConfig) async -> (String?, Bool, Bool, Bool) {
    let binding = store.groupChats.first(where: { $0.id == groupId })?
      .threadBindings.first(where: { $0.member == member.key })?.threadUrl
 let before = await probeThreadState(entry: entry, adapter: adapter)
if before.login { return (nil, false, false, false)}

if let binding, URL(string: binding)?.path == "/thread/new" {
phase2Log("placeholder binding discarded group=\(groupId) member=\(member.key.keyId)")
setThreadBinding(groupId: groupId, member: member.key, url: nil)
} else if let binding,!binding.isEmpty, let bindUrl = URL(string: binding) {
if entry.webView.url?.path == bindUrl.path && before.composer {
return (binding, true, true, false)
}
      entry.ready = false
      entry.webView.load(URLRequest(url: bindUrl))
      let deadline = Date().addingTimeInterval(20)
      while Date() < deadline {
        try? await Task.sleep(nanoseconds: 450_000_000)
        let st = await probeThreadState(entry: entry, adapter: adapter)
 if st.login { return (nil, false, false, false)}
if st.composer && st.path == bindUrl.path {
NSLog("[phase2] thread binding landed group=%@ member=%@", groupId, member.key.keyId)
return (binding, true, true, false)
}
      }
      NSLog("[phase2] thread binding invalid, rebuilding group=%@ member=%@", groupId, member.key.keyId)
      setThreadBinding(groupId: groupId, member: member.key, url: nil)
    }

    // No (valid) binding: create a brand-new side chat. Loading the site
    // root is NOT a new conversation (it is the main chat) — that was
    // the cross-talk bug. Retry clicking until the page is loaded and a
    // fresh conversation is verified; a single click attempt on a
    // still-loading/suspended warm view was the next failure mode.
    var clicked = false
    var lastKind = "init"
    var lastCands: [String] = []
    var attempts = 0
    let deadline = Date().addingTimeInterval(25)
    while Date() < deadline {
 let st = await probeThreadState(entry: entry, adapter: adapter)
if st.login { return (nil, false, false, false)}
if st.composer {
        let movedOffRoot = st.path != "/" && st.path != before.path
        let historyDropped = clicked && before.history > 0 && st.history >= 0 && st.history < before.history
        let freshEmpty = clicked && st.history == 0
        if movedOffRoot || historyDropped || freshEmpty {
          phase2Log("dedicated thread established group=\(groupId) member=\(member.key.keyId) path=\(st.path) history=\(st.history) attempts=\(attempts) kind=\(lastKind)")
 return (entry.webView.url?.absoluteString, true, true, true)
        }
        // Not established yet: (re)try the new-side-chat control.
        attempts += 1
        let (didClick, kind, cands) = await clickNewSideChat(entry: entry)
        lastKind = kind
        if !cands.isEmpty { lastCands = cands }
        if didClick { clicked = true }
        phase2Log("new side chat attempt=\(attempts) clicked=\(didClick) kind=\(kind) group=\(groupId) member=\(member.key.keyId) path=\(st.path) history=\(st.history) composer=\(st.composer)")
      }
      try? await Task.sleep(nanoseconds: 900_000_000)
    }
    phase2Log("dedicated thread NOT established group=\(groupId) member=\(member.key.keyId) clicked=\(clicked) attempts=\(attempts) lastKind=\(lastKind) beforePath=\(before.path) beforeHistory=\(before.history) candidates=\(lastCands.joined(separator: " | "))")
 return (nil, false, false, false)
}

/// Phase-2 ③: other members' completed replies this member has not seen.
  func unseenIncrementalContext(group: GroupChatRecord, member: EligibleMember, currentMsgId: String) -> (text: String, ids: [String]) {
    let delivered = Set(group.contextDelivery.first(where: { $0.member == member.key })?.deliveredMessageIds ?? [])
    let unseen = group.messages.filter {
      $0.role == "assistant" && $0.status == "done" && $0.id != currentMsgId
        && $0.sender != member.key && !delivered.contains($0.id)
        && !$0.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
    let picked = Array(unseen.suffix(6))
    guard !picked.isEmpty else { return ("", []) }
    var lines: [String] = []
    var total = 0
    for m in picked {
      let snip = String(m.content.prefix(800))
      let line = "【\(m.senderName)】\(snip)"
      if total + line.count > 3200 { break }
      lines.append(line)
      total += line.count
    }
    return (lines.joined(separator: "\n\n"), picked.map(\.id))
  }

  /// P1: brief segment still owed to this member ("" when up to date).
  func briefSegmentFor(group: GroupChatRecord, member: MemberKey) -> String {
    let ack = group.briefAcks.first(where: { $0.member == member })?.version
      ?? group.contextDelivery.first(where: { $0.member == member })?.briefVersion
      ?? 0
    return briefDeliverySegment(brief: group.brief, ackVersion: ack)
  }

  func markContextDelivered(groupId: String, member: MemberKey, ids: [String], fingerprint: String) {
    guard let gIdx = store.groupChats.firstIndex(where: { $0.id == groupId }) else { return }
    // P1: delivery acknowledges the current brief version for this member.
    if let brief = store.groupChats[gIdx].brief {
      if let aIdx = store.groupChats[gIdx].briefAcks.firstIndex(where: { $0.member == member }) {
        store.groupChats[gIdx].briefAcks[aIdx].version = brief.version
        store.groupChats[gIdx].briefAcks[aIdx].updatedAtMs = nowMs()
      } else {
        store.groupChats[gIdx].briefAcks.append(
          GroupBriefAck(member: member, version: brief.version, updatedAtMs: nowMs()))
      }
    }
    var delivery = store.groupChats[gIdx].contextDelivery
    if let idx = delivery.firstIndex(where: { $0.member == member }) {
      var merged = delivery[idx].deliveredMessageIds
      for id in ids where !merged.contains(id) { merged.append(id) }
      delivery[idx].deliveredMessageIds = Array(merged.suffix(300))
      delivery[idx].fingerprint = fingerprint
      delivery[idx].updatedAtMs = nowMs()
      delivery[idx].briefVersion = store.groupChats[gIdx].brief?.version ?? delivery[idx].briefVersion
    } else {
      delivery.append(GroupContextDelivery(
        member: member, deliveredMessageIds: Array(ids.suffix(300)),
        fingerprint: fingerprint, updatedAtMs: nowMs()))
    }
    store.groupChats[gIdx].contextDelivery = delivery
    persistAndEmit()
  }

  /// Phase-2 ②: download generated images (page-session fetch first, plain
  /// HTTPS fallback), persist under Application Support/MuseSwitcher/
  /// artifacts with caps, and attach to the group message. Rendering uses
  /// an embedded dataUrl when small enough; URL kept as fallback.
  private func storeGroupArtifacts(groupId: String, msgId: String, entry: WarmMuseView, imageUrls: [String]) async {
    let urls = Array(imageUrls.prefix(4))
    guard !urls.isEmpty else { return }
    var fetched: [String: (dataUrl: String, mime: String, size: Int)] = [:]
    let fetchJs = MuseScripts.buildGroupArtifactFetchJs(urls: urls)
    if let raw = try? await entry.webView.callAsyncJavaScript(fetchJs, arguments: [:], in: nil, contentWorld: .page) as? String,
       let arr = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [[String: Any]] {
      for item in arr {
        guard let u = item["url"] as? String, let d = item["dataUrl"] as? String, !d.isEmpty else { continue }
        fetched[u] = (d, (item["mime"] as? String) ?? "", (item["size"] as? Int) ?? 0)
      }
    }
    let artifactsDir = userDataDir.appendingPathComponent("artifacts", isDirectory: true)
    try? FileManager.default.createDirectory(at: artifactsDir, withIntermediateDirectories: true)
    var artifacts: [GroupArtifact] = []
    for urlStr in urls {
      var dataUrl: String? = fetched[urlStr]?.dataUrl
      var mime: String? = fetched[urlStr]?.mime
      var size: Int? = fetched[urlStr]?.size
      var data: Data? = nil
      if let d = dataUrl, let comma = d.firstIndex(of: ",") {
        data = Data(base64Encoded: String(d[d.index(after: comma)...]))
      }
      if data == nil, let url = URL(string: urlStr), url.scheme == "https" {
        // Signed-URL fallback without account cookies.
        var req = URLRequest(url: url)
        req.timeoutInterval = 20
        if let (d, resp) = try? await URLSession.shared.data(for: req),
           d.count <= 3 * 1024 * 1024,
           ((resp as? HTTPURLResponse)?.statusCode ?? 0) == 200 {
          data = d
          size = d.count
          mime = resp.mimeType
          if d.count <= 1_500_000 {
            dataUrl = "data:\(mime ?? "image/png");base64,\(d.base64EncodedString())"
          }
        }
      }
      var localPath: String? = nil
      if let data {
        let ext = (mime ?? "").contains("jpeg") || (mime ?? "").contains("jpg") ? "jpg"
          : (mime ?? "").contains("webp") ? "webp" : (mime ?? "").contains("gif") ? "gif" : "png"
        let fileUrl = artifactsDir.appendingPathComponent("\(msgId)-\(artifacts.count).\(ext)")
        if (try? data.write(to: fileUrl, options: .atomic)) != nil {
          localPath = fileUrl.path
          try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: fileUrl.path)
        }
        if data.count > 1_500_000 { dataUrl = nil }
      }
      artifacts.append(GroupArtifact(
        id: "art_\(UUID().uuidString.prefix(8))", kind: "image",
        url: urlStr.hasPrefix("data:") ? nil : urlStr,
        localPath: localPath, dataUrl: dataUrl, mimeType: mime,
        sizeBytes: size, createdAtMs: nowMs()))
    }
    // Cap artifact storage: keep newest 200 files.
    if let files = try? FileManager.default.contentsOfDirectory(
      at: artifactsDir, includingPropertiesForKeys: [.contentModificationDateKey]) {
      let sorted = files.sorted {
        let a = (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
        let b = (try? $1.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
        return a > b
      }
      for old in sorted.dropFirst(200) { try? FileManager.default.removeItem(at: old) }
    }
    NSLog("[phase2] artifacts stored group=%@ count=%d local=%d", groupId, artifacts.count,
          artifacts.filter { $0.localPath != nil }.count)
    updateMsg(groupId: groupId, msgId: msgId, artifacts: artifacts, persist: true)
  }

  private func runSingleMemberTurn(groupId: String, member: EligibleMember, msgId: String, rawContent: String, stageInstr: String?, hopDepth: Int, attachments: [GroupChatAttachment], expectedGen: Int) async -> (reply: String?, failKind: String?) {
    guard !isGroupRunCancelled(groupId, expectedGen: expectedGen),
          let g = store.groupChats.first(where: { $0.id == groupId }) else { return (nil, nil) }
    let busyKey = member.key.keyId
    retainGroupMember(busyKey)
    layoutWebViews()
    defer { releaseGroupMember(busyKey) }

    // Serialize turns targeting the exact same account so two prompts never collide in one tab
    while activeMemberTurns.contains(busyKey) {
      if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
      try? await Task.sleep(nanoseconds: 250_000_000)
    }
    if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
    activeMemberTurns.insert(busyKey)
    defer { activeMemberTurns.remove(busyKey) }

    let eligible = eligibleMembers(for: g)
    let syncKey = "\(groupId)|\(busyKey)"
    // Phase-2 ③: incremental unseen replies (skipped when a stage
    // instruction already carries plan/results to avoid duplication).
    let incremental = (stageInstr == nil)
      ? unseenIncrementalContext(group: g, member: member, currentMsgId: msgId)
      : (text: "", ids: [String]())
    var fp = "\(g.sharedContext)|\(g.sharedSkills.filter(\.enabled).map(\.name).joined(separator: ","))|\(g.memberRoles.first(where: { $0.member == member.key })?.role ?? "")|brief:\(g.brief?.version ?? 0)"
    var prompts = buildGroupMemberPrompt(
      group: g, memberKey: member.key, memberAlias: member.alias, eligible: eligible,
      rawUserContent: rawContent, stageInstruction: stageInstr,
      includeKnowledge: member.key.kind != "muse" || groupContextSynced[syncKey] != fp,
      hopDepth: hopDepth, incrementalContext: incremental.text,
      briefSegment: briefSegmentFor(group: g, member: member.key))
    var bindThreadAfterTurn = false

    updateMsg(groupId: groupId, msgId: msgId, status: "sending", error: .some(nil))

    do {
      if member.key.kind == "api" || member.key.kind == "cli" {
        guard let ext = store.externalAgents.first(where: { $0.id == member.key.id }) else {
          updateMsg(groupId: groupId, msgId: msgId, status: "error", error: .some("外部成员已被删除"), persist: true)
          return (nil, nil)
        }
        let reply: String
        // P1 per-member remembered model for this group.
        let chosenModel = g.memberModels.first(where: { $0.member == member.key })?.model
        let actualModel: String = {
          if ext.kind == "openai_api" {
            return (chosenModel?.isEmpty == false ? chosenModel! : ext.model)
          }
          let hasPh = ext.args.contains(where: { $0.contains("{model}") })
          if !hasPh { return ext.model.isEmpty ? "CLI 配置模型" : ext.model }
          return (chosenModel?.isEmpty == false ? chosenModel! : ext.model)
        }()
        if ext.kind == "openai_api" {
          if attachments.contains(where: { $0.effectiveKind != "image" }) {
            updateMsg(groupId: groupId, msgId: msgId, status: "error",
                      error: .some("API 成员仅支持图片附件，视频/文件附件未发送给该成员"),
                      persist: true)
            return (nil, nil)
          }
          reply = try await executeOpenAiApiTurn(agent: ext, systemPrompt: prompts.systemPrompt, userPrompt: prompts.userPrompt, attachments: attachments, modelOverride: chosenModel, onProgress: { [weak self] partial in
            Task { @MainActor in
              guard let self, !self.isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return }
              self.updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: partial)
            }
          }, onUsage: { [weak self] usage in
            guard let self else { return }
            self.usageTracker.recordByok(
              source: "group_chat",
              providerId: ext.id,
              providerName: ext.name,
              model: actualModel,
              inputTokens: usage.inputTokens,
              outputTokens: usage.outputTokens,
              totalTokens: usage.totalTokens,
              exact: usage.exact
            )
            Task { @MainActor in self.emitSnapshot() }
          })
        } else {
          // CLI: attachments are referenced by local path in the prompt
          // text only; command/args/workdir semantics are unchanged.
          let cliPrompt: String = {
            let paths = attachments.compactMap { $0.localPath }
            guard !paths.isEmpty else { return prompts.combinedWebPrompt }
            return prompts.combinedWebPrompt + "\n\n[附件文件（本地路径）]\n" + paths.joined(separator: "\n")
          }()
          reply = try await executeLocalCliTurn(agent: ext, fullPrompt: cliPrompt, modelOverride: chosenModel) { [weak self] partial in
            Task { @MainActor in
              guard let self, !self.isGroupRunCancelled(groupId, expectedGen: expectedGen) else { return }
              self.updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: partial)
            }
          }
        }
        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        markContextDelivered(groupId: groupId, member: member.key, ids: incremental.ids, fingerprint: fp)
        updateMsg(groupId: groupId, msgId: msgId, status: "done", content: reply, error: .some(nil), model: .some(actualModel), persist: true)
        return (reply, nil)
      }

      // Phase-5: protocol channel first; DOM only on pre-submit fallback.
      if protocolEligible(member: member, attachments: attachments) {
        switch await runProtocolMemberTurn(
          groupId: groupId, member: member, msgId: msgId, rawContent: rawContent,
          stageInstr: stageInstr, hopDepth: hopDepth, attachments: attachments,
          incremental: incremental, expectedGen: expectedGen) {
        case .reply(let reply):
          return (reply, nil)
        case .handled(let failKind):
          return (nil, failKind)
        case .fallbackDom(let reason):
          // P1: large/video/file attachments cannot go through DOM;
          // fail explicitly instead of silently sending text-only.
          // The platform/sidecar reason (e.g. official size limit)
          // is reported as-is.
          if attachments.contains(where: { $0.needsProtocol }) {
            let detail = reason.flatMap { $0.isEmpty ? nil : $0 }
              .map { "（平台返回：\($0)）" } ?? ""
            updateMsg(groupId: groupId, msgId: msgId, status: "error",
                      error: .some("协议通道发送失败\(detail)，且大文件/视频附件无法经 DOM 通道发送，本条未发送（未自动降级以防附件丢失），请稍后重试"),
                      channel: "protocol", persist: true)
            return (nil, nil)
          }
          updateMsg(groupId: groupId, msgId: msgId, status: "sending", error: .some(nil), channel: "dom")
          break
        }
      } else if member.key.kind == "muse" {
        if attachments.contains(where: { $0.needsProtocol }) {
          updateMsg(groupId: groupId, msgId: msgId, status: "error",
                    error: .some("大文件/视频附件需要协议通道，但该账号协议通道未启用或不可用，本条未发送"),
                    channel: "protocol", persist: true)
          return (nil, nil)
        }
        updateMsg(groupId: groupId, msgId: msgId, channel: "dom")
      }

      let entry = try await ensureAccountView(member.key.id, foreground: false)
      setBackgroundSuspended(entry, false)
      layoutWebViews() // Keep active group-chat WKWebView unhidden behind uiWebView so macOS WebKit does not throttle JS/DOM!
      defer {
        entry.lastUsedMs = nowMs()
        if !entry.isForeground && store.settings.pauseBackgroundConnections {
          scheduleBackgroundHibernate(for: entry, delaySeconds: 2.5)
        }
      }
      for _ in 0..<60 where !entry.ready {
        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        try? await Task.sleep(nanoseconds: 350_000_000)
      }

      // Phase-2 ①: go to this group's dedicated thread (background only),
      // then rebuild the prompt with the thread URL in the fingerprint so
      // switching threads re-injects shared context exactly once.
      do {
        let host0 = entry.webView.url?.host ?? "muse.ai"
        let adapter0 = resolveAdapterForHost(store.siteAdapterOverrides, host: host0)
 let nav = await navigateToGroupThread(groupId: groupId, member: member, entry: entry, adapter: adapter0)
bindThreadAfterTurn = nav.1
let isFreshThread = nav.3
        guard nav.2 else {
          updateMsg(groupId: groupId, msgId: msgId, status: "error",
                    error: .some("未能建立群专属对话（新建旁聊未确认），已取消发送避免串话，请打开该账号页面检查后重试"),
                    persist: true)
          return (nil, nil)
        }
        if let threadUrl = nav.0 { fp += "|thread:\(threadUrl)" }
 if let gNow = store.groupChats.first(where: { $0.id == groupId}) {
prompts = buildGroupMemberPrompt(
group: gNow, memberKey: member.key, memberAlias: member.alias, eligible: eligible,
rawUserContent: rawContent, stageInstruction: stageInstr,
includeKnowledge: groupContextSynced[syncKey] != fp,
hopDepth: hopDepth, incrementalContext: incremental.text,
briefSegment: briefSegmentFor(group: gNow, member: member.key))
if isFreshThread {
// Clear first-line title so the new side chat is recognisable
// in the account's chat list (auto-title source), mirroring
// 叠号's "叠号群聊·<群名>"; a DOM rename is also attempted
// after the turn. This is not a server-side rename.
let titleLine = ""
prompts = (prompts.systemPrompt, prompts.userPrompt,
titleLine + "\n" + prompts.combinedWebPrompt)
phase2Log("fresh thread title line group=\(groupId) member=\(member.key.keyId)")
}
}
      }

      for retryRound in 0..<2 {
        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        await wakeAndSettleGroupWebView(entry)
        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        let host = entry.webView.url?.host ?? "muse.ai"
        let adapter = resolveAdapterForHost(store.siteAdapterOverrides, host: host)
        let jobId = "job_\(UUID().uuidString.prefix(8))"
        let sendJs = MuseScripts.buildGroupSendJs(adapter: adapter, jobId: jobId, promptText: prompts.combinedWebPrompt, attachments: attachments, deferSubmit: !attachments.isEmpty)

        // Phase-1: a leftover confirmation card no longer kills the turn.
        // The send script returns needs_auth before filling anything, so we
        // suspend (waiting_approval) and re-probe until the user approves,
        // up to 10 minutes, then send for real with the stage intact.
        var sendObj: [String: Any] = [:]
        var attempt = 0
        var approvalWaitStartMs: Int64? = nil
        while true {
          if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
          attempt += 1
          if let sendRaw = (try? await entry.webView.evaluateJavaScript(sendJs)) as? String,
             let parsed = try? JSONSerialization.jsonObject(with: Data(sendRaw.utf8)) as? [String: Any] {
            sendObj = parsed
            let ok = (parsed["ok"] as? Bool) == true
            let st = (parsed["status"] as? String) ?? "error"
            if ok { break }
            if st == "needs_auth" {
              if approvalWaitStartMs == nil {
                approvalWaitStartMs = nowMs()
                updateMsg(groupId: groupId, msgId: msgId, status: "waiting_approval", error: .some(nil), persist: true)
              }
              if nowMs() - (approvalWaitStartMs ?? nowMs()) > 600_000 {
                updateMsg(groupId: groupId, msgId: msgId, status: "needs_auth", error: .some("待授权超时（10 分钟未批准），已取消本轮发送"), persist: true)
                return (nil, "pre_send_blocked")
              }
              try? await Task.sleep(nanoseconds: 1_000_000_000)
              continue
            }
            if (st == "no_composer" || st == "retry_soon") && attempt < 20 {
              try? await Task.sleep(nanoseconds: 500_000_000)
              continue
            }
            break
          }
          if attempt >= 20 { break }
          try? await Task.sleep(nanoseconds: 500_000_000)
        }

        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        guard (sendObj["ok"] as? Bool) == true else {
          let st = (sendObj["status"] as? String) ?? "error"
          let errText = (sendObj["error"] as? String) ?? "发送失败"
          let finalStatus = (st == "needs_auth" || st == "logged_out") ? "needs_auth" : "error"
          updateMsg(groupId: groupId, msgId: msgId, status: finalStatus, error: .some(errText), persist: true)
          let blocked = st == "needs_auth" || st == "logged_out" || errText.contains("耗尽") || errText.contains("已用尽")
          return (nil, blocked ? "pre_send_blocked" : nil)
        }

        // Phase-1 attachment verification: previews must appear before submit.
        if (sendObj["status"] as? String) == "attached_pending_verify" {
          let attachedCount = (sendObj["attached"] as? Int) ?? 0
          var verified = false
          if attachedCount > 0 {
            let checkJs = MuseScripts.buildGroupAttachmentCheckJs(jobId: jobId)
            for _ in 0..<8 {
              if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
              try? await Task.sleep(nanoseconds: 450_000_000)
              if let raw = (try? await entry.webView.evaluateJavaScript(checkJs)) as? String,
                 let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
                 (obj["ok"] as? Bool) == true {
                let preview = (obj["preview"] as? Int) ?? 0
                let baseline = (obj["baseline"] as? Int) ?? 0
                if preview > baseline { verified = true; break }
              }
            }
          }
          guard verified else {
            updateMsg(groupId: groupId, msgId: msgId, status: "error", error: .some("附件未送达：未检测到附件预览，已取消发送（文本保留在该账号输入框）"), persist: true)
            return (nil, nil)
          }
          let submitJs = MuseScripts.buildGroupSubmitJs(adapter: adapter)
          let submitRaw = (try? await entry.webView.evaluateJavaScript(submitJs)) as? String
          let submitObj = submitRaw.flatMap { try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any] }
          guard (submitObj?["ok"] as? Bool) == true else {
            updateMsg(groupId: groupId, msgId: msgId, status: "error", error: .some("附件已就绪但发送按钮触发失败，请前往该账号页面手动发送"), persist: true)
            return (nil, nil)
          }
        }

 groupContextSynced[syncKey] = fp
markContextDelivered(groupId: groupId, member: member.key, ids: incremental.ids, fingerprint: fp)
phase2Log("send submitted group=\(groupId) member=\(member.key.keyId) round=\(retryRound) path=\(entry.webView.url?.path ?? "/")")
updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: "", error: .some(nil))

        let pollJs = MuseScripts.buildGroupPollJs(adapter: adapter, jobId: jobId, memberAlias: member.alias)
        var lastRealText = ""
        var lastDisplayed = ""
        var lastImages: [String] = []
        var triggerReloadRetry = false

        // Phase-1: poll budget excludes time suspended on a confirmation
        // card; suspension itself is capped at 10 minutes.
        var pollBudget = 400
        var approvalSuspendStartMs: Int64? = nil
        while pollBudget > 0 {
          try? await Task.sleep(nanoseconds: 450_000_000)
          if isGroupRunCancelled(groupId, expectedGen: expectedGen) {
            if !lastRealText.isEmpty {
              updateMsg(groupId: groupId, msgId: msgId, status: "stopped", content: lastRealText, error: .some(nil), persist: true)
            }
            return (nil, nil)
          }
          guard let pollRaw = (try? await entry.webView.evaluateJavaScript(pollJs)) as? String,
                let pObj = try? JSONSerialization.jsonObject(with: Data(pollRaw.utf8)) as? [String: Any] else { continue }
          if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
          if let imgs = pObj["images"] as? [String], !imgs.isEmpty { lastImages = imgs }
          let state = (pObj["state"] as? String) ?? "streaming"
          let isTransient = (pObj["transient"] as? Bool) ?? false
          let txt = ((pObj["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

 if state == "stalled_retry" {
let delivered = (pObj["delivered"] as? Bool) ?? false
let stillUnsent = (pObj["stillUnsent"] as? Bool) ?? false
phase2Log("stalled group=\(groupId) member=\(member.key.keyId) round=\(retryRound) delivered=\(delivered) stillUnsent=\(stillUnsent) path=\(entry.webView.url?.path ?? "/")")
if bindThreadAfterTurn {
captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "stalled")
}
if stillUnsent && !delivered && retryRound == 0 {
// Provably never left the composer: reload + resend is safe.
triggerReloadRetry = true
break
}
if delivered {
// Already in the thread / POST acknowledged: resending
// would duplicate. Keep polling; the poll script reports
// stall once and its own timeout closes the turn out.
pollBudget = max(pollBudget, 220)
updateMsg(groupId: groupId, msgId: msgId, status: "streaming",
content: lastRealText.isEmpty ? "已送达，等待回复…（页面显示仍在发送中）" : lastRealText)
}
// Unknown outcome: also keep polling, never blindly resend.
} else if state == "streaming" {
if bindThreadAfterTurn {
captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "polling")
}
if !isTransient && !txt.isEmpty {
              lastRealText = txt
              if txt != lastDisplayed {
                lastDisplayed = txt
                updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: txt)
              }
            } else if isTransient && lastRealText.isEmpty && !txt.isEmpty && txt != lastDisplayed {
              lastDisplayed = txt
              updateMsg(groupId: groupId, msgId: msgId, status: "streaming", content: txt)
            }
          } else if state == "done" {
            var finalReply = !txt.isEmpty ? txt : lastRealText
            if finalReply.isEmpty && !lastImages.isEmpty { finalReply = "（已生成图片，见下方）" }
 usageTracker.recordMuseTurn(accountId: member.key.id, alias: member.alias, inputText: prompts.combinedWebPrompt, outputText: finalReply)
if bindThreadAfterTurn {
// Fast replies can finish while the URL is still the
// /thread/new placeholder; wait briefly for the real id
// instead of binding the placeholder.
var captured = captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "done")
var waited = 0
while !captured && waited < 14 {
try? await Task.sleep(nanoseconds: 450_000_000)
waited += 1
captured = captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "done-wait")
}
if !captured {
phase2Log("thread binding NOT captured (placeholder) group=\(groupId) member=\(member.key.keyId) path=\(entry.webView.url?.path ?? "/")")
} else if let gNow = store.groupChats.first(where: { $0.id == groupId}) {
await attemptRenameThreadTitle(entry: entry, title: "Switcher群聊·\(gNow.name)",
groupId: groupId, member: member.key)
}
}
phase2Log("turn done group=\(groupId) member=\(member.key.keyId) path=\(entry.webView.url?.path ?? "/")")
updateMsg(groupId: groupId, msgId: msgId, status: "done", content: finalReply, error: .some(nil), model: .some("默认模型"), persist: true)
            if !lastImages.isEmpty {
              await storeGroupArtifacts(groupId: groupId, msgId: msgId, entry: entry, imageUrls: lastImages)
            }
            return (finalReply, nil)
          } else if state == "needs_auth" {
            if approvalSuspendStartMs == nil {
              approvalSuspendStartMs = nowMs()
              updateMsg(groupId: groupId, msgId: msgId, status: "waiting_approval", content: lastRealText, error: .some(nil), persist: true)
            } else if nowMs() - (approvalSuspendStartMs ?? nowMs()) > 600_000 {
              updateMsg(groupId: groupId, msgId: msgId, status: "needs_auth", content: lastRealText, error: .some("待授权超时（10 分钟未批准），本轮已中断"), persist: true)
              return (nil, nil)
            }
} else {
if bindThreadAfterTurn {
captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "poll-error")
}
phase2Log("turn poll-error group=\(groupId) member=\(member.key.keyId) state=\(state) path=\(entry.webView.url?.path ?? "/")")
updateMsg(groupId: groupId, msgId: msgId, status: "error", content: lastRealText, error: .some((pObj["error"] as? String) ?? "回复异常"), persist: true)
return (nil, nil)
}
          if state != "needs_auth" {
            if approvalSuspendStartMs != nil {
              approvalSuspendStartMs = nil
              updateMsg(groupId: groupId, msgId: msgId, status: "streaming", error: .some(nil))
            }
            pollBudget -= 1
          }
        }

        if triggerReloadRetry {
          if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
          entry.ready = false
          entry.webView.reload()
          for _ in 0..<40 where !entry.ready {
            if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
            try? await Task.sleep(nanoseconds: 350_000_000)
          }
          continue
        }

        if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
        if !lastRealText.isEmpty {
          updateMsg(groupId: groupId, msgId: msgId, status: "done", content: lastRealText, error: .some(nil), model: .some("默认模型"), persist: true)
          if !lastImages.isEmpty {
            await storeGroupArtifacts(groupId: groupId, msgId: msgId, entry: entry, imageUrls: lastImages)
          }
          return (lastRealText, nil)
        }
 if bindThreadAfterTurn {
captureThreadBinding(groupId: groupId, member: member.key, entry: entry, reason: "budget-timeout")
}
phase2Log("turn budget-timeout group=\(groupId) member=\(member.key.keyId) path=\(entry.webView.url?.path ?? "/")")
updateMsg(groupId: groupId, msgId: msgId, status: "error", content: "", error: .some("等待回复超时（结果不明，未自动重发以防重复），请前往该账号页确认"), persist: true)
        return (nil, nil)
      }
      return (nil, nil)
    } catch is CancellationError {
      return (nil, nil)
    } catch {
      if isGroupRunCancelled(groupId, expectedGen: expectedGen) { return (nil, nil) }
      updateMsg(groupId: groupId, msgId: msgId, status: "error", error: .some(error.localizedDescription), persist: true)
      return (nil, nil)
    }
  }


  // MARK: - Protocol self-test

  func runProtocolSelfTest(configPath: String) async -> Int32 {
    func emit(_ obj: [String: Any]) {
      if let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]),
         let line = String(data: data, encoding: .utf8) {
        print("SELFTEST \(line)")
        fflush(stdout)
      }
    }
    guard let data = try? Data(contentsOf: URL(fileURLWithPath: configPath)),
          let cfg = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
          let groupName = cfg["groupName"] as? String,
          let aliases = cfg["memberAliases"] as? [String],
          let rounds = cfg["rounds"] as? [[String: Any]] else {
      emit(["error": "bad config"])
      return 3
    }
    let echo = (cfg["echoContent"] as? Bool) ?? false
    let approvalDecision = cfg["approvalDecision"] as? String
    var members: [MemberKey] = []
    for alias in aliases {
      guard let acc = store.accounts.first(where: { $0.alias == alias }) else {
        emit(["error": "account not found: \(alias)"])
        return 3
      }
      members.append(MemberKey(kind: "muse", id: acc.id))
    }
    let groupId: String
    if let existing = store.groupChats.first(where: { $0.name == groupName }) {
      groupId = existing.id
      if let idx = store.groupChats.firstIndex(where: { $0.id == groupId }) {
        store.groupChats[idx].members = members
      }
    } else {
      groupId = UUID().uuidString.lowercased()
      store.groupChats.append(GroupChatRecord(
        id: groupId, name: groupName, members: members, createdAtMs: nowMs(),
        messages: [], sharedContext: "", sharedSkills: [], memberRoles: [],
        workflowMode: "parallel", maxRelayHops: 2, threadBindings: []))
    }
    activeGroupId = groupId
    activeSection = "groups"
    persistAndEmit()
    emit(["event": "start", "groupId": groupId, "groupName": groupName, "members": aliases])

    var allDone = true
    for (roundIdx, round) in rounds.enumerated() {
      let content = (round["content"] as? String) ?? ""
      let targetAliases = (round["targetAliases"] as? [String]) ?? aliases
      let targets = targetAliases.compactMap { alias in
        store.accounts.first(where: { $0.alias == alias }).map { MemberKey(kind: "muse", id: $0.id) }
      }
      var attachments: [GroupChatAttachment] = []
      if let path = round["attachmentPath"] as? String,
         let fileData = try? Data(contentsOf: URL(fileURLWithPath: path)) {
        let mime = path.lowercased().hasSuffix(".jpg") || path.lowercased().hasSuffix(".jpeg")
          ? "image/jpeg" : path.lowercased().hasSuffix(".webp") ? "image/webp" : "image/png"
        attachments.append(GroupChatAttachment(
          id: UUID().uuidString.lowercased(), name: (path as NSString).lastPathComponent,
          mimeType: mime, dataUrl: "data:\(mime);base64,\(fileData.base64EncodedString())",
          sizeBytes: fileData.count))
      }
      let beforeCount = store.groupChats.first(where: { $0.id == groupId })?.messages.count ?? 0
      let started = Date()
      do {
        _ = try await sendGroupMessage(groupId: groupId, content: content,
                                       targetMembers: targets, autoChannels: nil,
                                       attachments: attachments)
      } catch {
        emit(["round": roundIdx + 1, "error": "send failed: \(error.localizedDescription)"])
        allDone = false
        continue
      }
      let waitSeconds = (round["waitSeconds"] as? NSNumber)?.doubleValue ?? 300
      let deadline = Date().addingTimeInterval(waitSeconds)
      var decisionsMade = 0
      while Date() < deadline {
        guard let g = store.groupChats.first(where: { $0.id == groupId }) else { break }
        let roundMsgs = Array(g.messages.dropFirst(beforeCount)).filter { $0.role == "assistant" }
        if let waiting = roundMsgs.first(where: { $0.status == "waiting_approval" && $0.protocolApproval != nil }),
           let approvalDecision, decisionsMade < 5 {
          decisionsMade += 1
          emit(["round": roundIdx + 1, "event": "approval", "alias": waiting.senderName,
                "options": waiting.protocolApproval?.options.map(\.decision) ?? [],
                "decision": approvalDecision])
          _ = try? await decideGroupApproval(groupId: groupId, msgId: waiting.id, decision: approvalDecision)
          continue
        }
        let terminal: Set<String> = ["done", "error", "needs_auth", "stopped"]
        if !roundMsgs.isEmpty && roundMsgs.allSatisfy({ terminal.contains($0.status) }) { break }
        try? await Task.sleep(nanoseconds: 500_000_000)
      }
      guard let g = store.groupChats.first(where: { $0.id == groupId }) else { break }
      let roundMsgs = Array(g.messages.dropFirst(beforeCount)).filter { $0.role == "assistant" }
      var msgObjs: [[String: Any]] = []
      for m in roundMsgs {
        if m.status != "done" { allDone = false }
        var obj: [String: Any] = [
          "alias": m.senderName, "status": m.status, "channel": m.channel ?? NSNull(),
          "contentLen": m.content.count,
          "error": m.error ?? NSNull(),
          "artifacts": (m.artifacts ?? []).map { art -> [String: Any] in
            ["kind": art.kind, "localPath": art.localPath ?? NSNull(),
             "sha256": art.sha256 ?? NSNull(), "sizeBytes": art.sizeBytes ?? NSNull(),
             "mimeType": art.mimeType ?? NSNull(), "hasUrl": art.url != nil]
          },
        ]
        if echo { obj["content"] = String(m.content.prefix(400)) }
        if let approval = m.protocolApproval {
          obj["approvalOptions"] = approval.options.map(\.decision)
          obj["approvalSummaryLen"] = approval.summary.count
        }
        msgObjs.append(obj)
      }
      emit(["round": roundIdx + 1, "elapsedSec": Int(Date().timeIntervalSince(started)),
            "messages": msgObjs,
            "protocolSessions": g.protocolSessions.map { ["member": $0.member.id, "sessionId": $0.sessionId, "title": $0.title] }])
    }
    let checkpoints = (try? FileManager.default.contentsOfDirectory(
      at: protocolCheckpointDir(), includingPropertiesForKeys: nil))?.map(\.lastPathComponent) ?? []
    emit(["event": "finish", "allDone": allDone, "checkpointsRemaining": checkpoints])
    return allDone ? 0 : 3
  }

  // MARK: - Backup Helpers

  private func buildBackupPayload() async -> BackupPayload {
    var ckMap: [String: [CookieSpec]] = [:]
    for acc in store.accounts { ckMap[acc.id] = await readCookies(fromAccountId: acc.id) }
    return BackupPayload(
      version: 1, exportedAtMs: nowMs(), accounts: store.accounts, accountCookies: ckMap,
      groupChats: store.groupChats, externalAgents: store.externalAgents,
      museCodeProviders: store.museCodeProviders,
      quickPrompts: store.quickPrompts,
      skills: store.skills, plugins: store.plugins, siteAdapterOverrides: store.siteAdapterOverrides,
      memoryBackups: store.memoryBackups
    )
  }

  private func mergeBackupPayload(_ payload: BackupPayload) async -> SyncImportSummary {
    var s = SyncImportSummary(addedAccounts: 0, updatedAccounts: 0, importedCookieAccounts: 0, mergedGroups: 0, mergedExternalAgents: 0, mergedSkills: 0, mergedPlugins: 0)
    for acc in payload.accounts {
      if let idx = store.accounts.firstIndex(where: { $0.id == acc.id }) {
        store.accounts[idx].email = acc.email ?? store.accounts[idx].email
        store.accounts[idx].proxyUrl = acc.proxyUrl ?? store.accounts[idx].proxyUrl
        store.accounts[idx].timezone = acc.timezone ?? store.accounts[idx].timezone
        s.updatedAccounts += 1
      } else {
        store.accounts.append(acc)
        s.addedAccounts += 1
      }
      if let cookies = payload.accountCookies[acc.id], !cookies.isEmpty {
        let n = await writeCookies(cookies, toAccountId: acc.id)
        if n > 0 { s.importedCookieAccounts += 1 }
      }
    }
    for e in payload.externalAgents where !store.externalAgents.contains(where: { $0.id == e.id }) {
      store.externalAgents.append(e); s.mergedExternalAgents += 1
    }
    for mp in payload.museCodeProviders ?? [] where !store.museCodeProviders.contains(where: { $0.id == mp.id }) {
      store.museCodeProviders.append(mp)
    }
    for qp in payload.quickPrompts ?? [] where !store.quickPrompts.contains(where: { $0.id == qp.id }) {
      store.quickPrompts.append(qp)
    }
    for g in payload.groupChats where !store.groupChats.contains(where: { $0.id == g.id }) {
      store.groupChats.append(g); s.mergedGroups += 1
    }
    for sk in payload.skills where !store.skills.contains(where: { $0.slug == sk.slug }) {
      store.skills.append(sk); s.mergedSkills += 1
    }
    for pl in payload.plugins where !pl.builtin && !store.plugins.contains(where: { $0.id == pl.id }) {
      store.plugins.append(pl); s.mergedPlugins += 1
    }
    for mb in payload.memoryBackups ?? []
    where !store.memoryBackups.contains(where: { $0.id == mb.id }) {
      store.memoryBackups.append(mb)
    }
    store.memoryBackups = MemoryBackupCore.prune(
      store.memoryBackups, keep: store.settings.memoryBackupKeep).kept
    store.plugins = ensureBuiltinPlugins(store.plugins)
    if activeAccountId == nil { activeAccountId = store.accounts.first?.id }
    await syncPluginsToAllViews()
    return s
  }

  // MARK: - Mobile Relay (LAN HTTP + Remote E2EE WebSocket)

  private func resolveMobileDistDir() -> URL {
    if let resDir = Bundle.main.resourceURL?.appendingPathComponent("mobile", isDirectory: true),
       FileManager.default.fileExists(atPath: resDir.appendingPathComponent("index.html").path) {
      return resDir
    }
    let cwd = URL(fileURLWithPath: FileManager.default.currentDirectoryPath, isDirectory: true)
    let devDir = cwd.appendingPathComponent("dist-mobile", isDirectory: true)
    if FileManager.default.fileExists(atPath: devDir.appendingPathComponent("index.html").path) {
      return devDir
    }
    return cwd.appendingPathComponent("docs/mobile", isDirectory: true)
  }

  private func setupMuseCodeProxy() {
    museCodeProxy.onUsageRecorded = { [weak self] provider, model, usage in
      guard let self else { return }
      self.usageTracker.recordByok(
        source: "muse_code",
        providerId: provider.id,
        providerName: provider.name,
        model: model,
        inputTokens: usage.inputTokens,
        outputTokens: usage.outputTokens,
        totalTokens: usage.totalTokens,
        exact: usage.exact
      )
      Task { @MainActor in
        self.emitSnapshot()
      }
    }
    museCodeProxy.onStatusChanged = { [weak self] in
      Task { @MainActor in
        self?.emitSnapshot()
      }
    }
    let activeRec = store.museCodeProviders.first(where: { $0.id == store.activeMuseCodeProviderId })
    museCodeProxy.configure(
      enabled: store.museCodeProxyEnabled,
      port: store.museCodeProxyPort,
      activeProvider: activeRec
    )
  }

  private func setupRelayService() {
    let dir = resolveMobileDistDir()
    let svc = RelayService(
      mobileDistDir: dir,
      rpcHandler: { [weak self] method, params, caller in
        guard let self else { return (false, nil, "internal: 桌面端正在关闭") }
        return await self.handleRelayRpc(method: method, params: params, caller: caller)
      },
      onStateChange: { [weak self] newState in
        guard let self else { return }
        self.relayState = newState
        self.emitSnapshot()
        if self.remoteSelfTestAutoConfirm, newState.pendingPairing != nil {
          _ = self.relayService?.confirmPendingPairing()
          if let svc = self.relayService { self.relayState = svc.currentState() }
        }
      },
      onBoundDeviceEvent: { [weak self] event in
        self?.applyBoundDeviceEvent(event)
      }
    )
    self.relayService = svc
    svc.applyConfig(store.settings.relay)
    relayEventTimer?.invalidate()
    relayEventTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
      Task { @MainActor in self?.tickBoundRelayEvents() }
    }

    let wsNc = NSWorkspace.shared.notificationCenter
    wsNc.addObserver(forName: NSWorkspace.willSleepNotification, object: nil, queue: .main) { [weak svc] _ in
      svc?.handleSystemSleep()
    }
    wsNc.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak svc] _ in
      svc?.handleSystemWake()
    }
    wsNc.addObserver(forName: NSWorkspace.screensDidWakeNotification, object: nil, queue: .main) { [weak svc] _ in
      svc?.ensureConnectedOnScreenWake()
    }
  }

  private func resolveMemberDisplayName(_ key: MemberKey) -> String {
    if key.kind == "muse" {
      return store.accounts.first(where: { $0.id == key.id })?.alias ?? "Muse"
    }
    return store.externalAgents.first(where: { $0.id == key.id })?.name ?? key.id
  }

  private func markAccountRelayActive(_ accId: String, ttlMs: Int64 = 18_000) {
    relayActiveUntilMs[accId] = max(relayActiveUntilMs[accId] ?? 0, nowMs() + ttlMs)
    relayCleanupTask?.cancel()
    relayCleanupTask = Task { @MainActor [weak self] in
      try? await Task.sleep(nanoseconds: UInt64(max(1, ttlMs + 800)) * 1_000_000)
      guard let self, !Task.isCancelled, !self.isQuitting else { return }
      let now = nowMs()
      self.relayActiveUntilMs = self.relayActiveUntilMs.filter { $0.value > now }
      self.layoutWebViews()
    }
  }

  private func prepareAccountViewForRelay(_ accId: String) async throws -> WarmMuseView {
    markAccountRelayActive(accId)
    let existed = warmPool[accId] != nil
    let entry = try await ensureAccountView(accId, foreground: false)
    let wasHidden = entry.webView.isHidden
    setBackgroundSuspended(entry, false)
    layoutWebViews()
    if !entry.ready {
      for _ in 0..<24 where !entry.ready {
        try? await Task.sleep(nanoseconds: 250_000_000)
      }
    }
    if wasHidden || !existed {
      _ = try? await entry.webView.evaluateJavaScript(MuseScripts.wakeGroupWebViewJs)
      _ = try? await entry.webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs)
      try? await Task.sleep(nanoseconds: 260_000_000)
    } else {
      _ = try? await entry.webView.evaluateJavaScript(MuseScripts.wakeGroupWebViewJs)
    }
    return entry
  }

  func handleChildSpaceBridgeMessage(_ payload: [String: Any]) {
    guard let accId = payload["accountId"] as? String, !accId.isEmpty else { return }
    let w = (payload["frameW"] as? Int) ?? (payload["frameW"] as? NSNumber)?.intValue ?? 0
    let h = (payload["frameH"] as? Int) ?? (payload["frameH"] as? NSNumber)?.intValue ?? 0
    if w > 0 && h > 0 && (w < 180 || h < 140) { return }
    let frameKey = ((payload["frameKey"] as? String) ?? (payload["url"] as? String) ?? "frame").trimmingCharacters(in: .whitespacesAndNewlines)
    var enriched = payload
    enriched["receivedAtMs"] = nowMs()
    var bucket = childSpaceFrames[accId] ?? [:]
    bucket[frameKey.isEmpty ? "frame" : frameKey] = enriched
    if bucket.count > 12 {
      let oldest = bucket.min { (($0.value["receivedAtMs"] as? Int64) ?? 0) < (($1.value["receivedAtMs"] as? Int64) ?? 0) }
      if let k = oldest?.key { bucket.removeValue(forKey: k) }
    }
    childSpaceFrames[accId] = bucket
  }

  private func bestChildSpaceFrame(accId: String, minReceivedAtMs: Int64) -> [String: Any]? {
    guard let bucket = childSpaceFrames[accId], !bucket.isEmpty else { return nil }
    var best: [String: Any]? = nil
    var bestScore: Double = -1
    for (_, item) in bucket {
      let recAt = (item["receivedAtMs"] as? Int64) ?? 0
      if recAt < minReceivedAtMs { continue }
      let htmlLen = ((item["html"] as? String) ?? "").count
      let textLen = (item["visibleTextLen"] as? Int) ?? (item["textLen"] as? Int) ?? 0
      let hasVisual = (item["hasVisual"] as? Bool) ?? false
      if textLen < 6 && !hasVisual && htmlLen < 140 { continue }
      let fw = Double((item["frameW"] as? Int) ?? (item["frameW"] as? NSNumber)?.intValue ?? 400)
      let fh = Double((item["frameH"] as? Int) ?? (item["frameH"] as? NSNumber)?.intValue ?? 400)
      let areaScore = min(fw * fh, 1_500_000) / 10_000.0
      let contentScore = Double(min(textLen, 4000)) * 0.25 + (hasVisual ? 80.0 : 0.0) + Double(min(htmlLen, 40000)) * 0.004
      let score = areaScore + contentScore
      if score > bestScore {
        bestScore = score
        best = item
      }
    }
    return best
  }

  private func collectSpaceDetailPayload(
    accId: String,
    entry: WarmMuseView,
    fallbackTitle: String?,
    startedAtMs: Int64,
    wantSnapshot: Bool,
    maxWaitAttempts: Int
  ) async -> [String: Any] {
    var htmlObj: [String: Any] = [:]
    var chosenChild: [String: Any]? = nil
    let tries = max(1, maxWaitAttempts)
    let minRecAt = startedAtMs - 2500

    for attempt in 0..<tries {
      let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayCaptureSpaceHtmlJs)) as? String ?? "{}"
      htmlObj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      if let child = bestChildSpaceFrame(accId: accId, minReceivedAtMs: minRecAt) {
        chosenChild = child
        break
      }
      let srcdocHtml = (htmlObj["srcdocHtml"] as? String) ?? ""
      if srcdocHtml.count >= 120 && attempt >= 1 {
        break
      }
      let mainVisLen = (htmlObj["visibleTextLen"] as? Int) ?? (htmlObj["textLen"] as? Int) ?? 0
      let mainHasVisual = (htmlObj["hasVisual"] as? Bool) ?? false
      let mainIsChatLike = (htmlObj["isChatLike"] as? Bool) ?? false
      let mainSource = (htmlObj["sourceKind"] as? String) ?? "main"
      let iframeCount = (htmlObj["iframeCount"] as? Int) ?? 0
      if mainSource == "child_iframe" && (mainVisLen >= 10 || mainHasVisual) {
        break
      }
      if iframeCount == 0 && !mainIsChatLike && (mainVisLen >= 40 || (mainVisLen >= 12 && mainHasVisual)) && attempt >= 2 {
        break
      }
      if attempt == 2 || attempt == 5 {
        _ = try? await entry.webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs)
      }
      if attempt < tries - 1 {
        try? await Task.sleep(nanoseconds: 480_000_000)
      }
    }

    // Re-check child frame one last time (including slightly older cached frame if same Space didn't reload)
    if chosenChild == nil {
      chosenChild = bestChildSpaceFrame(accId: accId, minReceivedAtMs: startedAtMs - 15_000)
    }

    let viewRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadSectionViewJs)) as? String ?? "{}"
    let viewObj = (try? JSONSerialization.jsonObject(with: Data(viewRaw.utf8)) as? [String: Any]) ?? [:]
    let chatObj = await readChatWithHydrationRetry(entry, maxAttempts: 1)

    let mainHtml = (htmlObj["html"] as? String) ?? ""
    let mainCss = (htmlObj["css"] as? String) ?? ""
    let mainLinks = (htmlObj["links"] as? [String]) ?? []
    let mainBaseUrl = (htmlObj["baseUrl"] as? String) ?? (viewObj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/")
    let mainHtmlClass = (htmlObj["htmlClass"] as? String) ?? ""
    let mainHtmlTheme = (htmlObj["htmlTheme"] as? String) ?? ""
    let mainHtmlStyle = (htmlObj["htmlStyle"] as? String) ?? ""
    let mainVisTextLen = (htmlObj["visibleTextLen"] as? Int) ?? (htmlObj["textLen"] as? Int) ?? 0
    let mainIsChatLike = (htmlObj["isChatLike"] as? Bool) ?? false
    let mainSummary = (htmlObj["summaryText"] as? String) ?? ""
    let srcdocHtml = (htmlObj["srcdocHtml"] as? String) ?? ""

    let childHtml = (chosenChild?["html"] as? String) ?? ""
    let childCss = (chosenChild?["css"] as? String) ?? ""
    let childLinks = (chosenChild?["links"] as? [String]) ?? []
    let childBaseUrl = (chosenChild?["baseUrl"] as? String) ?? (chosenChild?["url"] as? String) ?? mainBaseUrl
    let childHtmlClass = (chosenChild?["htmlClass"] as? String) ?? ""
    let childHtmlTheme = (chosenChild?["htmlTheme"] as? String) ?? ""
    let childHtmlStyle = (chosenChild?["htmlStyle"] as? String) ?? ""
    let childVisTextLen = (chosenChild?["visibleTextLen"] as? Int) ?? (chosenChild?["textLen"] as? Int) ?? 0
    let childSummary = (chosenChild?["summaryText"] as? String) ?? ""

    let useChild = !childHtml.isEmpty
    let useSrcdoc = !useChild && srcdocHtml.count >= 120
    let finalHtml = useChild ? childHtml : (useSrcdoc ? srcdocHtml : (mainIsChatLike ? "" : mainHtml))
    let finalCss = useChild ? childCss : (useSrcdoc ? "" : mainCss)
    let finalLinks = useChild ? childLinks : (useSrcdoc ? [] : mainLinks)
    let finalBaseUrl = useChild ? childBaseUrl : mainBaseUrl
    let finalHtmlClass = useChild ? childHtmlClass : (useSrcdoc ? "" : mainHtmlClass)
    let finalHtmlTheme = useChild ? childHtmlTheme : (useSrcdoc ? "" : mainHtmlTheme)
    let finalHtmlStyle = useChild ? childHtmlStyle : (useSrcdoc ? "" : mainHtmlStyle)
    let finalVisTextLen = useChild ? childVisTextLen : (useSrcdoc ? srcdocHtml.count : (mainIsChatLike ? 0 : mainVisTextLen))
    let finalBg = useChild ? ((chosenChild?["bodyBg"] as? String) ?? "") : ((htmlObj["bodyBg"] as? String) ?? "")
    let finalColor = useChild ? ((chosenChild?["bodyColor"] as? String) ?? "") : ((htmlObj["bodyColor"] as? String) ?? "")
    let finalSummary = !childSummary.isEmpty ? childSummary : (!mainSummary.isEmpty ? mainSummary : ((viewObj["summaryText"] as? String) ?? ""))
    let cropDict = (htmlObj["cropRect"] as? [String: Any]) ?? (viewObj["cropRect"] as? [String: Any])

    var payload: [String: Any] = [
      "accountId": accId,
      "title": (fallbackTitle?.isEmpty == false ? fallbackTitle! : ((chosenChild?["title"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? (viewObj["title"] as? String) ?? "空间")),
      "url": (viewObj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
      "tabs": (viewObj["tabs"] as? [[String: Any]]) ?? [],
      "items": (viewObj["items"] as? [[String: Any]]) ?? [],
      "actions": (viewObj["actions"] as? [[String: Any]]) ?? [],
      "summaryText": finalSummary,
      "spaceHtml": finalHtml,
      "spaceCss": finalCss,
      "spaceLinks": finalLinks,
      "spaceBaseUrl": finalBaseUrl,
      "spaceHtmlClass": finalHtmlClass,
      "spaceHtmlTheme": finalHtmlTheme,
      "spaceHtmlStyle": finalHtmlStyle,
      "spaceIsFullDoc": useSrcdoc,
      "visibleTextLen": finalVisTextLen,
      "spaceBg": finalBg,
      "spaceColor": finalColor,
      "spaceSource": useChild ? "child_iframe" : (useSrcdoc ? "srcdoc_iframe" : ((htmlObj["sourceKind"] as? String) ?? "main")),
      "hasIframe": ((htmlObj["iframeCount"] as? Int) ?? 0) > 0 || ((viewObj["hasIframe"] as? Bool) ?? false),
      "hasCrossOriginIframe": (viewObj["hasCrossOriginIframe"] as? Bool) ?? false,
      "hasComposer": (chatObj["hasComposer"] as? Bool) ?? false,
      "isGenerating": (chatObj["isGenerating"] as? Bool) ?? false,
      "messages": (chatObj["messages"] as? [[String: Any]]) ?? [],
      "diag": [
        "iframeCount": (htmlObj["iframeCount"] as? Int) ?? 0,
        "childFrames": childSpaceFrames[accId]?.count ?? 0,
        "hasSrcdoc": useSrcdoc,
        "mainIsChatLike": mainIsChatLike,
        "source": useChild ? "child_iframe" : (useSrcdoc ? "srcdoc_iframe" : ((htmlObj["sourceKind"] as? String) ?? "main")),
      ],
    ]
    if let cropDict {
      payload["cropRect"] = cropDict
    }
    if wantSnapshot || finalHtml.count < 80 {
      if let snap = await captureSpaceSnapshot(entry.webView, cropRectDict: cropDict) {
        payload["snapshotDataUrl"] = snap.dataUrl
        payload["cropRect"] = snap.crop
      }
    }
    return payload
  }

  private func captureSpaceSnapshot(_ webView: WKWebView, cropRectDict: [String: Any]?) async -> (dataUrl: String, crop: [String: Double])? {
    let bounds = webView.bounds
    guard bounds.width >= 100, bounds.height >= 100 else { return nil }
    var cx: CGFloat = 0
    var cy: CGFloat = 0
    var cw: CGFloat = bounds.width
    var ch: CGFloat = bounds.height
    if let dict = cropRectDict {
      let rx = CGFloat((dict["x"] as? NSNumber)?.doubleValue ?? 0)
      let ry = CGFloat((dict["y"] as? NSNumber)?.doubleValue ?? 0)
      let rw = CGFloat((dict["w"] as? NSNumber)?.doubleValue ?? Double(bounds.width))
      let rh = CGFloat((dict["h"] as? NSNumber)?.doubleValue ?? Double(bounds.height))
      if rw >= 160 && rh >= 140 {
        cx = max(0, min(bounds.width - 120, rx))
        cy = max(0, min(bounds.height - 120, ry))
        cw = max(120, min(bounds.width - cx, rw))
        ch = max(120, min(bounds.height - cy, rh))
      }
    }

    let makeSnap = { (targetWidth: Int, quality: CGFloat) async -> Data? in
      let cfg = WKSnapshotConfiguration()
      cfg.rect = CGRect(x: cx, y: cy, width: cw, height: ch)
      cfg.snapshotWidth = NSNumber(value: targetWidth)
      cfg.afterScreenUpdates = true
      guard let img = try? await webView.takeSnapshot(configuration: cfg),
            let cgImg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
        return nil
      }
      let rep = NSBitmapImageRep(cgImage: cgImg)
      return rep.representation(using: .jpeg, properties: [.compressionFactor: quality])
    }

    webView.isHidden = false
    webView.needsLayout = true
    webView.needsDisplay = true
    webView.layoutSubtreeIfNeeded()
    _ = try? await webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs)
    try? await Task.sleep(nanoseconds: 140_000_000)

    let idealW = Int(min(max(cw, 380), 760))
    var jpegData = await makeSnap(idealW, 0.72)
    // Detect near-blank white snapshot (< 10KB for a full pane) and retry once after reflow
    if let d = jpegData, d.count < 10_000, cw >= 320, ch >= 320 {
      _ = try? await webView.evaluateJavaScript(MuseScripts.foregroundResumeReflowJs)
      try? await Task.sleep(nanoseconds: 720_000_000)
      if let retried = await makeSnap(idealW, 0.72), retried.count > d.count {
        jpegData = retried
      }
    }
    if let d = jpegData, d.count > 145_000 {
      if let smaller = await makeSnap(min(idealW, 640), 0.54) { jpegData = smaller }
    }
    if let d = jpegData, d.count > 195_000 {
      if let smaller = await makeSnap(min(idealW, 520), 0.44) { jpegData = smaller }
    }
    guard let finalData = jpegData, !finalData.isEmpty else { return nil }
    let b64 = finalData.base64EncodedString()
    return ("data:image/jpeg;base64,\(b64)", ["x": Double(cx), "y": Double(cy), "w": Double(cw), "h": Double(ch)])
  }

  private func dispatchNativeWebViewClick(_ webView: WKWebView, vx: Double, vy: Double) {
    guard let win = webView.window else { return }
    let localY = webView.isFlipped ? CGFloat(vy) : (webView.bounds.height - CGFloat(vy))
    let localPt = NSPoint(x: CGFloat(vx), y: localY)
    let winPt = webView.convert(localPt, to: nil)
    let ts = ProcessInfo.processInfo.systemUptime
    if let down = NSEvent.mouseEvent(
      with: .leftMouseDown,
      location: winPt,
      modifierFlags: [],
      timestamp: ts,
      windowNumber: win.windowNumber,
      context: nil,
      eventNumber: 0,
      clickCount: 1,
      pressure: 1.0
    ) {
      webView.mouseDown(with: down)
    }
    if let up = NSEvent.mouseEvent(
      with: .leftMouseUp,
      location: winPt,
      modifierFlags: [],
      timestamp: ts + 0.03,
      windowNumber: win.windowNumber,
      context: nil,
      eventNumber: 0,
      clickCount: 1,
      pressure: 0.0
    ) {
      webView.mouseUp(with: up)
    }
  }

  private func dispatchNativeWebViewScroll(_ webView: WKWebView, vx: Double, vy: Double, deltaY: Double) {
    guard let win = webView.window else { return }
    // Convert DOM deltaY (positive = scroll down) into macOS wheel delta (negative = scroll down)
    let wheelPixels = Int32(max(-600, min(600, -deltaY)))
    guard let cg = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 1, wheel1: wheelPixels, wheel2: 0, wheel3: 0) else { return }
    let localY = webView.isFlipped ? CGFloat(vy) : (webView.bounds.height - CGFloat(vy))
    let winPt = webView.convert(NSPoint(x: CGFloat(vx), y: localY), to: nil)
    let screenPt = win.convertPoint(toScreen: winPt)
    if let mainH = NSScreen.screens.first?.frame.height {
      cg.location = CGPoint(x: screenPt.x, y: mainH - screenPt.y)
    }
    if let ev = NSEvent(cgEvent: cg) {
      webView.scrollWheel(with: ev)
    }
  }

  private func ensureMobileMirrorView(_ accId: String) async throws -> MobileMirrorView {
    guard let acc = store.accounts.first(where: { $0.id == accId }) else {
      throw AppError("账号不存在")
    }
    let mirrorW: CGFloat = 390
    let mirrorH: CGFloat = 680
    if mobileMirrorWindow == nil {
      let win = NSWindow(
        contentRect: NSRect(x: 0, y: 0, width: mirrorW, height: mirrorH),
        styleMask: [.borderless],
        backing: .buffered,
        defer: false
      )
      win.isOpaque = false
      win.backgroundColor = .white
      win.alphaValue = 0.01
      win.ignoresMouseEvents = true
      win.isExcludedFromWindowsMenu = true
      win.hasShadow = false
      win.collectionBehavior = [.canJoinAllSpaces, .ignoresCycle, .stationary]
      let cv = NSView(frame: NSRect(x: 0, y: 0, width: mirrorW, height: mirrorH))
      cv.wantsLayer = true
      win.contentView = cv
      win.orderBack(nil)
      mobileMirrorWindow = win
      mobileMirrorContainer = cv
    }

    let entry: MobileMirrorView
    if let existing = mobileMirrorPool[accId] {
      existing.lastUsedMs = nowMs()
      entry = existing
    } else {
      if mobileMirrorPool.count >= 3,
         let victim = mobileMirrorPool.values.filter({ $0.accountId != accId }).min(by: { $0.lastUsedMs < $1.lastUsedMs }) {
        victim.webView.stopLoading()
        victim.webView.removeFromSuperview()
        mobileMirrorPool.removeValue(forKey: victim.accountId)
      }
      entry = MobileMirrorView(accountId: accId, account: acc, frame: NSRect(x: 0, y: 0, width: mirrorW, height: mirrorH))
      mobileMirrorPool[accId] = entry
      mobileMirrorContainer?.addSubview(entry.webView)
    }

    activeMobileMirrorAccountId = accId
    for (id, mv) in mobileMirrorPool {
      mv.webView.isHidden = (id != accId)
    }
    mobileMirrorWindow?.orderBack(nil)

    if !entry.ready {
      for _ in 0..<24 where !entry.ready {
        try? await Task.sleep(nanoseconds: 220_000_000)
      }
      try? await Task.sleep(nanoseconds: 350_000_000)
    }
    return entry
  }

  private func fastFrameHash(_ data: Data) -> String {
    var h: UInt64 = 14695981039346656037
    let step = max(1, data.count / 512)
    var i = 0
    data.withUnsafeBytes { raw in
      guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
      while i < data.count {
        h ^= UInt64(ptr[i])
        h &*= 1099511628211
        i += step
      }
    }
    h ^= UInt64(data.count)
    h &*= 1099511628211
    return String(h, radix: 16)
  }

  private func captureMobileMirrorFrame(_ webView: WKWebView) async -> (dataUrl: String, hash: String)? {
    let bounds = webView.bounds
    guard bounds.width >= 100, bounds.height >= 100 else { return nil }
    webView.isHidden = false
    webView.needsLayout = true
    webView.needsDisplay = true
    webView.layoutSubtreeIfNeeded()

    let cfg = WKSnapshotConfiguration()
    cfg.rect = bounds
    cfg.snapshotWidth = NSNumber(value: 520)
    // afterScreenUpdates = false prevents WebKit from stalling for seconds on occluded/orderBack windows!
    cfg.afterScreenUpdates = false
    guard let img = try? await webView.takeSnapshot(configuration: cfg),
          let cgImg = img.cgImage(forProposedRect: nil, context: nil, hints: nil) else {
      return nil
    }
    let rep = NSBitmapImageRep(cgImage: cgImg)
    var jpegData = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.58])
    if let d = jpegData, d.count > 85_000 {
      if let smaller = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.42]) {
        jpegData = smaller
      }
    }
    if let d = jpegData, d.count > 130_000 {
      if let smaller = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.32]) {
        jpegData = smaller
      }
    }
    guard let finalData = jpegData, !finalData.isEmpty else { return nil }
    let hash = fastFrameHash(finalData)
    return ("data:image/jpeg;base64,\(finalData.base64EncodedString())", hash)
  }

  private func readChatWithHydrationRetry(_ entry: WarmMuseView, maxAttempts: Int = 6) async -> [String: Any] {
    var lastObj: [String: Any] = [:]
    let tries = max(1, maxAttempts)
    for attempt in 0..<tries {
      let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
      let obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      lastObj = obj
      let msgs = (obj["messages"] as? [[String: Any]]) ?? []
      let hasComposer = (obj["hasComposer"] as? Bool) ?? false
      let bodyLen = (obj["bodyLen"] as? Int) ?? 0
      if !msgs.isEmpty { break }
      // If composer is ready and page body has settled after 1 extra pass, accept empty conversation
      if hasComposer && bodyLen >= 80 && attempt >= 2 { break }
      if attempt < tries - 1 {
        try? await Task.sleep(nanoseconds: 450_000_000)
      }
    }
    return lastObj
  }

  // MARK: - Bound-device dispatch RPC (docs/remote-relay.md §7)

  /// Methods a bound Android device may call. 1.12.0 adds the
  /// remote-host UI set (snapshot/chat/group read+send) so the phone
  /// renders the original Switcher shell with live Mac data — the
  /// device is SAS-paired and Mac-confirmed, and every frame is E2E
  /// encrypted. Still excluded for bound callers: spaces, arbitrary
  /// navigation/interaction, mobile mirror, switch-best, and legacy
  /// approvePending — confirmation decisions go through the dedicated
  /// signed relay.decideConfirmation path below, never approvePending.
  static let boundRelayMethods: Set<String> = [
    "relay.hostInfo", "relay.dispatchMembers", "relay.dispatchGroups",
    "relay.dispatchCreateGroup", "relay.dispatch", "relay.dispatchStatus",
    "relay.dispatchReplies", "relay.dispatchNudge", "relay.confirmations",
    "relay.decideConfirmation",
    // 1.13.7 logout commands/acks (no cookie) may use relay or LAN.
    // relay.loginSyncPull is deliberately NOT in this set: cookies
    // only ever travel the LAN E2E channel (see handleRelayRpc).
    "relay.loginSyncCommands", "relay.loginSyncAck",
    // Remote-host UI (original shell, relay data):
    "relay.snapshot", "relay.getChat", "relay.loadEarlierChat",
    "relay.sendChat", "relay.newChat", "relay.listThreads",
    "relay.selectThread", "relay.getGroup", "relay.sendGroup", "relay.getDirect",
    "relay.setGroupWorkflow", "relay.refreshQuota", "relay.setChatIsolation",
    // 1.13.9 remote attachments: bound-device E2E only (relay or
    // LAN-E2E); legacy/token LAN callers are rejected in the router.
    "relay.attachmentBegin", "relay.attachmentChunk",
    "relay.attachmentStatus", "relay.attachmentFinish",
    "relay.attachmentAbort",
    // 1.13.11 media download (Mac -> phone): bound-device E2E only.
    "relay.mediaInfo", "relay.mediaChunk",
  ]

  /// Bound methods that only read Mac state; they get a higher rate
  /// budget because the phone polls chat/group while replies stream.
  static let boundReadOnlyMethods: Set<String> = [
    "relay.hostInfo", "relay.dispatchMembers", "relay.dispatchGroups",
    "relay.dispatchStatus", "relay.dispatchReplies", "relay.confirmations",
    "relay.snapshot", "relay.getChat", "relay.loadEarlierChat",
    "relay.listThreads", "relay.getGroup", "relay.getDirect", "relay.mediaInfo",
  ]

  /// Attachment channel decided from the frame source: a bound
  /// device inside the LAN E2E session (or the plain LAN endpoint
  /// for hostInfo) is LAN; every relay caller is relay. A client
  /// declaration in params is never consulted for limits.
  private func remoteAttachmentChannel(
    _ caller: RelayCaller
  ) -> RemoteAttachmentCore.Channel {
    switch caller {
    case .boundDeviceLan, .lan: return .lan
    case .boundDevice, .legacyRelay: return .relay
    }
  }

  private func boundRateLimitOk(
    deviceId: String, method: String,
    channel: RemoteAttachmentCore.Channel = .relay
  ) -> Bool {
    let now = nowMs()
    // 1.12.0: the remote-host UI polls getChat/getGroup every few
    // seconds while a reply streams, so read-only methods get a
    // larger budget; writes stay tight and message-sending methods
    // (dispatch/sendChat/sendGroup) are capped separately.
    let isRead = Self.boundReadOnlyMethods.contains(method)
    // Attachment chunks (192KiB each): relay allows 100MB total
    // (~534 chunks) per message, LAN is size-unlimited, so the chunk
    // budget is channel-aware and sized to never throttle a
    // legitimate upload mid-file (sequential RPCs stay far below
    // this; it only bounds a flooding bound device).
    let isChunk = method == "relay.attachmentChunk"
      || method == "relay.mediaChunk"
    let limit = isChunk
      ? (channel == .lan ? 6000 : 2000)
      : isRead ? 240 : 60
    // Chunk frames use their own bucket: a large upload (hundreds of
    // chunks) must not starve the phone's polling/send RPCs for the
    // following minute, and vice versa.
    let bucketKey = isChunk ? deviceId + "|chunk" : deviceId
    var stamps = (boundRpcTimestamps[bucketKey] ?? []).filter { now - $0 < 60_000 }
    guard stamps.count < limit else {
      boundRpcTimestamps[bucketKey] = stamps
      return false
    }
    if method == "relay.dispatch" || method == "relay.sendChat"
      || method == "relay.sendGroup" {
      var dispatchStamps = (boundDispatchTimestamps[deviceId] ?? [])
        .filter { now - $0 < 60_000 }
      guard dispatchStamps.count < 20 else {
        boundDispatchTimestamps[deviceId] = dispatchStamps
        return false
      }
      dispatchStamps.append(now)
      boundDispatchTimestamps[deviceId] = dispatchStamps
    }
    stamps.append(now)
    boundRpcTimestamps[bucketKey] = stamps
    return true
  }

  /// Parse attachmentUploadIds (1.13.9): nil when absent, empty array
  /// marker via `invalid` when present but malformed.
  private func remoteAttachmentUploadIds(
    _ params: [String: Any]
  ) -> (ids: [String], invalid: Bool) {
    guard let raw = params["attachmentUploadIds"] else { return ([], false) }
    guard let ids = raw as? [String],
          ids.count <= RemoteAttachmentCore.maxCount,
          ids.allSatisfy({ !$0.isEmpty && $0.count <= 64 }) else {
      return ([], true)
    }
    return (ids, false)
  }

  /// Cap a relay chat payload for the 512 KiB relay frame: truncate
  /// very long message bodies, keep only the newest 80 messages, and
  /// drop oversized inline data: images (http(s) image URLs pass).
  private func sanitizeRelayMessages(_ raw: [[String: Any]]) -> [[String: Any]] {
    raw.suffix(80).map { m in
      var item: [String: Any] = [
        "role": (m["role"] as? String) ?? "assistant",
        "content": String(((m["content"] as? String) ?? "").prefix(12_000)),
      ]
      if let images = m["images"] as? [String] {
        let kept = images.filter {
          $0.hasPrefix("http://") || $0.hasPrefix("https://")
            || ($0.hasPrefix("data:image/") && $0.count <= 180_000)
        }.prefix(4)
        if !kept.isEmpty { item["images"] = Array(kept) }
      }
      return item
    }
  }

  /// Recursively strip Mac-local paths from a dispatch payload before it
  /// leaves this machine (files[].localPath and any nested copy).
  private func stripLocalPaths(_ value: Any) -> Any {
    if var dict = value as? [String: Any] {
      dict.removeValue(forKey: "localPath")
      for (k, v) in dict { dict[k] = stripLocalPaths(v) }
      return dict
    }
    if let arr = value as? [Any] { return arr.map { stripLocalPaths($0) } }
    return value
  }

  /// Remote-approval window: a card may be decided from a bound phone
  /// only within 60 minutes of arriving. After that the phone is told
  /// it expired and the card stays on the Mac — timeout never defaults
  /// to approve (or deny); it only closes the remote path.
  static let remoteApprovalWindowMs: Int64 = 60 * 60 * 1000

  private func confirmationCardId(
    kind: String, containerId: String, messageId: String, approvalId: String
  ) -> String {
    "\(kind):\(containerId):\(messageId):\(approvalId)"
  }

  private func confirmationItem(
    kind: String, containerId: String, messageId: String,
    approval: GroupApprovalRecord, member: String, group: String,
    sinceMs: Int64, dispatchId: String?
  ) -> [String: Any] {
    let expiresAtMs = sinceMs + Self.remoteApprovalWindowMs
    var item: [String: Any] = [
      "cardId": confirmationCardId(
        kind: kind, containerId: containerId, messageId: messageId,
        approvalId: approval.approvalId),
      "kind": kind,
      "member": member,
      "group": group,
      "status": "waiting_confirmation",
      "sinceMs": sinceMs,
      "expiresAtMs": expiresAtMs,
      "expired": nowMs() > expiresAtMs,
      "summary": String(approval.summary.prefix(2000)),
      "options": approval.options.prefix(8).map { opt in
        [
          "label": String(opt.label.prefix(120)),
          "decision": opt.decision,
          "destructive": opt.destructive ?? false,
        ] as [String: Any]
      },
      "messageId": messageId,
      "canDecideRemotely": true,
      "source": kind,
    ]
    if let dispatchId { item["dispatchId"] = dispatchId }
    if let hint = approval.displayHint, !hint.isEmpty {
      item["displayHint"] = String(hint.prefix(500))
    }
    if let inputMode = approval.inputMode, !inputMode.isEmpty {
      item["inputMode"] = inputMode
    }
    return item
  }

  /// Structured pending-confirmation list for bound devices: which
  /// account, which group/chat/job, what operation (summary) and the
  /// card's own options — so the phone shows what it would approve.
  /// Covers group dispatch, direct chats and memory-backup jobs.
  /// 1.13.9: account-page DOM cards are listed too (kind=account,
  /// source labelled) but canDecideRemotely=false — they carry no
  /// protocol approvalId/structured options, so a phone decision
  /// could not be bound to the exact card safely; the phone shows
  /// them with disabled buttons and the user decides on the Mac
  /// account page. No remote window applies (expiresAtMs=0): the
  /// card stays listed until the monitor confirms it is gone.
  private func relayConfirmationsPayload() -> [String: Any] {
    var items: [[String: Any]] = []
    var dispatchByMessageId: [String: String] = [:]
    for (dispatchId, rec) in dispatchRecords {
      guard let group = store.groupChats.first(where: { $0.id == rec.groupId })
      else { continue }
      for m in group.messages
      where m.role == "assistant" && m.status == "waiting_approval"
        && m.createdAtMs >= rec.createdAtMs - 5000
        && (rec.targets.isEmpty || (m.sender.map { rec.targets.contains($0) } ?? false)) {
        dispatchByMessageId[m.id] = dispatchId
      }
    }
    for group in store.groupChats {
      for m in group.messages
      where m.role == "assistant" && m.status == "waiting_approval" {
        guard let approval = m.protocolApproval else { continue }
        items.append(confirmationItem(
          kind: "group", containerId: group.id, messageId: m.id,
          approval: approval, member: m.senderName, group: group.name,
          sinceMs: approval.receivedAtMs ?? m.createdAtMs,
          dispatchId: dispatchByMessageId[m.id]))
      }
    }
    for chat in store.directChats {
      for m in chat.messages
      where m.role == "assistant" && m.status == "waiting_approval" {
        guard let approval = m.protocolApproval else { continue }
        items.append(confirmationItem(
          kind: "direct", containerId: chat.id, messageId: m.id,
          approval: approval, member: m.senderName, group: chat.title,
          sinceMs: approval.receivedAtMs ?? m.createdAtMs,
          dispatchId: nil))
      }
    }
    for job in memoryJobs.values {
      guard let approval = job.approval else { continue }
      items.append(confirmationItem(
        kind: "memory", containerId: job.id, messageId: "-",
        approval: approval, member: job.accountAlias,
        group: job.kind == "restore" ? "记忆恢复" : "记忆备份",
        sinceMs: approval.receivedAtMs ?? nowMs(),
        dispatchId: nil))
    }
    if approvalNotifyConfig.monitorAccountPageApprovals {
      let structuredAliases = Set(
        items.compactMap { $0["member"] as? String })
      let structuredIds = Set(store.accounts
        .filter { structuredAliases.contains($0.alias) }.map(\.id))
      let visible = AccountApprovalMonitorCore.visibleObservations(
        Array(accountApprovalObservations.values),
        structuredAccountIds: structuredIds)
      for obs in visible {
        items.append([
          "cardId": obs.cardId,
          "kind": "account",
          "member": obs.accountAlias,
          "group": obs.container,
          "status": "waiting_confirmation",
          "sinceMs": obs.firstSeenMs,
          "expiresAtMs": Int64(0),
          "expired": false,
          "summary": ApprovalNotifyCore.sanitize(obs.summary, maxChars: 500),
          "displayHint": "来源：账号页面（Mac WebView）。此类确认卡没有协议 "
            + "approvalId，手机不能代批，请回 Mac 打开「\(obs.accountAlias)」"
            + "账号页面处理；不会自动批准。",
          "options": obs.options.enumerated().map { idx, label in
            [
              "label": label,
              "decision": "account_page_only:\(idx)",
              "destructive": AccountApprovalMonitorCore
                .isDestructiveOption(label),
            ] as [String: Any]
          },
          "messageId": "-",
          "canDecideRemotely": false,
          "source": "account_page",
        ])
      }
    }
    items.sort { (($0["sinceMs"] as? Int64) ?? 0) < (($1["sinceMs"] as? Int64) ?? 0) }
    // 1.13.5 approval-sync history: every resolved card the phone
    // might still show as pending — phone decisions (relay/LAN),
    // Mac-side decisions, and remote-window expiries — keyed by
    // cardId with result/time/source so the phone can remove the
    // pending card and file it under 已审批/历史 on either transport,
    // and reconcile by pending-set difference on reconnect/refresh.
    var history: [[String: Any]] = store.approvalAudit.suffix(50).map {
      [
        "cardId": $0.cardId ?? "",
        "member": $0.member, "group": $0.group, "kind": $0.kind,
        "decision": $0.decision,
        "decisionLabel": $0.decisionLabel, "atMs": $0.atMs,
        "result": $0.result,
        "source": $0.source ?? "phone-relay",
        "deviceName": $0.deviceName,
        "summary": String($0.summary.prefix(200)),
      ]
    }
    // Expired remote window: card still waits on the Mac (timeout
    // never auto-approves), but for the phone it is resolved —
    // synthesize an expired history entry. A later real decision
    // for the same cardId supersedes it on the phone.
    let decidedCardIds = Set(store.approvalAudit.compactMap(\.cardId))
    for item in items where (item["expired"] as? Bool) == true {
      let cardId = (item["cardId"] as? String) ?? ""
      guard !cardId.isEmpty, !decidedCardIds.contains(cardId) else { continue }
      history.append([
        "cardId": cardId,
        "member": (item["member"] as? String) ?? "",
        "group": (item["group"] as? String) ?? "",
        "kind": (item["kind"] as? String) ?? "group",
        "decision": "",
        "decisionLabel": "已过期",
        "atMs": (item["expiresAtMs"] as? Int64) ?? nowMs(),
        "result": "expired",
        "source": "mac",
        "deviceName": "Mac",
        "summary": String(((item["summary"] as? String) ?? "").prefix(200)),
      ])
    }
    history.sort {
      (($0["atMs"] as? Int64) ?? 0) > (($1["atMs"] as? Int64) ?? 0)
    }
    history = Array(history.prefix(50))
    return [
      "confirmations": items,
      "history": history,
      "remoteApprovalAllowed": store.settings.relay.allowRemoteApproval,
      "serverNowMs": nowMs(),
    ]
  }


  // MARK: - Dispatch API read-only single chats (1.13.0)

  /// Resolve ?account= by alias (成员别名) or account id.
  private func dispatchResolveAccount(_ query: [String: String]) throws -> MuseAccountRecord {
    let name = (query["account"] ?? query["member"] ?? "")
      .trimmingCharacters(in: .whitespacesAndNewlines)
    guard !name.isEmpty else { throw AppError("account required (e.g. ?account=成员甲)") }
    guard let acc = store.accounts.first(where: { $0.alias == name || $0.id == name })
    else { throw AppError("account not found: \(name)") }
    return acc
  }

  /// GET /sessions?account=成员甲&limit=30 — muse.ai threads of that
  /// account (relay.listThreads read path) plus MuseMux direct chats.
  /// Read-only: never sends, never approves. May warm the account
  /// WebView / open its side-chat list, same as the phone remote UI.
  func dispatchReadSessions(_ query: [String: String]) async throws -> [String: Any] {
    let acc = try dispatchResolveAccount(query)
    let limit = DispatchApiServer.clampLimit(query["limit"], default: 30, max: 100)
    let res = await handleRelayRpc(
      method: "relay.listThreads", params: ["accountId": acc.id], caller: .lan)
    guard res.ok, let data = res.data as? [String: Any] else {
      throw AppError(res.error ?? "listThreads failed")
    }
    var seen = Set<String>()
    var sessions: [[String: Any]] = []
    let rawThreads = ((data["threads"] as? [[String: Any]]) ?? [])
      + ((data["sideChats"] as? [[String: Any]]) ?? [])
    for t in rawThreads {
      let href = ((t["href"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
      let title = ((t["title"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
      let key = href.isEmpty ? "title:\(title)" : href
      if title.isEmpty && href.isEmpty { continue }
      if seen.contains(key) { continue }
      seen.insert(key)
      sessions.append([
        "session": href.isEmpty ? title : href,
        "title": String(title.prefix(120)),
        "preview": String(((t["preview"] as? String) ?? "").prefix(120)),
        "active": (t["active"] as? Bool) ?? false,
        "unread": (t["unread"] as? Bool) ?? false,
        "isSideChat": (t["isSideChat"] as? Bool) ?? false,
        "source": "muse",
      ])
      if sessions.count >= limit { break }
    }
    let direct: [[String: Any]] = store.directChats
      .filter { $0.member.kind == "muse" && $0.member.id == acc.id }
      .sorted { $0.updatedAtMs > $1.updatedAtMs }
      .prefix(limit)
      .map { chat in
        [
          "session": "direct:\(chat.id)",
          "title": String(chat.title.prefix(120)),
          "messageCount": chat.messages.count,
          "updatedAtMs": chat.updatedAtMs,
          "waitingApproval": chat.messages.contains { $0.status == "waiting_approval" },
          "source": "direct",
        ] as [String: Any]
      }
    return [
      "account": acc.alias,
      "authState": acc.authState,
      "currentTitle": (data["title"] as? String) ?? "Muse",
      "sessions": sessions,
      "directChats": direct,
      "waitingApprovalCards": collectApprovalCards().filter { $0.account == acc.alias }.count,
      "limit": limit,
    ]
  }

  /// GET /messages?account=成员甲&session=<href|direct:id>&limit=20
  /// No session = the account page's current thread (pure read).
  /// A non-current muse thread is opened first (relay.selectThread,
  /// like the phone) — refused while that account is busy/waiting so
  /// a running task's page is never switched under it. Direct chats
  /// are read from the local record. Never sends, never approves.
  func dispatchReadMessages(_ query: [String: String]) async throws -> [String: Any] {
    let acc = try dispatchResolveAccount(query)
    let limit = DispatchApiServer.clampLimit(query["limit"], default: 20, max: 50)
    let session = (query["session"] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)

    if session.hasPrefix("direct:") {
      let chatId = String(session.dropFirst("direct:".count))
      guard let chat = store.directChats.first(where: {
        $0.id == chatId && $0.member.kind == "muse" && $0.member.id == acc.id
      }) else { throw AppError("direct chat not found for account \(acc.alias)") }
      let msgs: [[String: Any]] = chat.messages.suffix(limit).map { m in
        [
          "role": m.role,
          "sender": m.senderName,
          "status": m.status == "waiting_approval" ? "waiting_confirmation" : m.status,
          "content": String(m.content.prefix(4000)),
          "createdAtMs": m.createdAtMs,
        ] as [String: Any]
      }
      return [
        "account": acc.alias, "session": session, "source": "direct",
        "title": chat.title, "messages": msgs,
        "count": msgs.count, "total": chat.messages.count, "limit": limit,
        "hasPendingApproval": chat.messages.contains { $0.status == "waiting_approval" },
      ]
    }

    // Locate the target thread first (also validates the session id).
    let listRes = await handleRelayRpc(
      method: "relay.listThreads", params: ["accountId": acc.id], caller: .lan)
    guard listRes.ok, let listData = listRes.data as? [String: Any] else {
      throw AppError(listRes.error ?? "listThreads failed")
    }
    let threads = ((listData["threads"] as? [[String: Any]]) ?? [])
      + ((listData["sideChats"] as? [[String: Any]]) ?? [])
    let active = threads.first(where: { ($0["active"] as? Bool) == true })
    var target = active
    if !session.isEmpty {
      target = threads.first(where: {
        (($0["href"] as? String) ?? "") == session
          || (($0["title"] as? String) ?? "") == session
      })
      guard target != nil else {
        throw AppError("session not found for account \(acc.alias); list via /sessions first")
      }
    }
    let targetActive = (target?["active"] as? Bool) ?? session.isEmpty
    let chatRes: (ok: Bool, data: Any?, error: String?)
    if targetActive || session.isEmpty {
      chatRes = await handleRelayRpc(
        method: "relay.getChat", params: ["accountId": acc.id], caller: .lan)
    } else {
      let botBusy = ["working", "needs_auth"].contains(accountBotStates[acc.id] ?? "")
      let msgBusy = store.groupChats.contains { g in
        g.messages.contains {
          $0.sender?.kind == "muse" && $0.sender?.id == acc.id
            && ["sending", "streaming", "waiting_approval"].contains($0.status)
        }
      } || store.directChats.contains { c in
        c.member.id == acc.id && c.messages.contains {
          ["sending", "streaming", "waiting_approval"].contains($0.status)
        }
      }
      guard !botBusy && !msgBusy else {
        throw AppError("account busy: only the current session is readable right now; retry when idle")
      }
      chatRes = await handleRelayRpc(
        method: "relay.selectThread",
        params: [
          "accountId": acc.id,
          "href": (target?["href"] as? String) ?? "",
          "label": (target?["title"] as? String) ?? "",
        ],
        caller: .lan)
    }
    guard chatRes.ok, let chat = chatRes.data as? [String: Any] else {
      throw AppError(chatRes.error ?? "getChat failed")
    }
    let rawMsgs = (chat["messages"] as? [[String: Any]]) ?? []
    let msgs: [[String: Any]] = rawMsgs.suffix(limit).map { m in
      var item: [String: Any] = [
        "role": (m["role"] as? String) ?? "assistant",
        "content": String(((m["content"] as? String) ?? "").prefix(4000)),
      ]
      if let images = m["images"] as? [String], !images.isEmpty {
        item["imageCount"] = images.count
      }
      return item
    }
    return [
      "account": acc.alias,
      "session": ((target?["href"] as? String) ?? "").isEmpty
        ? ((chat["url"] as? String) ?? "") : (target?["href"] as? String) ?? "",
      "source": "muse",
      "title": (chat["title"] as? String) ?? "Muse",
      "isGenerating": (chat["isGenerating"] as? Bool) ?? false,
      "hasPendingApproval": (chat["hasPendingApproval"] as? Bool) ?? false,
      "messages": msgs,
      "count": msgs.count, "total": rawMsgs.count, "limit": limit,
    ]
  }


  /// Record a resolved confirmation card in the approval history so
  /// phones sync it out of 待审批 into 已审批/历史 with result, time
  /// and source (1.13.5). Called by the Mac-side decide paths
  /// (group/direct/memory); remote phone decisions already audit in
  /// handleDecideConfirmation, and the cardId dedupe here keeps one
  /// record per card. Never decides anything by itself.
  func recordApprovalResolution(
    kind: String, containerId: String, messageId: String,
    approval: GroupApprovalRecord, member: String, group: String,
    decision: String, source: String = "mac"
  ) {
    let cardId = confirmationCardId(
      kind: kind, containerId: containerId, messageId: messageId,
      approvalId: approval.approvalId)
    if store.approvalAudit.contains(where: { $0.cardId == cardId }) {
      return
    }
    let label = approval.options.first(where: { $0.decision == decision })?.label
      ?? decision
    store.approvalAudit.append(ApprovalAuditRecord(
      id: UUID().uuidString.lowercased(), cardId: cardId, source: source,
      atMs: nowMs(), deviceId: source == "mac" ? "mac" : "",
      deviceName: source == "mac" ? "Mac" : "",
      kind: kind, member: member, group: group, decision: decision,
      decisionLabel: label,
      summary: String(approval.summary.prefix(500)),
      clientRequestId: "", result: "resumed", resultAtMs: nowMs()))
    if store.approvalAudit.count > 200 {
      store.approvalAudit.removeFirst(store.approvalAudit.count - 200)
    }
    phase2Log("approval-resolution source=\(source) member=\(member) decision=\(decision)")
    persistAndEmit()
    relayService?.sendBoundEvent(
      event: "confirmation.decided",
      data: ["cardId": cardId, "decision": decision, "source": source])
  }

  // MARK: - 1.13.7 login-state sync to bound phone + phone logout
  //
  // Default OFF, never automatic. Flow: user ticks accounts + confirms
  // the risk dialog on this Mac -> one-time offer (5 min, one bound
  // device) -> phone pulls inside the LAN E2E session with a signed
  // nonce -> Mac returns only whitelisted muse.ai/meta.com cookies
  // for the ticked accounts and consumes the offer. The public relay
  // can never carry cookies (method absent from its whitelist and
  // rejected in handleRelayRpc). Logout commands carry no cookie and
  // may travel relay or LAN; they only clear the phone's local login
  // state — they do not sign the account out anywhere else and do
  // not affect this Mac. Cookie values are never logged or audited.

  private func loginSyncAudit(
    action: String, deviceId: String, deviceName: String,
    aliases: [String], cookieCount: Int = 0, detail: String = ""
  ) {
    store.loginSyncAudit.append(LoginSyncAuditRecord(
      id: UUID().uuidString.lowercased(), atMs: nowMs(), action: action,
      deviceId: deviceId, deviceName: deviceName,
      accountAliases: aliases, cookieCount: cookieCount, detail: detail))
    if store.loginSyncAudit.count > 200 {
      store.loginSyncAudit.removeFirst(store.loginSyncAudit.count - 200)
    }
    phase2Log("login-sync \(action) device=\(deviceName) accounts=\(aliases.count) cookies=\(cookieCount)")
  }

  func createLoginSyncOffer(deviceId: String, accountIds: [String]) throws {
    guard store.settings.relay.enabled else {
      throw AppError("请先开启「手机互联」，再同步登录态到手机")
    }
    guard let device = store.settings.relay.devices
      .first(where: { $0.deviceId == deviceId }) else {
      throw AppError("目标手机未绑定：登录态只能同步到已绑定设备")
    }
    // De-dupe, keep tick order, every id must be a real Mac account.
    var seen: Set<String> = []
    let picked = accountIds.filter { seen.insert($0).inserted }
    guard !picked.isEmpty else {
      throw AppError("请至少勾选一个要同步的账号（默认不全选）")
    }
    for id in picked where !store.accounts.contains(where: { $0.id == id }) {
      throw AppError("勾选的账号不存在，已取消同步")
    }
    let aliases = picked.compactMap { id in
      store.accounts.first(where: { $0.id == id })?.alias
    }
    pendingLoginSyncOffer = PendingLoginSyncOffer(
      id: UUID().uuidString.lowercased(), deviceId: deviceId,
      accountIds: picked, createdAtMs: nowMs(),
      expiresAtMs: nowMs() + 300_000)
    loginSyncAudit(action: "offer_created", deviceId: deviceId,
                   deviceName: device.deviceName, aliases: aliases,
                   detail: "等待手机在局域网内接收（5 分钟内有效）")
    notice = "已准备同步 \(aliases.count) 个账号到「\(device.deviceName)」：5 分钟内在手机设置里点「接收同步登录态」（需同一局域网）"
  }

  private func handleLoginSyncPull(
    params: [String: Any], deviceId: String
  ) async -> (ok: Bool, data: Any?, error: String?) {
    func reject(_ error: String) -> (ok: Bool, data: Any?, error: String?) {
      phase2Log("login-sync reject code=\(error.split(separator: ":").first.map(String.init) ?? "unknown")")
      return (false, nil, error)
    }
    guard let device = store.settings.relay.devices
      .first(where: { $0.deviceId == deviceId }) else {
      return reject("device_revoked: 该设备未绑定或已被撤销")
    }
    guard let nonce = (params["nonce"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          let nonceData = RemoteCrypto.b64urlDecode(nonce), nonceData.count == 16,
          let ts = (params["ts"] as? NSNumber)?.int64Value,
          let sigB64 = params["sig"] as? String, !sigB64.isEmpty
    else {
      return reject("invalid_params: 登录态接收缺少 nonce/ts/sig")
    }
    guard abs(nowMs() - ts) <= 90_000 else {
      return reject("clock_skew: 手机与电脑系统时间偏差超过 90 秒")
    }
    guard let idPubDer = RemoteCrypto.b64urlDecode(device.idPub),
          let deviceKey = try? P256.Signing.PublicKey(derRepresentation: idPubDer),
          let sigDer = RemoteCrypto.b64urlDecode(sigB64),
          let signature = try? P256.Signing.ECDSASignature(derRepresentation: sigDer),
          deviceKey.isValidSignature(
            signature,
            for: Data(RemoteCrypto.loginSyncPullSigningString(
              deviceId: deviceId, nonce: nonce, ts: ts).utf8))
    else {
      return reject("bad_signature: 登录态接收签名校验失败，已拒绝")
    }
    let now = nowMs()
    seenLoginSyncNonces = seenLoginSyncNonces.filter { now - $0.value < 600_000 }
    let nonceKey = "\(deviceId)+\(nonce)"
    guard seenLoginSyncNonces[nonceKey] == nil else {
      return reject("replay_detected: 登录态接收 nonce 已使用，疑似重放，已拒绝")
    }
    seenLoginSyncNonces[nonceKey] = now
    guard let offer = pendingLoginSyncOffer else {
      return reject("login_sync_no_offer: Mac 尚未发起同步：请先在 Mac「手机互联 → 同步登录态到手机」勾选账号并确认，再回手机接收")
    }
    guard offer.deviceId == deviceId else {
      return reject("login_sync_wrong_device: 本次同步是发给另一台已绑定手机的，已拒绝")
    }
    guard offer.expiresAtMs > now else {
      pendingLoginSyncOffer = nil
      loginSyncAudit(action: "rejected", deviceId: deviceId,
                     deviceName: device.deviceName, aliases: [],
                     detail: "offer 已过期")
      persistAndEmit()
      return reject("login_sync_expired: 本次同步已过期（5 分钟），请在 Mac 重新勾选确认")
    }
    // One-time: consume before reading cookies so no retry/replay can
    // ever pull twice, even if the response is lost in transit.
    pendingLoginSyncOffer = nil
    var accountsPayload: [[String: Any]] = []
    var deliveredAliases: [String] = []
    var totalCookies = 0
    for accountId in offer.accountIds {
      guard let acc = store.accounts.first(where: { $0.id == accountId }) else { continue }
      let cookies = filterLoginSyncCookies(await readCookies(fromAccountId: accountId))
      if cookies.isEmpty { continue }
      let cookieObjs = (try? toJsonObj(cookies)) as? [[String: Any]] ?? []
      if cookieObjs.isEmpty { continue }
      var item: [String: Any] = [
        "accountId": acc.id, "alias": acc.alias, "cookies": cookieObjs,
      ]
      if let email = acc.email, !email.isEmpty { item["email"] = email }
      accountsPayload.append(item)
      deliveredAliases.append(acc.alias)
      totalCookies += cookieObjs.count
      // Registry for「手机登录态管理」/ remote logout.
      store.syncedLogins.removeAll {
        $0.deviceId == deviceId && $0.accountId == accountId
      }
      store.syncedLogins.append(SyncedLoginRecord(
        deviceId: deviceId, deviceName: device.deviceName,
        accountId: accountId, accountAlias: acc.alias,
        syncedAtMs: now, cookieCount: cookieObjs.count,
        status: "active", logoutCommandId: nil,
        logoutRequestedAtMs: nil, loggedOutAtMs: nil))
    }
    if accountsPayload.isEmpty {
      loginSyncAudit(action: "rejected", deviceId: deviceId,
                     deviceName: device.deviceName, aliases: [],
                     detail: "勾选账号无可用登录 Cookie（可能未登录或已失效）")
      persistAndEmit()
      return reject("login_sync_empty: 勾选账号在 Mac 上没有可用登录态（未登录或已失效），请先在 Mac 登录后重试，或在手机手动登录")
    }
    loginSyncAudit(action: "delivered", deviceId: deviceId,
                   deviceName: device.deviceName,
                   aliases: deliveredAliases, cookieCount: totalCookies,
                   detail: "局域网加密通道一次性交付")
    notice = "已把 \(deliveredAliases.count) 个账号登录态同步到「\(device.deviceName)」"
    persistAndEmit()
    return (true, [
      "accounts": accountsPayload,
      "deliveredAtMs": now,
      "hostName": Host.current().localizedName ?? ProcessInfo.processInfo.hostName,
    ], nil)
  }

  func requestPhoneLogout(deviceId: String, accountId: String) throws {
    guard let idx = store.syncedLogins.firstIndex(where: {
      $0.deviceId == deviceId && $0.accountId == accountId
    }) else {
      throw AppError("该账号没有同步到这台手机，不能下发登出（未同步账号不可操作）")
    }
    guard store.syncedLogins[idx].status != "logged_out" else {
      throw AppError("该账号已在手机登出，无需重复下发")
    }
    if store.syncedLogins[idx].status == "logout_pending" {
      throw AppError("登出指令已下发，等待手机上线执行")
    }
    store.syncedLogins[idx].status = "logout_pending"
    store.syncedLogins[idx].logoutCommandId = UUID().uuidString.lowercased()
    store.syncedLogins[idx].logoutRequestedAtMs = nowMs()
    let rec = store.syncedLogins[idx]
    loginSyncAudit(action: "logout_requested", deviceId: deviceId,
                   deviceName: rec.deviceName, aliases: [rec.accountAlias],
                   detail: "等待手机上线执行（仅手机本地登出，不影响 Mac）")
    // Wake a relay-connected phone immediately; offline phones pull
    // the queued command on next connect (either channel).
    relayService?.sendBoundEvent(
      event: "login-sync.logout", data: ["deviceId": deviceId])
  }

  func requestPhoneLogoutAll(deviceId: String) throws -> Int {
    let targets = store.syncedLogins.filter {
      $0.deviceId == deviceId && $0.status == "active"
    }
    for rec in targets {
      try requestPhoneLogout(deviceId: deviceId, accountId: rec.accountId)
    }
    return targets.count
  }

  /// Pending logout commands for the calling bound device, each
  /// signed with the host identity key. No cookie data, ever.
  private func handleLoginSyncCommands(
    caller: RelayCaller
  ) async -> (ok: Bool, data: Any?, error: String?) {
    guard let deviceId = caller.boundDeviceId else {
      return (false, nil, "method_not_allowed: 登录态管理仅限已绑定设备")
    }
    guard store.settings.relay.devices.contains(where: { $0.deviceId == deviceId }) else {
      return (false, nil, "device_revoked: 该设备未绑定或已被撤销")
    }
    let pending = store.syncedLogins.filter {
      $0.deviceId == deviceId && $0.status == "logout_pending"
    }
    var commands: [[String: Any]] = []
    for rec in pending {
      guard let commandId = rec.logoutCommandId,
            let requestedAt = rec.logoutRequestedAtMs else { continue }
      let signText = RemoteCrypto.loginSyncLogoutSigningString(
        deviceId: deviceId, commandId: commandId,
        accountId: rec.accountId, requestedAtMs: requestedAt)
      let sig: String? = await withCheckedContinuation { cont in
        if let svc = relayService {
          svc.signHostMessage(signText) { cont.resume(returning: $0) }
        } else {
          cont.resume(returning: nil)
        }
      }
      guard let sig else {
        return (false, nil, "internal: Mac 主机签名不可用（如弹出钥匙串授权请点「始终允许」后重试）")
      }
      commands.append([
        "commandId": commandId, "accountId": rec.accountId,
        "alias": rec.accountAlias, "requestedAtMs": requestedAt,
        "sig": sig,
      ])
    }
    return (true, ["commands": commands], nil)
  }

  private func handleLoginSyncAck(
    params: [String: Any], caller: RelayCaller
  ) -> (ok: Bool, data: Any?, error: String?) {
    func reject(_ error: String) -> (ok: Bool, data: Any?, error: String?) {
      phase2Log("login-sync ack reject code=\(error.split(separator: ":").first.map(String.init) ?? "unknown")")
      return (false, nil, error)
    }
    guard let deviceId = caller.boundDeviceId else {
      return reject("method_not_allowed: 登录态管理仅限已绑定设备")
    }
    guard let device = store.settings.relay.devices
      .first(where: { $0.deviceId == deviceId }) else {
      return reject("device_revoked: 该设备未绑定或已被撤销")
    }
    guard let commandId = (params["commandId"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines), !commandId.isEmpty,
          let accountId = (params["accountId"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines), !accountId.isEmpty,
          let nonce = (params["nonce"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          let nonceData = RemoteCrypto.b64urlDecode(nonce), nonceData.count == 16,
          let ts = (params["ts"] as? NSNumber)?.int64Value,
          let sigB64 = params["sig"] as? String, !sigB64.isEmpty
    else {
      return reject("invalid_params: 登出回报缺少 commandId/accountId/nonce/ts/sig")
    }
    guard abs(nowMs() - ts) <= 90_000 else {
      return reject("clock_skew: 手机与电脑系统时间偏差超过 90 秒")
    }
    guard let idPubDer = RemoteCrypto.b64urlDecode(device.idPub),
          let deviceKey = try? P256.Signing.PublicKey(derRepresentation: idPubDer),
          let sigDer = RemoteCrypto.b64urlDecode(sigB64),
          let signature = try? P256.Signing.ECDSASignature(derRepresentation: sigDer),
          deviceKey.isValidSignature(
            signature,
            for: Data(RemoteCrypto.loginSyncLogoutAckSigningString(
              deviceId: deviceId, commandId: commandId,
              accountId: accountId, nonce: nonce, ts: ts).utf8))
    else {
      return reject("bad_signature: 登出回报签名校验失败，已拒绝")
    }
    let now = nowMs()
    seenLoginSyncNonces = seenLoginSyncNonces.filter { now - $0.value < 600_000 }
    let nonceKey = "\(deviceId)+ack+\(nonce)"
    guard seenLoginSyncNonces[nonceKey] == nil else {
      return reject("replay_detected: 登出回报 nonce 已使用，疑似重放，已拒绝")
    }
    seenLoginSyncNonces[nonceKey] = now
    guard let idx = store.syncedLogins.firstIndex(where: {
      $0.deviceId == deviceId && $0.accountId == accountId
        && $0.logoutCommandId == commandId
    }) else {
      return reject("not_found: 未知登出指令（可能已处理）")
    }
    if store.syncedLogins[idx].status == "logged_out" {
      return (true, ["acked": true, "deduped": true], nil)
    }
    store.syncedLogins[idx].status = "logged_out"
    store.syncedLogins[idx].loggedOutAtMs = now
    let rec = store.syncedLogins[idx]
    loginSyncAudit(action: "logout_acked", deviceId: deviceId,
                   deviceName: device.deviceName, aliases: [rec.accountAlias],
                   detail: "手机已清除该账号同步登录态")
    notice = "「\(rec.accountAlias)」已在手机登出（Mac 登录不受影响）"
    persistAndEmit()
    return (true, ["acked": true], nil)
  }

  /// Signed remote decision on a confirmation card. Bound devices only
  /// (relay E2EE or, since 1.13.5, LAN-direct E2E session; legacy and
  /// token-only LAN callers are rejected here even though they keep
  /// other historical methods), Mac opt-in required, decision must be one of
  /// the card's own options, card must be inside the remote window,
  /// and the phone signs the decision with its device identity key.
  /// Returns as soon as the decision is accepted and audited; the
  /// resumed turn runs in the background and its outcome is written
  /// back into the audit record. Never auto-approves: every path that
  /// is not an explicit signed decision leaves the card waiting.
  private func handleDecideConfirmation(
    params: [String: Any], caller: RelayCaller
  ) -> (ok: Bool, data: Any?, error: String?) {
    // 1.13.1: every rejection is logged with its code. Before, all
    // guards returned silently and only accepted decisions reached
    // the audit, so "手机点通过不生效" left zero evidence on the Mac
    // (empty approvalAudit, no log line) and could not be diagnosed.
    func reject(_ error: String) -> (ok: Bool, data: Any?, error: String?) {
      phase2Log("remote-approval reject code=\(error.split(separator: ":").first.map(String.init) ?? "unknown")")
      return (false, nil, error)
    }
    guard let deviceId = caller.boundDeviceId else {
      return reject("method_not_allowed: 远程审批仅限已绑定设备（中继或局域网加密通道）")
    }
    let viaLan = caller.isLanBound
    guard store.settings.relay.allowRemoteApproval else {
      return reject("approval_not_allowed: Mac 未开启「允许绑定手机审批确认卡」，请回 Mac 处理")
    }
    guard let device = store.settings.relay.devices.first(where: { $0.deviceId == deviceId })
    else {
      return reject("device_revoked: 该设备未绑定或已被撤销")
    }
    guard let cardId = (params["cardId"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          !cardId.isEmpty, cardId.count <= 512,
          let decision = (params["decision"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          !decision.isEmpty, decision.count <= 64,
          let clientRequestId = (params["clientRequestId"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          !clientRequestId.isEmpty, clientRequestId.count <= 128,
          let ts = (params["ts"] as? NSNumber)?.int64Value,
          let sigB64 = params["sig"] as? String, !sigB64.isEmpty
    else {
      return reject("invalid_params: cardId/decision/clientRequestId/ts/sig 必填")
    }
    guard abs(nowMs() - ts) <= 90_000 else {
      return reject("clock_skew: 手机与电脑系统时间偏差超过 90 秒")
    }
    // Idempotent retry: same device + clientRequestId returns the
    // original acceptance without deciding twice.
    if let prior = store.approvalAudit.last(where: {
      $0.deviceId == deviceId && $0.clientRequestId == clientRequestId
    }) {
      return (true, [
        "accepted": true, "deduped": true, "auditId": prior.id,
        "decision": prior.decision, "result": prior.result,
      ], nil)
    }
    // Verify the decision signature against the registered identity
    // key. LAN decisions (1.13.5) sign a domain-separated string that
    // also binds a fresh nonce; the nonce is cached so a captured
    // decision cannot be replayed inside the timestamp window. The
    // relay string is unchanged for already-paired phones.
    var lanNonce: String? = nil
    let signText: String
    if viaLan {
      guard let nonce = (params["nonce"] as? String)?
              .trimmingCharacters(in: .whitespacesAndNewlines),
            let nonceData = RemoteCrypto.b64urlDecode(nonce),
            nonceData.count == 16
      else {
        return reject("invalid_params: 局域网审批决定缺少有效 nonce")
      }
      lanNonce = nonce
      signText = RemoteCrypto.decideLanSigningString(
        deviceId: deviceId, cardId: cardId, decision: decision,
        clientRequestId: clientRequestId, nonce: nonce, ts: ts)
    } else {
      signText = "musemux-remote/v2/decide\n\(deviceId)\n\(cardId)\n\(decision)\n\(clientRequestId)\n\(ts)"
    }
    guard let idPubDer = RemoteCrypto.b64urlDecode(device.idPub),
          let deviceKey = try? P256.Signing.PublicKey(derRepresentation: idPubDer),
          let sigDer = RemoteCrypto.b64urlDecode(sigB64),
          let signature = try? P256.Signing.ECDSASignature(derRepresentation: sigDer),
          deviceKey.isValidSignature(signature, for: Data(signText.utf8))
    else {
      return reject("bad_signature: 审批决定签名校验失败，已拒绝")
    }
    if let lanNonce {
      let nonceKey = "\(deviceId)+\(lanNonce)"
      let now = nowMs()
      seenLanDecideNonces = seenLanDecideNonces.filter { now - $0.value < 600_000 }
      guard seenLanDecideNonces[nonceKey] == nil else {
        return reject("replay_detected: 局域网审批决定 nonce 已使用，疑似重放，已拒绝")
      }
      seenLanDecideNonces[nonceKey] = now
    }
    // Locate the exact card (approvalId is part of cardId, so a stale
    // card can never decide a newer card in the same message).
    let parts = cardId.split(separator: ":", maxSplits: 3).map(String.init)
    guard parts.count == 4 else {
      return reject("invalid_params: cardId 格式不正确")
    }
    let (kind, containerId, messageId, approvalId) = (parts[0], parts[1], parts[2], parts[3])
    var approval: GroupApprovalRecord?
    var member = ""
    var groupName = ""
    var sinceMs: Int64 = 0
    switch kind {
    case "group":
      if let group = store.groupChats.first(where: { $0.id == containerId }),
         let m = group.messages.first(where: { $0.id == messageId }),
         m.status == "waiting_approval",
         let ap = m.protocolApproval, ap.approvalId == approvalId {
        approval = ap; member = m.senderName; groupName = group.name
        sinceMs = ap.receivedAtMs ?? m.createdAtMs
      }
    case "direct":
      if let chat = store.directChats.first(where: { $0.id == containerId }),
         let m = chat.messages.first(where: { $0.id == messageId }),
         m.status == "waiting_approval",
         let ap = m.protocolApproval, ap.approvalId == approvalId {
        approval = ap; member = m.senderName; groupName = chat.title
        sinceMs = ap.receivedAtMs ?? m.createdAtMs
      }
    case "account":
      // 1.13.9: account-page DOM cards have no protocol approvalId;
      // a signed phone decision cannot be bound to the exact card,
      // so they are display-only on the phone by design.
      return reject(
        "account_page_only: 账号页确认卡不能手机代批，请回 Mac 打开该账号页面处理；不会自动批准")
    case "memory":
      if let job = memoryJobs[containerId],
         let ap = job.approval, ap.approvalId == approvalId {
        approval = ap; member = job.accountAlias
        groupName = job.kind == "restore" ? "记忆恢复" : "记忆备份"
        sinceMs = ap.receivedAtMs ?? nowMs()
      }
    default:
      return reject("invalid_params: 未知确认卡类型")
    }
    guard let approval else {
      return reject("not_found: 确认卡已失效或已被处理，请刷新列表")
    }
    guard let option = approval.options.first(where: { $0.decision == decision }) else {
      return reject("invalid_params: 该决策不在确认卡选项中，已拒绝")
    }
    guard nowMs() <= sinceMs + Self.remoteApprovalWindowMs else {
      return reject("card_expired: 确认卡已超过远程审批时限（60 分钟），请回 Mac 处理；超时不会自动批准")
    }
    guard !decidingConfirmationIds.contains(cardId) else {
      return reject("host_busy: 该确认卡正在处理中，请稍候刷新")
    }
    decidingConfirmationIds.insert(cardId)
    let auditId = UUID().uuidString.lowercased()
    store.approvalAudit.append(ApprovalAuditRecord(
      id: auditId, cardId: cardId,
      source: viaLan ? "phone-lan" : "phone-relay",
      atMs: nowMs(), deviceId: deviceId,
      deviceName: device.deviceName, kind: kind, member: member,
      group: groupName, decision: decision, decisionLabel: option.label,
      summary: String(approval.summary.prefix(500)),
      clientRequestId: clientRequestId, result: "accepted", resultAtMs: nil))
    if store.approvalAudit.count > 200 {
      store.approvalAudit.removeFirst(store.approvalAudit.count - 200)
    }
    phase2Log("remote-approval accept member=\(member) group=\(groupName) decision=\(decision) device=\(device.deviceName)")
    notice = "已收到手机审批：「\(member)」\(option.label)（\(device.deviceName)）"
    persistAndEmit()
    // Resume in the background: approve-resume can run for minutes,
    // far beyond the phone RPC timeout. Outcome lands in the audit.
    Task { @MainActor [weak self] in
      guard let self else { return }
      var result = "resumed"
      do {
        switch kind {
        case "group":
          _ = try await self.decideGroupApproval(
            groupId: containerId, msgId: messageId, decision: decision)
          if let group = self.store.groupChats.first(where: { $0.id == containerId }),
             let m = group.messages.first(where: { $0.id == messageId }) {
            result = m.status == "waiting_approval" ? "waiting_again"
              : (m.status == "error" ? "error" : "resumed")
          }
        case "direct":
          _ = try await self.decideDirectApproval(
            chatId: containerId, msgId: messageId, decision: decision)
          if let chat = self.store.directChats.first(where: { $0.id == containerId }),
             let m = chat.messages.first(where: { $0.id == messageId }) {
            result = m.status == "waiting_approval" ? "waiting_again"
              : (m.status == "error" ? "error" : "resumed")
          }
        default:
          _ = try await self.decideMemoryApproval(
            jobId: containerId, decision: decision)
          result = self.memoryJobs[containerId]?.approval != nil
            ? "waiting_again" : "resumed"
        }
      } catch {
        result = "error"
      }
      self.phase2Log("remote-approval result=\(result) decision=\(decision) member=\(member)")
      self.decidingConfirmationIds.remove(cardId)
      if let idx = self.store.approvalAudit.firstIndex(where: { $0.id == auditId }) {
        self.store.approvalAudit[idx].result = result
        self.store.approvalAudit[idx].resultAtMs = nowMs()
      }
      self.persistAndEmit()
      self.relayService?.sendBoundEvent(
        event: "confirmation.decided",
        data: ["cardId": cardId, "decision": decision, "result": result])
    }
    return (true, [
      "accepted": true, "auditId": auditId, "decision": decision,
      "member": member, "group": groupName,
    ], nil)
  }

  /// §7 method set, shared by bound devices (whitelist-enforced by the
  /// caller) and legacy/LAN callers. Calls DispatchApiController internals
  /// in-process; the loopback dispatch token never leaves the Mac.
  private func handleDispatchRelayRpc(
    method: String, params: [String: Any], caller: RelayCaller
  ) async -> (ok: Bool, data: Any?, error: String?) {
    switch method {
    case "relay.hostInfo":
      // Limits for the channel this very frame arrived on: LAN =
      // count only (null sizes = unlimited), relay = 50/100MB.
      let attChannel = remoteAttachmentChannel(caller)
      let attLimits = RemoteAttachmentCore.limits(for: attChannel)
      return (true, [
        "hostName": Host.current().localizedName ?? ProcessInfo.processInfo.hostName,
        "appVersion": currentAppVersion(),
        "protocol": 2,
        "capabilities": ["dispatch", "confirmations-list", "confirmations-approve", "remote-ui", "lan-approval", "approval-sync", "login-sync-lan", "phone-logout", "chat-isolation", "account-page-approval-monitor", "remote-attachments", "attachment-limits-v2"],
        "attachmentLimits": [
          "channel": attChannel.rawValue,
          "maxCount": attLimits.maxCount,
          "maxSingleBytes": attLimits.maxSingleBytes as Any? ?? NSNull(),
          "maxTotalBytes": attLimits.maxTotalBytes as Any? ?? NSNull(),
          "chunkBytes": RemoteAttachmentCore.chunkBytes,
        ],
        "remoteApprovalAllowed": store.settings.relay.allowRemoteApproval,
      ], nil)

    case "relay.dispatchMembers":
      return (true, dispatchMembersPayload(), nil)

    case "relay.dispatchGroups":
      return (true, dispatchGroupsPayload(), nil)

    case "relay.dispatchCreateGroup":
      let name = ((params["name"] as? String) ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
      guard !name.isEmpty, name.count <= 32 else {
        return (false, nil, "invalid_params: name 必填且不超过 32 字符")
      }
      // Batch A: a bound phone must pick members explicitly (>=1).
      // Empty used to default to all accounts on the Mac, which read
      // as 无法选择群成员. Legacy/LAN callers keep the old default.
      if caller.boundDeviceId != nil {
        let picked = (params["members"] as? [String] ?? [])
          .map { $0.trimmingCharacters(in: .whitespaces) }
          .filter { !$0.isEmpty }
        guard !picked.isEmpty else {
          return (false, nil, "invalid_params: 至少选择 1 位群成员")
        }
      }
      var body: [String: Any] = ["name": name]
      if let members = params["members"] as? [String] { body["members"] = members }
      do {
        return (true, try dispatchApiCreateGroup(body), nil)
      } catch {
        return (false, nil, "invalid_params: \(error.localizedDescription)")
      }

    case "relay.dispatch":
      if params["attachments"] != nil {
        return (false, nil, "invalid_params: 远程派活不接受 Mac 本地路径附件（请先经附件上传通道上传）")
      }
      let uploadIds = remoteAttachmentUploadIds(params)
      guard !uploadIds.invalid else {
        return (false, nil, "invalid_params: attachmentUploadIds 无效（最多 10 个）")
      }
      var text = ((params["text"] as? String) ?? "")
        .trimmingCharacters(in: .whitespacesAndNewlines)
      if text.isEmpty, !uploadIds.ids.isEmpty {
        text = "请查看并分析附件内容。"
      }
      guard !text.isEmpty else {
        return (false, nil, "invalid_params: text 必填")
      }
      guard text.count <= 8000 else {
        return (false, nil, "invalid_params: text 不超过 8000 字符")
      }
      guard let clientRequestId = (params["clientRequestId"] as? String)?
        .trimmingCharacters(in: .whitespacesAndNewlines),
        !clientRequestId.isEmpty, clientRequestId.count <= 128
      else {
        return (false, nil, "invalid_params: clientRequestId 必填（UUID，用于幂等去重）")
      }
      let dedupeKey = RemoteCrypto.sha256Hex(
        Data("\(caller.dedupeScope)\n\(clientRequestId)".utf8))
      let now = nowMs()
      store.settings.relay.dispatchDedupe.removeAll { now - $0.createdAtMs > 86_400_000 }
      if let hit = store.settings.relay.dispatchDedupe.first(where: { $0.key == dedupeKey }) {
        var data: [String: Any] = [
          "dispatchId": hit.dispatchId, "group": hit.group,
          "status": "running", "deduped": true,
        ]
        data["member"] = hit.member ?? NSNull()
        return (true, data, nil)
      }
      if let inFlight = boundDispatchInFlight[dedupeKey] {
        return await inFlight.value
      }
      var body: [String: Any] = ["text": text]
      if let group = params["group"] as? String { body["group"] = group }
      if let member = params["member"] as? String { body["member"] = member }
      // Resolve uploaded attachments before dispatch; bound-device
      // only, explicit failure instead of a silent text-only send.
      var resolvedAttachments: [GroupChatAttachment] = []
      if !uploadIds.ids.isEmpty {
        guard let deviceId = caller.boundDeviceId else {
          return (false, nil, "attachment_bound_only: 附件发送仅限绑定设备加密通道")
        }
        do {
          resolvedAttachments = try resolveRemoteAttachments(
            deviceId: deviceId, uploadIds: uploadIds.ids,
            channel: remoteAttachmentChannel(caller))
        } catch {
          return (false, nil, error.localizedDescription)
        }
      }
      let attachmentDeviceId = caller.boundDeviceId
      let attachmentUploadIds = uploadIds.ids
      let task = Task { @MainActor [weak self] () -> (ok: Bool, data: Any?, error: String?) in
        guard let self else { return (false, nil, "internal: 桌面端正在关闭") }
        do {
          var result = try await self.dispatchApiDispatch(
            body, resolvedAttachments: resolvedAttachments)
          if !attachmentUploadIds.isEmpty, let attachmentDeviceId {
            self.markRemoteAttachmentsConsumed(
              deviceId: attachmentDeviceId, uploadIds: attachmentUploadIds)
            result["attachmentCount"] = attachmentUploadIds.count
          }
          if let dispatchId = result["dispatchId"] as? String {
            self.store.settings.relay.dispatchDedupe.append(RelayDispatchDedupeRecord(
              key: dedupeKey, dispatchId: dispatchId,
              group: (result["group"] as? String) ?? "",
              member: result["member"] as? String,
              createdAtMs: nowMs()))
            if self.store.settings.relay.dispatchDedupe.count > 500 {
              self.store.settings.relay.dispatchDedupe.removeFirst(
                self.store.settings.relay.dispatchDedupe.count - 500)
            }
            self.persistAndEmit()
          }
          return (true, result, nil)
        } catch {
          return (false, nil, "invalid_params: \(error.localizedDescription)")
        }
      }
      boundDispatchInFlight[dedupeKey] = task
      let result = await task.value
      boundDispatchInFlight.removeValue(forKey: dedupeKey)
      return result

    case "relay.dispatchStatus", "relay.dispatchReplies":
      guard let dispatchId = (params["dispatchId"] as? String)?
        .trimmingCharacters(in: .whitespacesAndNewlines), !dispatchId.isEmpty
      else {
        return (false, nil, "invalid_params: dispatchId 必填")
      }
      guard let payload = dispatchStatusPayload(dispatchId) else {
        return (false, nil, "not_found: 未知 dispatchId（可能已随电脑重启失效）")
      }
      let stripped = stripLocalPaths(payload) as? [String: Any] ?? payload
      if method == "relay.dispatchReplies" {
        return (true, [
          "dispatchId": dispatchId,
          "replies": stripped["replies"] ?? [],
        ], nil)
      }
      return (true, stripped, nil)

    case "relay.dispatchNudge":
      guard let dispatchId = (params["dispatchId"] as? String)?
        .trimmingCharacters(in: .whitespacesAndNewlines), !dispatchId.isEmpty
      else {
        return (false, nil, "invalid_params: dispatchId 必填")
      }
      let text = params["text"] as? String
      if let text, text.count > 8000 {
        return (false, nil, "invalid_params: text 不超过 8000 字符")
      }
      do {
        return (true, try await dispatchApiNudge(dispatchId, text: text), nil)
      } catch {
        return (false, nil, "not_found: \(error.localizedDescription)")
      }

    case "relay.confirmations":
      return (true, relayConfirmationsPayload(), nil)

    case "relay.decideConfirmation":
      return handleDecideConfirmation(params: params, caller: caller)

    case "relay.loginSyncCommands":
      return await handleLoginSyncCommands(caller: caller)

    case "relay.loginSyncAck":
      return handleLoginSyncAck(params: params, caller: caller)

    default:
      return (false, nil, "method_not_allowed: \(method)")
    }
  }

  /// Persist a bound-device registry mutation reported by RelayService.
  /// Deliberately does NOT applyConfig (that restarts the relay socket).
  private func applyBoundDeviceEvent(_ event: BoundDeviceEvent) {
    switch event {
    case .registered(let record):
      store.settings.relay.devices.removeAll { $0.deviceId == record.deviceId }
      store.settings.relay.devices.append(record)
      notice = "已绑定设备「\(record.deviceName)」，手机可远程派活（审批需另行开启）"
      persistAndEmit()
    case .seen(let deviceId, let atMs):
      if let idx = store.settings.relay.devices.firstIndex(where: { $0.deviceId == deviceId }) {
        store.settings.relay.devices[idx].lastSeenAtMs = atMs
        persistAndEmit()
      }
    case .pairFailedAttempts(let count):
      if store.settings.relay.pairFailedAttempts != count {
        store.settings.relay.pairFailedAttempts = count
        persistAndEmit()
      }
    case .pendingRevokesFlushed:
      if !store.settings.relay.pendingRelayRevokes.isEmpty {
        store.settings.relay.pendingRelayRevokes = []
        persistAndEmit()
      }
    }
  }

  /// 2s tick while bound sessions exist: push dispatch.updated /
  /// confirmation.pending on change only (phones reconcile by status
  /// after reconnect, so events are best-effort).
  private func tickBoundRelayEvents() {
    // Self-test demo accounts have no cookies, so Mac probing flips
    // them to logged_out and clears quota; restore the seed so the
    // phone UI acceptance shows the intended states. Demo only.
    if remoteSelfTestAutoConfirm {
      let demoQuota = ["selftest-acc-main": 82, "selftest-acc-1": 64,
                       "selftest-acc-2": 23]
      for idx in store.accounts.indices {
        if let q = demoQuota[store.accounts[idx].id] {
          if store.accounts[idx].authState == "logged_out" {
            store.accounts[idx].authState = "authenticated"
          }
          if store.accounts[idx].quotaPercent == nil {
            store.accounts[idx].quotaPercent = q
            store.accounts[idx].quotaText = "剩余 \(q)%"
          }
        }
      }
    }
    guard store.settings.relay.enabled,
          let svc = relayService, svc.hasBoundSessions() else {
      lastBoundEventSignature = ""
      lastConfirmationKeys = []
      return
    }
    let confirmations = relayConfirmationsPayload()
    let confItems = (confirmations["confirmations"] as? [[String: Any]]) ?? []
    let confKeys = Set(confItems.compactMap { ($0["cardId"] as? String) ?? ($0["messageId"] as? String) })
    let recent = dispatchRecords.values
      .sorted { $0.createdAtMs > $1.createdAtMs }
      .prefix(20)
    let statuses: [[String: Any]] = recent.compactMap { rec in
      guard let payload = dispatchStatusPayload(rec.id) else { return nil }
      return [
        "dispatchId": rec.id,
        "status": (payload["status"] as? String) ?? "running",
        "nudges": (payload["nudges"] as? Int) ?? 0,
      ]
    }
    // Remote-host UI signature: account auth/bot/quota, group message
    // count + last message id/status, active account. Any change
    // pushes ui.updated so the phone re-pulls snapshot/chat/group
    // immediately instead of waiting for its poll heartbeat.
    let uiSignature = store.accounts.map {
      "\($0.id)|\($0.authState)|\(accountBotStates[$0.id] ?? "idle")|\($0.quotaPercent.map(String.init) ?? "-")|\($0.quotaText ?? "")"
    }.joined(separator: ";")
      + "#" + store.groupChats.map { g in
        "\(g.id)|\(g.messages.count)|\(g.messages.last?.id ?? "")|\(g.messages.last?.status ?? "")|\(g.messages.last?.content.count ?? 0)"
      }.joined(separator: ";")
      + "#" + (activeAccountId ?? "")
    let signatureObj: [String: Any] = [
      "confirmations": Array(confKeys).sorted(),
      "dispatches": statuses.map {
        "\($0["dispatchId"] ?? ""):\($0["status"] ?? ""):\($0["nudges"] ?? 0)"
      },
      "ui": uiSignature,
    ]
    let signature = (try? JSONSerialization.data(
      withJSONObject: signatureObj, options: [.sortedKeys]))
      .map { String(data: $0, encoding: .utf8) ?? "" } ?? ""
    guard signature != lastBoundEventSignature else { return }
    let hadBaseline = !lastBoundEventSignature.isEmpty
    lastBoundEventSignature = signature
    if hadBaseline {
      svc.sendBoundEvent(event: "dispatch.updated", data: [
        "dispatches": statuses, "confirmations": confItems,
      ])
      svc.sendBoundEvent(event: "ui.updated", data: [
        "accounts": store.accounts.count,
        "groups": store.groupChats.count,
      ])
      if !confKeys.subtracting(lastConfirmationKeys).isEmpty {
        svc.sendBoundEvent(event: "confirmation.pending", data: confirmations)
      }
      // 1.13.5: cards that left the pending set (decided on the Mac,
      // expired, or otherwise resolved) push confirmation.decided so
      // the phone removes them from 待审批 and files the history
      // entry immediately instead of waiting for its 15s poll. LAN
      // phones have no push channel and reconcile on poll/refresh.
      let resolvedKeys = lastConfirmationKeys.subtracting(confKeys)
      if !resolvedKeys.isEmpty {
        svc.sendBoundEvent(event: "confirmation.decided", data: [
          "resolvedCardIds": Array(resolvedKeys).sorted(),
          "confirmations": confItems,
          "history": (confirmations["history"] as? [[String: Any]]) ?? [],
        ])
      }
    }
    lastConfirmationKeys = confKeys
  }

  /// Headless bound-device acceptance test:
  ///   MuseMux --remote-selftest <config.json>
  /// Config: {relayUrl, roomId, pairPayloadFile, expectedBoundRpcs,
  ///          timeoutSeconds}. Use with MUSE_SWITCHER_DATA_DIR pointing at
  /// a throwaway dir. Prints SELFTEST JSON lines (never secrets: the
  /// one-time pairing payload goes to pairPayloadFile only). Auto-confirms
  /// pairing in place of the Mac SAS click; exits 0 after the expected
  /// number of bound RPCs, 2 on timeout, 3 on bad config.
  func runRemoteSelfTest(configPath: String) async -> Int32 {
    let logFile = ((try? Data(contentsOf: URL(fileURLWithPath: configPath)))
      .flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] })?["logFile"] as? String
    func emit(_ obj: [String: Any]) {
      if let data = try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys]),
         let line = String(data: data, encoding: .utf8) {
        print("SELFTEST \(line)")
        fflush(stdout)
        if let logFile {
          let text = "SELFTEST \(line)\n"
          if let handle = FileHandle(forWritingAtPath: logFile) {
            handle.seekToEndOfFile()
            handle.write(Data(text.utf8))
            try? handle.close()
          } else {
            try? text.write(toFile: logFile, atomically: true, encoding: .utf8)
          }
        }
      }
    }
    guard let data = try? Data(contentsOf: URL(fileURLWithPath: configPath)),
          let cfg = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
    else {
      emit(["error": "bad config"])
      return 3
    }
    // 1.13.5 LAN self-test: no relay needed. Config adds lanSelfTest,
    // lanPort, lanPairFile, seedExpiredApprovalCards and an optional
    // macDecide {delaySeconds,msgId,decision} that simulates the
    // user deciding a seeded card on the Mac itself.
    let lanSelfTest = (cfg["lanSelfTest"] as? NSNumber)?.boolValue == true
    let relayUrl = (cfg["relayUrl"] as? String) ?? ""
    let roomId = (cfg["roomId"] as? String) ?? ""
    let payloadFile = (cfg["pairPayloadFile"] as? String) ?? ""
    if !lanSelfTest && (relayUrl.isEmpty || roomId.isEmpty || payloadFile.isEmpty) {
      emit(["error": "bad config"])
      return 3
    }
    let expectedRpcs = (cfg["expectedBoundRpcs"] as? NSNumber)?.intValue ?? 1
    let timeoutSeconds = (cfg["timeoutSeconds"] as? NSNumber)?.doubleValue ?? 120
    let seedCards = (cfg["seedApprovalCards"] as? NSNumber)?.intValue ?? 0
    let seedDelay = (cfg["seedApprovalDelaySeconds"] as? NSNumber)?.doubleValue ?? 0
    let expectedDecisions = (cfg["expectedApprovalDecisions"] as? NSNumber)?.intValue ?? 0
    emit(["event": "crypto_vector", "ok": RemoteCrypto.verifyTestVector()])

    setenv("MUSEMUX_EPHEMERAL_HOST_IDENTITY", "1", 1)
    remoteSelfTestAutoConfirm = true
    remoteSelfTestBoundRpcCount = 0
    // Self-test may seed the switch-off state to verify the phone
    // banner/blocked-tap feedback (default on, as before).
    store.settings.relay.allowRemoteApproval =
      (cfg["allowRemoteApproval"] as? NSNumber)?.boolValue ?? true
    store.settings.relay.enabled = true
    store.settings.relay.relayUrl = relayUrl
    if !roomId.isEmpty { store.settings.relay.roomId = roomId }
    if lanSelfTest {
      if let lanPort = (cfg["lanPort"] as? NSNumber)?.intValue,
         lanPort >= 1024, lanPort <= 65535 {
        store.settings.relay.port = lanPort
      }
      relayService?.lanSelfTestAutoRegister = true
    }
    persistAndEmit()
    relayService?.applyConfig(store.settings.relay)
    if lanSelfTest, let lanPairFile = cfg["lanPairFile"] as? String {
      // LAN pair URL for the emulator (10.0.2.2 = Mac loopback).
      // Written 0600 like the relay pair payload; never printed.
      let pairUrl = "http://10.0.2.2:\(store.settings.relay.port)"
        + "/#pair=\(store.settings.relay.token)"
      try? pairUrl.write(toFile: lanPairFile, atomically: true, encoding: .utf8)
      try? FileManager.default.setAttributes(
        [.posixPermissions: 0o600], ofItemAtPath: lanPairFile)
      emit(["event": "lan_pair_ready", "port": store.settings.relay.port])
    }

    // Optional UI demo seed (1.12.0): fake accounts with quota + a group
    // with finished replies/files, so emulator acceptance can verify
    // drawer/quota/chat/group rendering over the real relay. Only with
    // a throwaway MUSE_SWITCHER_DATA_DIR; names are clearly demo data.
    if (cfg["seedUiDemo"] as? NSNumber)?.boolValue == true {
      let demoAccounts: [(String, String, Int)] = [
        ("selftest-acc-main", "成员丙（自测）", 82),
        ("selftest-acc-1", "成员甲（自测）", 64),
        ("selftest-acc-2", "成员乙（自测）", 23),
      ]
      for (id, alias, quota) in demoAccounts
      where !store.accounts.contains(where: { $0.id == id }) {
        store.accounts.append(MuseAccountRecord(
          id: id, alias: alias, email: nil, displayName: nil, note: "",
          createdAtMs: nowMs(), autoAlias: false, proxyUrl: nil,
          timezone: nil, avatarUrl: nil,
          quotaText: "剩余 \(quota)%", quotaPercent: quota,
          quotaDetail: nil, authState: "authenticated",
          cookieExpiresAtMs: nil, cookieSessionOnly: false,
          lastSyncedAtMs: nowMs(), pinned: id == "selftest-acc-main"))
      }
      activeAccountId = "selftest-acc-main"
      let demoGroupId = "selftest-ui-group"
      if !store.groupChats.contains(where: { $0.id == demoGroupId }) {
        let members = demoAccounts.map { MemberKey(kind: "muse", id: $0.0) }
        let t = nowMs()
        store.groupChats.append(GroupChatRecord(
          id: demoGroupId, name: "示例群（自测）", members: members,
          createdAtMs: t,
          messages: [
            GroupChatMessage(
              id: "selftest-ui-m1", role: "user", sender: nil,
              senderName: "我",
              content: "（自测任务）做一张雪山日出图，完成后回报。",
              createdAtMs: t - 120_000, status: "done", targets: [],
              error: nil, channel: nil, protocolApproval: nil),
            GroupChatMessage(
              id: "selftest-ui-m2", role: "assistant",
              sender: members[1], senderName: "成员甲（自测）",
              content: "（自测回复）已生成雪山日出图，见附件；成片 9:16，时长 8 秒。",
              createdAtMs: t - 60_000, status: "done", targets: [],
              error: nil,
              artifacts: [
                GroupArtifact(
                  id: "selftest-ui-a1", kind: "image", url: nil,
                  localPath: nil,
                  dataUrl: "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAUAAAADICAIAAAAWZq/8AAAFDElEQVR42u3dsZGbUBRA0S3BoUOVoBIUOSbeiBIogRIogRIogRKI3I4NXgt7ZEYIeB+x1mFuysB8/pkhgff2JevGTsG1fec0XSZqNpYtqH68PKDqpiJN5VAZWzVTsa56ZfmdmuCGjdKmqbv2BjDAAAMMMMAAAwwwwAADDDDAAAMMMMAAAwwwwAADDDDAAAMMMMAAAwwwwAADDPBmwHk3dgqu7Tun6TJRs7ElT6d+vDyg6qYiTeVQGVs1U7GuemX3VrkJLutr09RdAxhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhjgaMA/vr8/HsAAA3wIwIvcTkkGGGCAnwF4I91ZxgADDHASwIF07zAGGGCA4wEn0vuvYYABBjgScFK6/zIGGGCAwwDvpnc0DDDAAMcA3lnvRwADDHAA4KfoTWAYYIBfD/AT9UYbBhjgFwP8dL2hhgEGGGCAZwAX3dgpuLbvnKbLRM3GsgUtGIiXB3T7plmkqRwqY6tm+nP5g+j9bbjIN5f1tWnqrgEM8CEAH0pvkGGAAQYYYIABPjjgA+qNMAwwwAADDDDARwZ8WL2bDQMMMMAAAwwwwAADDHA84IPr3WYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAH2PTDAAAMMMMAAAwwwwAD7KyXAAAMMMMAAm8xgMgPAAAN8cMBlN3YKru07p+kyUbOxbEH14+UB3Q7lLNJUDgUf1UzF2LH0lvnmsr42Td01gAE+CuDjGI7QCzDAAAMMMMCfCPARDAfpBRjglwT8XMNxegEG+FUBP8twqF6AAX5hwPsbroP1AgzwawPe03CvF2CAAQ4GvAPjD7oAAwxwKsDpDP+tF2CAAU4FOJzxDV2AAQY4OeAQxpN0AQYY4J0Af1QvlFz/OuWOXoABBnhXwKsCGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIAB/nSAq27sFFzbd07TZaJmY9mC6sfLA6puKtJUDpWxVTOtvNl6ZfmdmuCyvjZN3TWAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhjgWMB1N3YKru07p+kyUbOxbEH14+UB3e61Ik3lUBlbNVOxrnpl95a5CS7ra9PUXQMYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEGGGCAAQYYYIABBhhggAEG+CUBf33/JumTBrAEsCSAJQEsASwJYEkASwJYAlgSwJIAlgCWBLAkgCUBLAEsCWBJAEsCWAJYEsCSAJYAlgSwJIAlASwBLAlgSQBLAlgCWBLAkgCWAJYEsCSAJQEsASwJYEkASwBbBQlgSQBLAlgCWBLAkgCWBLD0P/UTA3y4x/SvobcAAAAASUVORK5CYII=",
                  mimeType: "image/png", sizeBytes: 1349,
                  createdAtMs: t - 60_000, name: "雪山日出.png",
                  saveError: nil),
              ], channel: "protocol", protocolApproval: nil),
            GroupChatMessage(
              id: "selftest-ui-m3", role: "assistant",
              sender: members[2], senderName: "成员乙（自测）",
              content: "（自测回复）文案已备好：雪山之巅，第一缕光。话题 #雪山 #日出 #muse",
              createdAtMs: t - 30_000, status: "done", targets: [],
              error: nil, channel: "protocol", protocolApproval: nil),
          ],
          sharedContext: "", sharedSkills: [], memberRoles: [],
          workflowMode: "parallel", maxRelayHops: 2, threadBindings: []))
      }
      remoteSelfTestDemoChats["selftest-acc-main"] = [
        ["role": "user", "content": "（自测）帮我把今天的抖音计划列一下"],
        ["role": "assistant",
         "content": "（自测回复）今天 4 条：1 条唱歌任务（口型对齐）、三宫格、雪山大场景、圣诞市集夜景。发布前等你确认。"],
      ]
      remoteSelfTestDemoTitles["selftest-acc-main"] = "抖音计划（自测）"
      persistAndEmit()
      emit(["event": "ui_demo_seeded", "accounts": store.accounts.count,
            "groups": store.groupChats.count])
    }

    // 1.13.7 login-sync self-test seed: two fake accounts carrying
    // clearly-fake cookies (auth + noise + wrong-domain + expired),
    // written into their isolated data stores in a throwaway dir.
    // A control file then simulates the Mac user ticking accounts /
    // requesting phone logout (same code paths as the UI bridge):
    //   offer:<accountId>[,<accountId>...] | logout:<accountId> | logoutAll
    if (cfg["seedLoginSync"] as? NSNumber)?.boolValue == true {
      let exp = Date().timeIntervalSince1970 + 86_400
      let fake: [(String, String, [CookieSpec])] = [
        ("selftest-login-a", "自测甲", [
          CookieSpec(name: "__Secure-muse-session", value: "SELFTEST-FAKE-A-SESSION",
                     domain: "muse.ai", path: "/", secure: true, httpOnly: true,
                     sameSite: "lax", expirationDate: exp, hostOnly: true, session: false),
          CookieSpec(name: "c_user", value: "SELFTEST-FAKE-A-CUSER",
                     domain: ".meta.com", path: "/", secure: true, httpOnly: false,
                     sameSite: "lax", expirationDate: exp, hostOnly: false, session: false),
          CookieSpec(name: "xs", value: "SELFTEST-FAKE-A-XS",
                     domain: ".meta.com", path: "/", secure: true, httpOnly: true,
                     sameSite: "lax", expirationDate: exp, hostOnly: false, session: false),
          CookieSpec(name: "_ga", value: "SELFTEST-FAKE-NOISE",
                     domain: ".muse.ai", path: "/", secure: true, httpOnly: false,
                     sameSite: "lax", expirationDate: exp, hostOnly: false, session: false),
          CookieSpec(name: "theme", value: "dark",
                     domain: ".muse.ai", path: "/", secure: true, httpOnly: false,
                     sameSite: "lax", expirationDate: exp, hostOnly: false, session: false),
          CookieSpec(name: "c_user", value: "SELFTEST-FAKE-WRONG-DOMAIN",
                     domain: ".facebook.com", path: "/", secure: true, httpOnly: false,
                     sameSite: "lax", expirationDate: exp, hostOnly: false, session: false),
        ]),
        ("selftest-login-b", "自测乙", [
          CookieSpec(name: "__Secure-muse-session", value: "SELFTEST-FAKE-B-SESSION",
                     domain: "muse.ai", path: "/", secure: true, httpOnly: true,
                     sameSite: "lax", expirationDate: exp, hostOnly: true, session: false),
        ]),
      ]
      for (id, alias, cookies) in fake
      where !store.accounts.contains(where: { $0.id == id }) {
        store.accounts.append(MuseAccountRecord(
          id: id, alias: alias, email: nil, displayName: nil, note: "",
          createdAtMs: nowMs(), autoAlias: false, proxyUrl: nil,
          timezone: nil, avatarUrl: nil, quotaText: nil, quotaPercent: nil,
          quotaDetail: nil, authState: "authenticated",
          cookieExpiresAtMs: nil, cookieSessionOnly: false,
          lastSyncedAtMs: nowMs(), pinned: false))
        _ = await writeCookies(cookies, toAccountId: id)
      }
      persistAndEmit()
      emit(["event": "login_sync_seeded", "accounts": fake.count])
    }

    // 1.13.8 chat-isolation seed: four switch combinations.
    if (cfg["seedChatIsolation"] as? NSNumber)?.boolValue == true {
      let members = [
        MemberKey(kind: "muse", id: "selftest-login-a"),
        MemberKey(kind: "muse", id: "selftest-login-b"),
      ]
      func seedGroup(_ id: String, _ name: String, _ sync: Bool, _ iso: Bool) {
        guard !store.groupChats.contains(where: { $0.id == id }) else { return }
        var g = GroupChatRecord(
          id: id, name: name, members: members, createdAtMs: nowMs(),
          messages: [GroupChatMessage(
            id: "\(id)-m1", role: "user", sender: nil, senderName: "我",
            content: "\(name)标记消息", createdAtMs: nowMs(),
            status: "done", targets: [], error: nil)],
          sharedContext: "共享上下文标记", sharedSkills: [], memberRoles: [],
          workflowMode: "parallel", maxRelayHops: 2, threadBindings: [])
        g.syncToOtherDevices = sync
        g.memoryIsolated = iso
        store.groupChats.append(g)
      }
      seedGroup("iso-sync-open", "同步不隔离群", true, false)
      seedGroup("iso-sync-iso", "同步隔离群", true, true)
      seedGroup("iso-local-iso", "仅本机隔离群", false, true)
      seedGroup("iso-local-open", "仅本机不隔离群", false, false)
      if !store.directChats.contains(where: { $0.id == "iso-direct-local" }) {
        var d = DirectChatRecord(
          id: "iso-direct-local", member: members[0], title: "仅本机单聊",
          createdAtMs: nowMs(), updatedAtMs: nowMs(), messages: [])
        d.syncToOtherDevices = false
        d.memoryIsolated = true
        store.directChats.append(d)
      }
      persistAndEmit()
      emit(["event": "chat_isolation_seeded",
            "groups": store.groupChats.count,
            "directs": store.directChats.count])
    }

    // Optional seeded confirmation cards for the phone-approval E2E:
    // provider musemux-selftest, decided locally (see decideGroupApproval).
    if seedCards > 0 {
      Task { @MainActor [weak self] in
        if seedDelay > 0 {
          try? await Task.sleep(nanoseconds: UInt64(seedDelay * 1_000_000_000))
        }
        guard let self else { return }
        let groupId = "selftest-approval-group"
        let member = MemberKey(kind: "muse", id: "selftest-account")
        var msgs: [GroupChatMessage] = []
        for i in 1...seedCards {
          msgs.append(GroupChatMessage(
            id: "selftest-msg-\(i)", role: "assistant", sender: member,
            senderName: "自测账号", content: "", createdAtMs: nowMs(),
            status: "waiting_approval", targets: [], error: nil,
            channel: "protocol",
            protocolApproval: GroupApprovalRecord(
              provider: "musemux-selftest",
              approvalId: "selftest-approval-\(i)",
              conversationId: nil, dispatchId: nil,
              displayHint: "自测确认卡 \(i)",
              messageRevision: nil, allowAlwaysScope: nil,
              inputMode: nil, inputPlaceholder: nil,
              summary: "自测操作 \(i)：模拟工具请求发送一条测试消息（无真实副作用）",
              options: [
                GroupApprovalOption(label: "允许", decision: "allow_once", destructive: false),
                GroupApprovalOption(label: "拒绝", decision: "deny", destructive: true),
              ],
              sessionId: nil, receivedAtMs: nowMs())))
        }
        self.store.groupChats.removeAll { $0.id == groupId }
        self.store.groupChats.append(GroupChatRecord(
          id: groupId, name: "自测审批群", members: [member],
          createdAtMs: nowMs(), messages: msgs, sharedContext: "",
          sharedSkills: [], memberRoles: [], workflowMode: "parallel",
          maxRelayHops: 2, threadBindings: []))
        self.persistAndEmit()
        emit(["event": "approval_cards_seeded", "count": seedCards])
      }
    }
    // 1.13.9: seeded account-page approval card (no group/direct
    // container) for the phone display-only acceptance. QQ/WeCom
    // config is empty in the throwaway dir, so nothing is sent.
    if (cfg["seedAccountApprovalCard"] as? NSNumber)?.boolValue == true {
      Task { @MainActor [weak self] in
        if seedDelay > 0 {
          try? await Task.sleep(nanoseconds: UInt64(seedDelay * 1_000_000_000))
        }
        guard let self else { return }
        let t = nowMs()
        self.accountApprovalObservations["selftest-acc-main"] =
          AccountApprovalObservation(
            accountId: "selftest-acc-main", accountAlias: "成员丙（自测）",
            fingerprint: "selftestacct0001",
            summary: "自测账号页操作：模拟工具请求在账号页面执行一步（无真实副作用）",
            options: ["允许", "拒绝"], container: "账号页面（自测）",
            firstSeenMs: t, lastSeenMs: t, probeSource: "warm",
            pagePath: "/selftest")
        self.tickApprovalNotify(scheduleScan: false)
        emit(["event": "account_approval_card_seeded", "count": 1])
      }
    }
    // 1.13.5: seeded already-expired cards (remote window passed)
    // for the phone expired-sync / ignore acceptance.
    let seedExpired = (cfg["seedExpiredApprovalCards"] as? NSNumber)?.intValue ?? 0
    // Cards expiring ~30s after seeding (ignore-before-sync test).
    let seedExpiring = (cfg["seedExpiringApprovalCards"] as? NSNumber)?.intValue ?? 0
    if seedExpired + seedExpiring > 0 {
      Task { @MainActor [weak self] in
        if seedDelay > 0 {
          try? await Task.sleep(nanoseconds: UInt64(seedDelay * 1_000_000_000))
        }
        guard let self else { return }
        let groupId = "selftest-approval-group"
        let member = MemberKey(kind: "muse", id: "selftest-account")
        var msgs: [GroupChatMessage] = []
        for i in 1...(seedExpired + seedExpiring) {
          let received = i <= seedExpired
            ? nowMs() - Self.remoteApprovalWindowMs - 60_000
            : nowMs() - Self.remoteApprovalWindowMs + 30_000
          msgs.append(GroupChatMessage(
            id: "selftest-expired-msg-\(i)", role: "assistant", sender: member,
            senderName: "自测账号", content: "", createdAtMs: received,
            status: "waiting_approval", targets: [], error: nil,
            channel: "protocol",
            protocolApproval: GroupApprovalRecord(
              provider: "musemux-selftest",
              approvalId: "selftest-expired-approval-\(i)",
              conversationId: nil, dispatchId: nil,
              displayHint: "自测过期确认卡 \(i)",
              messageRevision: nil, allowAlwaysScope: nil,
              inputMode: nil, inputPlaceholder: nil,
              summary: "自测过期操作 \(i)：远程窗口已过（无真实副作用）",
              options: [
                GroupApprovalOption(label: "允许", decision: "allow_once", destructive: false),
                GroupApprovalOption(label: "拒绝", decision: "deny", destructive: true),
              ],
              sessionId: nil, receivedAtMs: received)))
        }
        if let gIdx = self.store.groupChats.firstIndex(where: { $0.id == groupId }) {
          self.store.groupChats[gIdx].messages.removeAll {
            $0.id.hasPrefix("selftest-expired-msg-")
          }
          self.store.groupChats[gIdx].messages.append(contentsOf: msgs)
        } else {
          self.store.groupChats.append(GroupChatRecord(
            id: groupId, name: "自测审批群", members: [member],
            createdAtMs: nowMs(), messages: msgs, sharedContext: "",
            sharedSkills: [], memberRoles: [], workflowMode: "parallel",
            maxRelayHops: 2, threadBindings: []))
        }
        self.persistAndEmit()
        emit(["event": "expired_cards_seeded", "count": seedExpired + seedExpiring])
      }
    }
    // 1.13.5: simulate the user deciding a seeded card on the Mac
    // while the phone watches (approval-sync acceptance).
    if let macDecide = cfg["macDecide"] as? [String: Any],
       let msgId = macDecide["msgId"] as? String,
       let decision = macDecide["decision"] as? String {
      let delay = (macDecide["delaySeconds"] as? NSNumber)?.doubleValue ?? 0
      Task { @MainActor [weak self] in
        if delay > 0 {
          try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
        }
        guard let self else { return }
        do {
          _ = try await self.decideGroupApproval(
            groupId: "selftest-approval-group", msgId: msgId,
            decision: decision)
          emit(["event": "mac_decided", "msgId": msgId, "decision": decision])
        } catch {
          emit(["event": "mac_decide_error", "msgId": msgId,
                "error": "\(error)"])
        }
      }
    }
    let deadline = Date().addingTimeInterval(timeoutSeconds)
    var payloadWritten = false
    while Date() < deadline {
      if !payloadWritten, let svc = relayService, svc.isRemoteConnected() {
        if let err = svc.startAndroidPairing() {
          emit(["event": "pairing_start_error", "error": err])
          return 2
        }
        relayState = svc.currentState()
        if let manualFile = cfg["manualCodeFile"] as? String,
           let code = relayState.androidManualCode {
          try? code.write(toFile: manualFile, atomically: true, encoding: .utf8)
          try? FileManager.default.setAttributes(
            [.posixPermissions: 0o600], ofItemAtPath: manualFile)
        }
        if let payload = relayState.androidPairPayload {
          do {
            try payload.write(toFile: payloadFile, atomically: true, encoding: .utf8)
            try FileManager.default.setAttributes(
              [.posixPermissions: 0o600], ofItemAtPath: payloadFile)
          } catch {
            emit(["error": "cannot write pair payload file"])
            return 3
          }
          payloadWritten = true
          emit([
            "event": "pair_payload_ready",
            "hostDeviceId": relayState.hostDeviceId ?? "",
          ])
        }
      }
      if lanSelfTest { payloadWritten = true }
      // Control file for deterministic Mac-side decide during
      // emulator acceptance: write "<msgId>:<decision>" to trigger.
      if let controlFile = cfg["macDecideControlFile"] as? String,
         let content = try? String(
           contentsOfFile: controlFile, encoding: .utf8),
         !content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        try? FileManager.default.removeItem(atPath: controlFile)
        let parts = content.trimmingCharacters(in: .whitespacesAndNewlines)
          .split(separator: ":", maxSplits: 1).map(String.init)
        if parts.count == 2 {
          do {
            _ = try await decideGroupApproval(
              groupId: "selftest-approval-group", msgId: parts[0],
              decision: parts[1])
            emit(["event": "mac_decided", "msgId": parts[0],
                  "decision": parts[1], "via": "control-file"])
          } catch {
            emit(["event": "mac_decide_error", "msgId": parts[0],
                  "error": "\(error)"])
          }
        }
      }
      if let controlFile = cfg["loginSyncControlFile"] as? String,
         let content = try? String(
           contentsOfFile: controlFile, encoding: .utf8),
         !content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
        try? FileManager.default.removeItem(atPath: controlFile)
        let cmd = content.trimmingCharacters(in: .whitespacesAndNewlines)
        let deviceId = store.settings.relay.devices.first?.deviceId ?? ""
        do {
          if cmd.hasPrefix("offer:") {
            let ids = cmd.dropFirst(6).split(separator: ",").map(String.init)
            try createLoginSyncOffer(deviceId: deviceId, accountIds: ids)
            emit(["event": "login_sync_offer_created", "accounts": ids.count])
          } else if cmd.hasPrefix("logout:") {
            try requestPhoneLogout(
              deviceId: deviceId, accountId: String(cmd.dropFirst(7)))
            emit(["event": "login_sync_logout_requested"])
          } else if cmd.hasPrefix("isolation:") {
            // isolation:<group|direct>:<id>:<sync 0/1/->:<iso 0/1/->
            let p = cmd.split(separator: ":").map(String.init)
            if p.count == 5 {
              let r = try setChatIsolation(
                kind: p[1], id: p[2],
                sync: p[3] == "-" ? nil : p[3] == "1",
                isolated: p[4] == "-" ? nil : p[4] == "1",
                deleteRemoteCopy: nil)
              emit(["event": "chat_isolation_set", "id": p[2],
                    "sync": r.sync, "isolated": r.isolated])
            }
          } else if cmd == "logoutAll" {
            let n = try requestPhoneLogoutAll(deviceId: deviceId)
            emit(["event": "login_sync_logout_requested", "count": n])
          }
          persistAndEmit()
        } catch {
          emit(["event": "login_sync_control_error",
                "error": error.localizedDescription])
        }
      }
      let decisionsDone = store.approvalAudit.filter {
        $0.result != "accepted"
      }.count
      let loginDelivered = store.loginSyncAudit.filter { $0.action == "delivered" }.count
      let logoutAcked = store.loginSyncAudit.filter { $0.action == "logout_acked" }.count
      let expectedDelivered = (cfg["expectedLoginSyncDelivered"] as? NSNumber)?.intValue ?? 0
      let expectedLogoutAcked = (cfg["expectedLogoutAcked"] as? NSNumber)?.intValue ?? 0
      if remoteSelfTestBoundRpcCount >= expectedRpcs
        && decisionsDone >= expectedDecisions
        && loginDelivered >= expectedDelivered
        && logoutAcked >= expectedLogoutAcked {
        emit([
          "event": "done", "boundRpcs": remoteSelfTestBoundRpcCount,
          "devices": store.settings.relay.devices.count,
          "approvalDecisions": store.approvalAudit.map {
            [
              "member": $0.member, "group": $0.group,
              "decision": $0.decision, "result": $0.result,
              "deviceName": $0.deviceName,
              "cardId": $0.cardId ?? "", "source": $0.source ?? "",
            ] as [String: Any]
          },
          "loginSyncAudit": store.loginSyncAudit.map {
            ["action": $0.action, "aliases": $0.accountAliases,
             "cookieCount": $0.cookieCount, "deviceName": $0.deviceName]
              as [String: Any]
          },
          "syncedLogins": store.syncedLogins.map {
            ["accountId": $0.accountId, "alias": $0.accountAlias,
             "status": $0.status, "cookieCount": $0.cookieCount]
              as [String: Any]
          },
          "groupStatuses": store.groupChats
            .first(where: { $0.id == "selftest-approval-group" })?
            .messages.map(\.status) ?? [],
          "chatIsolation": store.groupChats.map {
            ["id": $0.id, "sync": $0.syncToOtherDevices,
             "isolated": $0.memoryIsolated] as [String: Any]
          },
          "directIsolation": store.directChats.map {
            ["id": $0.id, "sync": $0.syncToOtherDevices,
             "isolated": $0.memoryIsolated] as [String: Any]
          },
        ])
        return 0
      }
      try? await Task.sleep(nanoseconds: 300_000_000)
    }
    emit([
      "event": "timeout", "boundRpcs": remoteSelfTestBoundRpcCount,
      "payloadWritten": payloadWritten,
      "devices": store.settings.relay.devices.count,
      "approvalDecisions": store.approvalAudit.map {
        [
          "member": $0.member, "group": $0.group,
          "decision": $0.decision, "result": $0.result,
          "deviceName": $0.deviceName,
          "cardId": $0.cardId ?? "", "source": $0.source ?? "",
        ] as [String: Any]
      },
      "loginSyncAudit": store.loginSyncAudit.map {
        ["action": $0.action, "aliases": $0.accountAliases,
         "cookieCount": $0.cookieCount] as [String: Any]
      },
      "syncedLogins": store.syncedLogins.map {
        ["accountId": $0.accountId, "status": $0.status] as [String: Any]
      },
      "groupStatuses": store.groupChats
        .first(where: { $0.id == "selftest-approval-group" })?
        .messages.map { ["id": $0.id, "status": $0.status] } ?? [],
    ])
    return 2
  }

  /// 1.13.8 per-chat isolation switches. Two independent toggles:
  /// syncToOtherDevices (default on; off = local-only, invisible to
  /// the other device, excluded from relay snapshot/dispatch and
  /// WebDAV sync records) and memoryIsolated (default off; turning
  /// sync off auto-turns isolation on, user may turn it back off).
  /// Toggling isolation bumps the protocol session epoch so isolated
  /// and shared histories never share a server-side thread.
  /// deleteRemoteCopy only matters when sync is turned off: default
  /// keeps the other device's existing copy untouched (frozen sync
  /// records); true lets the next sync tombstone it.
  func setChatIsolation(
    kind: String, id: String, sync: Bool?, isolated: Bool?,
    deleteRemoteCopy: Bool?
  ) throws -> (sync: Bool, isolated: Bool) {
    if kind == "group" {
      guard let idx = store.groupChats.firstIndex(where: { $0.id == id }) else {
        throw AppError("群聊不存在")
      }
      var g = store.groupChats[idx]
      let oldSync = g.syncToOtherDevices
      let oldIso = g.memoryIsolated
      if let sync { g.syncToOtherDevices = sync }
      if let isolated { g.memoryIsolated = isolated }
      if oldSync && !g.syncToOtherDevices && isolated == nil {
        g.memoryIsolated = true
      }
      if !g.syncToOtherDevices {
        if let deleteRemoteCopy { g.remoteCopyDeletePending = deleteRemoteCopy }
      } else {
        g.remoteCopyDeletePending = false
      }
      if g.memoryIsolated != oldIso {
        g.protocolTopicEpoch += 1
        g.protocolSessions = []
        g.threadBindings = []
        g.contextDelivery = []
        g.briefAcks = []
        groupContextSynced = groupContextSynced.filter { !$0.key.hasPrefix("\(id)|") }
      }
      store.groupChats[idx] = g
      notice = !g.syncToOtherDevices
        ? "「\(g.name)」已设为仅本机\(g.memoryIsolated ? "·已隔离" : "")：另一端不可见，历史保留在本机"
        : "「\(g.name)」同步到其他设备：\(g.memoryIsolated ? "记忆隔离开" : "记忆隔离关")"
      _ = persistAndEmit()
      return (g.syncToOtherDevices, g.memoryIsolated)
    } else {
      guard let idx = store.directChats.firstIndex(where: { $0.id == id }) else {
        throw AppError("单聊不存在")
      }
      var c = store.directChats[idx]
      let oldSync = c.syncToOtherDevices
      let oldIso = c.memoryIsolated
      if let sync { c.syncToOtherDevices = sync }
      if let isolated { c.memoryIsolated = isolated }
      if oldSync && !c.syncToOtherDevices && isolated == nil {
        c.memoryIsolated = true
      }
      if !c.syncToOtherDevices {
        if let deleteRemoteCopy { c.remoteCopyDeletePending = deleteRemoteCopy }
      } else {
        c.remoteCopyDeletePending = false
      }
      if c.memoryIsolated != oldIso { c.isolationEpoch += 1 }
      c.updatedAtMs = nowMs()
      store.directChats[idx] = c
      notice = !c.syncToOtherDevices
        ? "单聊已设为仅本机\(c.memoryIsolated ? "·已隔离" : "")：另一端不可见，历史保留在本机"
        : "单聊同步到其他设备：\(c.memoryIsolated ? "记忆隔离开" : "记忆隔离关")"
      _ = persistAndEmit()
      return (c.syncToOtherDevices, c.memoryIsolated)
    }
  }

  /// 1.13.9 idempotency wrapper for bound sendChat/sendGroup: a
  /// phone retry with the same clientRequestId (e.g. after the
  /// connection dropped mid-send, attachments included) returns the
  /// cached result instead of sending twice. Records persist 24h.
  private func handleRelayRpc(method: String, params: [String: Any], caller: RelayCaller) async -> (ok: Bool, data: Any?, error: String?) {
    guard (method == "relay.sendChat" || method == "relay.sendGroup"),
          let deviceId = caller.boundDeviceId,
          let clientRequestId = (params["clientRequestId"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines),
          !clientRequestId.isEmpty, clientRequestId.count <= 128 else {
      return await handleRelayRpcInner(method: method, params: params, caller: caller)
    }
    let dedupeKey = RemoteCrypto.sha256Hex(
      Data("\(deviceId)\n\(method)\n\(clientRequestId)".utf8))
    let now = nowMs()
    store.settings.relay.sendDedupe.removeAll { now - $0.createdAtMs > 86_400_000 }
    if let hit = store.settings.relay.sendDedupe.first(where: { $0.key == dedupeKey }),
       var data = (try? JSONSerialization.jsonObject(
         with: Data(hit.resultJson.utf8))) as? [String: Any] {
      data["deduped"] = true
      return (true, data, nil)
    }
    if let inFlight = boundDispatchInFlight[dedupeKey] {
      return await inFlight.value
    }
    let task = Task { @MainActor [weak self] () -> (ok: Bool, data: Any?, error: String?) in
      guard let self else { return (false, nil, "internal: 桌面端正在关闭") }
      let result = await self.handleRelayRpcInner(
        method: method, params: params, caller: caller)
      if result.ok, let data = result.data as? [String: Any],
         let json = try? JSONSerialization.data(withJSONObject: data),
         let jsonStr = String(data: json, encoding: .utf8) {
        self.store.settings.relay.sendDedupe.append(RelaySendDedupeRecord(
          key: dedupeKey, method: method, resultJson: jsonStr,
          createdAtMs: nowMs()))
        if self.store.settings.relay.sendDedupe.count > 500 {
          self.store.settings.relay.sendDedupe.removeFirst(
            self.store.settings.relay.sendDedupe.count - 500)
        }
        self.persistAndEmit()
      }
      return result
    }
    boundDispatchInFlight[dedupeKey] = task
    let result = await task.value
    boundDispatchInFlight.removeValue(forKey: dedupeKey)
    return result
  }

  private func handleRelayRpcInner(method: String, params: [String: Any], caller: RelayCaller) async -> (ok: Bool, data: Any?, error: String?) {
    // 1.13.7: login-state pull is LAN-E2E-only, checked before every
    // other route so relay / legacy / token-only LAN callers can
    // never reach cookie data through any path.
    if method == "relay.loginSyncPull" {
      guard caller.isLanBound, let deviceId = caller.boundDeviceId else {
        phase2Log("login-sync reject code=login_sync_lan_only")
        return (false, nil,
          "login_sync_lan_only: 登录态同步仅限局域网加密通道，公网中继禁止传输 Cookie")
      }
      guard boundRateLimitOk(
        deviceId: deviceId, method: method, channel: .lan) else {
        return (false, nil, "rate_limited: 请求过于频繁，请稍后再试")
      }
      return await handleLoginSyncPull(params: params, deviceId: deviceId)
    }
    if let deviceId = caller.boundDeviceId {
      remoteSelfTestBoundRpcCount += 1
      guard Self.boundRelayMethods.contains(method) else {
        return (false, nil, "method_not_allowed: 绑定设备只能调用派活与远程界面接口")
      }
      guard boundRateLimitOk(
        deviceId: deviceId, method: method,
        channel: remoteAttachmentChannel(caller)) else {
        return (false, nil, "rate_limited: 请求过于频繁，请稍后再试")
      }
      if method.hasPrefix("relay.attachment") {
        // Bound-device E2E only (this branch is relay-bound or
        // LAN-bound; legacy/token callers never reach here).
        do {
          switch method {
          case "relay.attachmentBegin":
            return (true, try remoteAttachmentBegin(
              deviceId: deviceId, params: params,
              channel: remoteAttachmentChannel(caller)), nil)
          case "relay.attachmentChunk":
            return (true, try remoteAttachmentChunk(
              deviceId: deviceId, params: params,
              channel: remoteAttachmentChannel(caller)), nil)
          case "relay.attachmentStatus":
            return (true, try remoteAttachmentStatus(deviceId: deviceId, params: params), nil)
          case "relay.attachmentFinish":
            return (true, try remoteAttachmentFinish(
              deviceId: deviceId, params: params,
              channel: remoteAttachmentChannel(caller)), nil)
          case "relay.attachmentAbort":
            return (true, remoteAttachmentAbort(deviceId: deviceId, params: params), nil)
          default:
            return (false, nil, "method_not_allowed: \(method)")
          }
        } catch {
          return (false, nil, error.localizedDescription)
        }
      }
      if method == "relay.mediaInfo" || method == "relay.mediaChunk" {
        // Bound-device E2E only (relay-bound or LAN-bound branch);
        // legacy/token callers are rejected below, so media bytes
        // never travel plaintext LAN.
        do {
          return (true, try method == "relay.mediaInfo"
            ? remoteMediaInfo(params: params)
            : remoteMediaChunk(params: params), nil)
        } catch {
          return (false, nil, error.localizedDescription)
        }
      }
      if method == "relay.sendChat" || method == "relay.sendGroup" {
        let text = ((params["text"] as? String) ?? "")
          .trimmingCharacters(in: .whitespacesAndNewlines)
        let uploadIds = remoteAttachmentUploadIds(params)
        guard !uploadIds.invalid else {
          return (false, nil, "invalid_params: attachmentUploadIds 无效（最多 10 个）")
        }
        guard text.count <= 8000,
              !text.isEmpty || !uploadIds.ids.isEmpty else {
          return (false, nil, "invalid_params: text 必填（带附件时可为空）且不超过 8000 字符")
        }
        if params["attachments"] != nil {
          return (false, nil, "invalid_params: 远程发送不接受 Mac 本地路径附件（请先经附件上传通道上传）")
        }
        if !uploadIds.ids.isEmpty {
          let crid = ((params["clientRequestId"] as? String) ?? "")
            .trimmingCharacters(in: .whitespacesAndNewlines)
          guard !crid.isEmpty, crid.count <= 128 else {
            return (false, nil, "invalid_params: 带附件发送必须带 clientRequestId（幂等去重）")
          }
        }
      }
      // Dispatch/confirmation set has its own handler; the remote-host
      // UI set shares the legacy switch below (same payloads as PWA).
      let dispatchSet: Set<String> = [
        "relay.hostInfo", "relay.dispatchMembers", "relay.dispatchGroups",
        "relay.dispatchCreateGroup", "relay.dispatch", "relay.dispatchStatus",
        "relay.dispatchReplies", "relay.dispatchNudge", "relay.confirmations",
        "relay.decideConfirmation", "relay.loginSyncCommands", "relay.loginSyncAck",
      ]
      if dispatchSet.contains(method) {
        return await handleDispatchRelayRpc(method: method, params: params, caller: caller)
      }
    } else if method.hasPrefix("relay.attachment")
      || method.hasPrefix("relay.media") {
      return (false, nil,
        "attachment_bound_only: 附件上传/媒体下载仅限绑定设备加密通道（中继 E2E 或局域网 E2E），请先绑定手机")
    } else if Self.boundRelayMethods.contains(method)
      && !["relay.snapshot", "relay.getChat", "relay.loadEarlierChat",
           "relay.sendChat", "relay.newChat", "relay.listThreads",
           "relay.selectThread", "relay.getGroup", "relay.sendGroup",
           "relay.getDirect",
           "relay.setGroupWorkflow", "relay.refreshQuota",
           "relay.setChatIsolation"].contains(method) {
      return await handleDispatchRelayRpc(method: method, params: params, caller: caller)
    }
    // Self-test demo chat (seedUiDemo): canned replies for fake
    // accounts only, after whitelist + rate-limit checks above.
    if remoteSelfTestAutoConfirm,
       let accId = params["accountId"] as? String,
       accId.hasPrefix("selftest-acc-"),
       ["relay.getChat", "relay.loadEarlierChat", "relay.sendChat",
        "relay.newChat", "relay.listThreads", "relay.selectThread"]
        .contains(method) {
      switch method {
      case "relay.sendChat":
        var text = ((params["text"] as? String) ?? "")
          .trimmingCharacters(in: .whitespacesAndNewlines)
        let demoUploadIds = remoteAttachmentUploadIds(params).ids
        if !demoUploadIds.isEmpty {
          guard let deviceId = caller.boundDeviceId,
                let atts = try? resolveRemoteAttachments(
                  deviceId: deviceId, uploadIds: demoUploadIds,
                  channel: remoteAttachmentChannel(caller)) else {
            return (false, nil, "attachment_not_ready: 附件尚未上传完成或已过期，请重新上传")
          }
          markRemoteAttachmentsConsumed(
            deviceId: deviceId, uploadIds: demoUploadIds)
          let names = atts.map(\.name).joined(separator: "、")
          text = (text.isEmpty ? "请查看并分析附件内容。" : text)
            + "\n[附件 ×\(atts.count)：\(names)]"
        }
        var msgs = remoteSelfTestDemoChats[accId] ?? []
        msgs.append(["role": "user", "content": text])
        remoteSelfTestDemoChats[accId] = msgs
        remoteSelfTestDemoGenerating.insert(accId)
        Task { @MainActor [weak self] in
          try? await Task.sleep(nanoseconds: 2_500_000_000)
          guard let self else { return }
          var cur = self.remoteSelfTestDemoChats[accId] ?? []
          cur.append([
            "role": "assistant",
            "content": "（自测回复）已收到：「\(text.prefix(60))」。这是模拟器验收的演示回复，经中继实时同步到手机。",
          ])
          self.remoteSelfTestDemoChats[accId] = cur
          self.remoteSelfTestDemoGenerating.remove(accId)
          self.relayService?.sendBoundEvent(
            event: "ui.updated", data: ["demoChat": accId])
        }
        return (true, ["sent": true, "accountId": accId], nil)
      case "relay.newChat":
        remoteSelfTestDemoChats[accId] = []
        remoteSelfTestDemoTitles[accId] = "新对话（自测）"
        return (true, [
          "ok": true, "accountId": accId, "title": "新对话（自测）",
          "isGenerating": false, "hasPendingApproval": false,
          "messages": [[String: Any]](),
        ], nil)
      case "relay.listThreads":
        return (true, [
          "accountId": accId, "title": "Muse",
          "threads": [
            ["title": remoteSelfTestDemoTitles[accId] ?? "抖音计划（自测）",
             "href": "https://muse.ai/selftest/main", "preview": "",
             "active": true, "unread": false, "isSideChat": false],
            ["title": "雪山方案（自测旁聊）",
             "href": "https://muse.ai/selftest/side", "preview": "",
             "active": false, "unread": true, "isSideChat": true],
          ],
          "sideChats": [], "spaces": [], "navTabs": [],
        ], nil)
      case "relay.selectThread":
        let label = (params["label"] as? String) ?? "Muse"
        remoteSelfTestDemoTitles[accId] = label
        return (true, [
          "accountId": accId, "title": label,
          "isGenerating": remoteSelfTestDemoGenerating.contains(accId),
          "hasPendingApproval": false,
          "messages": remoteSelfTestDemoChats[accId] ?? [],
        ], nil)
      default: // getChat / loadEarlierChat
        return (true, [
          "accountId": accId,
          "title": remoteSelfTestDemoTitles[accId] ?? "Muse",
          "isGenerating": remoteSelfTestDemoGenerating.contains(accId),
          "hasPendingApproval": false,
          "messages": remoteSelfTestDemoChats[accId] ?? [],
        ], nil)
      }
    }
    do {
      switch method {
      case "relay.snapshot":
        let accList: [[String: Any]] = store.accounts.map { acc in
          var item: [String: Any] = [
            "id": acc.id,
            "alias": acc.alias,
            "authState": acc.authState,
            "botState": accountBotStates[acc.id] ?? "idle",
            "pinned": acc.pinned,
            "tags": acc.tags,
            "warm": warmPool[acc.id]?.ready ?? false,
          ]
          if let email = acc.email { item["email"] = email }
          if let av = acc.avatarUrl { item["avatarUrl"] = av }
          if let qt = acc.quotaText { item["quotaText"] = qt }
          if let qp = acc.quotaPercent { item["quotaPercent"] = qp }
          if let qd = acc.quotaDetail, let qdObj = try? toJsonObj(qd) { item["quotaDetail"] = qdObj }
          return item
        }
        // 1.13.8: local-only groups are invisible to the other device.
        let grpList: [[String: Any]] = store.groupChats.filter(\.syncToOtherDevices).map { g in
          let members: [[String: Any]] = g.members.map { m in
            ["kind": m.kind, "id": m.id, "name": resolveMemberDisplayName(m)]
          }
          let lastPreview = g.messages.last?.content.trimmingCharacters(in: .whitespacesAndNewlines).prefix(80) ?? ""
          return [
            "id": g.id,
            "name": g.name,
            "workflowMode": g.workflowMode,
            "members": members,
            "messageCount": g.messages.count,
            "lastPreview": String(lastPreview),
            "memoryIsolated": g.memoryIsolated,
          ]
        }
        // 1.13.11: direct chats are readable on the phone (media
        // included); local-only chats stay invisible (1.13.8).
        let directList: [[String: Any]] = store.directChats
          .filter(\.syncToOtherDevices).map { c in
            let lastPreview = c.messages.last?.content
              .trimmingCharacters(in: .whitespacesAndNewlines)
              .prefix(80) ?? ""
            return [
              "id": c.id,
              "title": c.title,
              "memberName": directMemberAlias(c.member),
              "messageCount": c.messages.count,
              "lastPreview": String(lastPreview),
              "memoryIsolated": c.memoryIsolated,
            ]
          }
        let qpList: [[String: Any]] = store.quickPrompts.map { qp in
          ["id": qp.id, "label": qp.label, "content": qp.content]
        }
        let hostName = Host.current().localizedName ?? ProcessInfo.processInfo.hostName
        let data: [String: Any] = [
          "hostName": hostName,
          "platform": "darwin",
          "appVersion": currentAppVersion(),
          "activeAccountId": activeAccountId as Any,
          "accounts": accList,
          "groups": grpList,
          "directChats": directList,
          "quickPrompts": qpList,
          "ts": nowMs(),
        ]
        return (true, data, nil)

      case "relay.getChat":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let entry = try await prepareAccountViewForRelay(accId)
        let obj = await readChatWithHydrationRetry(entry)
        let data: [String: Any] = [
          "accountId": accId,
          "title": (obj["title"] as? String) ?? "Muse",
          "url": (obj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "isGenerating": (obj["isGenerating"] as? Bool) ?? (accountBotStates[accId] == "working"),
          "hasPendingApproval": (obj["hasPendingApproval"] as? Bool) ?? (accountBotStates[accId] == "needs_auth"),
          "messages": sanitizeRelayMessages((obj["messages"] as? [[String: Any]]) ?? []),
        ]
        return (true, data, nil)

      case "relay.loadEarlierChat":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let entry = try await prepareAccountViewForRelay(accId)
        _ = try? await entry.webView.evaluateJavaScript(MuseScripts.relayScrollEarlierJs)
        try? await Task.sleep(nanoseconds: 700_000_000)
        let obj = await readChatWithHydrationRetry(entry)
        let data: [String: Any] = [
          "accountId": accId,
          "title": (obj["title"] as? String) ?? "Muse",
          "url": (obj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "isGenerating": (obj["isGenerating"] as? Bool) ?? (accountBotStates[accId] == "working"),
          "hasPendingApproval": (obj["hasPendingApproval"] as? Bool) ?? (accountBotStates[accId] == "needs_auth"),
          "messages": sanitizeRelayMessages((obj["messages"] as? [[String: Any]]) ?? []),
        ]
        return (true, data, nil)

      case "relay.sendChat":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        var text = ((params["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let chatUploadIds = remoteAttachmentUploadIds(params)
        guard !chatUploadIds.invalid else {
          return (false, nil, "invalid_params: attachmentUploadIds 无效（最多 10 个）")
        }
        if text.isEmpty, !chatUploadIds.ids.isEmpty {
          text = "请查看并分析附件内容。"
        }
        guard !text.isEmpty else { return (false, nil, "消息内容不能为空") }
        // 1.13.9 attachments: resolve finished bound-device uploads
        // into DOM copies (bytes inline, Mac path stripped). Failure
        // is explicit — never a silent text-only send.
        var domAttachments: [GroupChatAttachment] = []
        if !chatUploadIds.ids.isEmpty {
          guard let deviceId = caller.boundDeviceId else {
            return (false, nil, "attachment_bound_only: 附件发送仅限绑定设备加密通道")
          }
          do {
            domAttachments = try resolveRemoteAttachments(
              deviceId: deviceId, uploadIds: chatUploadIds.ids,
              channel: remoteAttachmentChannel(caller)
            ).map { try remoteAttachmentDomCopy($0) }
          } catch {
            return (false, nil, error.localizedDescription)
          }
        }
        let entry = try await prepareAccountViewForRelay(accId)
        let host = entry.webView.url?.host ?? "muse.ai"
        let adapter = resolveAdapterForHost(store.siteAdapterOverrides, host: host)
        let jobId = "relay_\(UUID().uuidString.prefix(8))"
        let sendJs = MuseScripts.buildGroupSendJs(
          adapter: adapter, jobId: jobId, promptText: text,
          attachments: domAttachments, deferSubmit: !domAttachments.isEmpty)
        var okSent = false
        var attachedPendingVerify = false
        var lastErr = "发送失败，请确认账号已登录且页面加载完成"
        for attempt in 0..<8 {
          if let raw = (try? await entry.webView.evaluateJavaScript(sendJs)) as? String,
             let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any] {
            if (obj["ok"] as? Bool) == true {
              okSent = true
              attachedPendingVerify =
                (obj["status"] as? String) == "attached_pending_verify"
              if attachedPendingVerify,
                 ((obj["attached"] as? NSNumber)?.intValue ?? 0) == 0 {
                okSent = false
                lastErr = "附件未送达：页面未接受附件，已取消发送"
              }
              break
            }
            let st = (obj["status"] as? String) ?? ""
            lastErr = (obj["error"] as? String) ?? lastErr
            if st != "no_composer" && st != "retry_soon" { break }
          }
          if attempt < 7 { try? await Task.sleep(nanoseconds: 450_000_000) }
        }
        if okSent, attachedPendingVerify {
          // Same preview verification as the group DOM path: only
          // submit once an attachment preview actually appeared.
          var verified = false
          let checkJs = MuseScripts.buildGroupAttachmentCheckJs(jobId: jobId)
          for _ in 0..<10 {
            try? await Task.sleep(nanoseconds: 450_000_000)
            if let raw = (try? await entry.webView.evaluateJavaScript(checkJs)) as? String,
               let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
               (obj["ok"] as? Bool) == true {
              let preview = (obj["preview"] as? NSNumber)?.intValue ?? 0
              let baseline = (obj["baseline"] as? NSNumber)?.intValue ?? 0
              if preview > baseline { verified = true; break }
            }
          }
          if !verified {
            return (false, nil, "附件未送达：未检测到附件预览，已取消发送（文本与附件保留在该账号输入框，请回 Mac 处理）")
          }
          let submitJs = MuseScripts.buildGroupSubmitJs(adapter: adapter)
          let submitRaw = (try? await entry.webView.evaluateJavaScript(submitJs)) as? String
          let submitObj = submitRaw.flatMap {
            try? JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any]
          }
          guard (submitObj?["ok"] as? Bool) == true else {
            return (false, nil, "附件已就绪但发送按钮触发失败，请前往该账号页面手动发送")
          }
        }
        if !okSent { return (false, nil, lastErr) }
        if !chatUploadIds.ids.isEmpty, let deviceId = caller.boundDeviceId {
          markRemoteAttachmentsConsumed(
            deviceId: deviceId, uploadIds: chatUploadIds.ids)
        }
        accountBotStates[accId] = "working"
        emitSnapshot()
        return (true, [
          "sent": true, "accountId": accId,
          "attachmentCount": chatUploadIds.ids.count,
        ], nil)

      case "relay.newChat":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        // Batch A fix: loading https://muse.ai/ is the MAIN chat, not
        // a new conversation — the phone saw the old thread and
        // reported 新建会话不能用. Click the real 新建旁聊 control
        // (same proven path as group thread establishment) and only
        // report success once a fresh thread is verified.
        let entry = try await prepareAccountViewForRelay(accId)
        let host = entry.webView.url?.host ?? "muse.ai"
        let adapter = resolveAdapterForHost(store.siteAdapterOverrides, host: host)
        let before = await probeThreadState(entry: entry, adapter: adapter)
        if before.login {
          return (false, nil, "账号未登录，请先在 Mac 上登录该账号再新建会话")
        }
        var clicked = false
        var lastKind = "init"
        var established = false
        let deadline = Date().addingTimeInterval(18)
        while Date() < deadline {
          let st = await probeThreadState(entry: entry, adapter: adapter)
          if st.login {
            return (false, nil, "账号未登录，请先在 Mac 上登录该账号再新建会话")
          }
          if st.composer && clicked {
            let movedOff = st.path != before.path
            let historyDropped = before.history > 0 && st.history >= 0
              && st.history < before.history
            if movedOff || historyDropped || st.history == 0 {
              established = true
              break
            }
          }
          if st.composer {
            let (didClick, kind, _) = await clickNewSideChat(entry: entry)
            lastKind = kind
            if didClick { clicked = true }
          }
          try? await Task.sleep(nanoseconds: 850_000_000)
        }
        guard established else {
          phase2Log("relay newChat NOT established account=\(accId) clicked=\(clicked) lastKind=\(lastKind) beforePath=\(before.path) beforeHistory=\(before.history)")
          return (false, nil, "新建会话失败：Mac 页面上没找到新建旁聊入口或新会话未打开（\(lastKind)），请确认该账号页面已加载后重试")
        }
        phase2Log("relay newChat established account=\(accId) path=\(entry.webView.url?.path ?? "/") kind=\(lastKind)")
        let chatObj = await readChatWithHydrationRetry(entry)
        return (true, [
          "ok": true,
          "accountId": accId,
          "title": (chatObj["title"] as? String) ?? "新对话",
          "url": (chatObj["url"] as? String)
            ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "isGenerating": false,
          "hasPendingApproval": false,
          "messages": sanitizeRelayMessages(
            (chatObj["messages"] as? [[String: Any]]) ?? []),
        ], nil)

      case "relay.listThreads":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let entry = try await prepareAccountViewForRelay(accId)
        var raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
        var obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        var threads = (obj["threads"] as? [[String: Any]]) ?? []
        if threads.isEmpty || (threads.count == 1 && ((threads.first?["isSideChat"] as? Bool) != true)) {
          let openRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSideChatsJs)) as? String ?? "{}"
          let openObj = (try? JSONSerialization.jsonObject(with: Data(openRaw.utf8)) as? [String: Any]) ?? [:]
          if (openObj["clicked"] as? Bool) == true {
            try? await Task.sleep(nanoseconds: 550_000_000)
            raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
            obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
            threads = (obj["threads"] as? [[String: Any]]) ?? []
            if threads.isEmpty {
              try? await Task.sleep(nanoseconds: 500_000_000)
              raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
              obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
              threads = (obj["threads"] as? [[String: Any]]) ?? []
            }
          }
        }
        return (true, [
          "accountId": accId,
          "url": (obj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "title": (obj["title"] as? String) ?? "Muse",
          "threads": threads,
          "sideChats": (obj["sideChats"] as? [[String: Any]]) ?? [],
          "spaces": (obj["spaces"] as? [[String: Any]]) ?? [],
          "navTabs": (obj["navTabs"] as? [[String: Any]]) ?? [],
          "newSideChatLabel": (obj["newSideChatLabel"] as? String) ?? "",
          "newSpaceLabel": (obj["newSpaceLabel"] as? String) ?? "",
        ], nil)

      case "relay.listSpaces":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let entry = try await prepareAccountViewForRelay(accId)
        var raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
        var obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        var spaces = (obj["spaces"] as? [[String: Any]]) ?? []
        if spaces.isEmpty {
          let openSpRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSpacesJs)) as? String ?? "{}"
          let openSpObj = (try? JSONSerialization.jsonObject(with: Data(openSpRaw.utf8)) as? [String: Any]) ?? [:]
          if (openSpObj["clicked"] as? Bool) == true {
            try? await Task.sleep(nanoseconds: 550_000_000)
            raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
            obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
            spaces = (obj["spaces"] as? [[String: Any]]) ?? []
          }
        }
        if spaces.isEmpty {
          let openSideRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSideChatsJs)) as? String ?? "{}"
          let openSideObj = (try? JSONSerialization.jsonObject(with: Data(openSideRaw.utf8)) as? [String: Any]) ?? [:]
          if (openSideObj["clicked"] as? Bool) == true {
            try? await Task.sleep(nanoseconds: 550_000_000)
            raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayListThreadsJs)) as? String ?? "{}"
            obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
            spaces = (obj["spaces"] as? [[String: Any]]) ?? []
          }
        }
        let viewRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadSectionViewJs)) as? String ?? "{}"
        let viewObj = (try? JSONSerialization.jsonObject(with: Data(viewRaw.utf8)) as? [String: Any]) ?? [:]
        return (true, [
          "accountId": accId,
          "title": (obj["title"] as? String) ?? "空间",
          "url": (obj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "spaces": spaces,
          "items": (viewObj["items"] as? [[String: Any]]) ?? [],
          "actions": (viewObj["actions"] as? [[String: Any]]) ?? [],
          "navTabs": (obj["navTabs"] as? [[String: Any]]) ?? (viewObj["navTabs"] as? [[String: Any]]) ?? [],
          "newSpaceLabel": (obj["newSpaceLabel"] as? String) ?? "",
          "summaryText": (viewObj["summaryText"] as? String) ?? "",
          "hasIframe": (viewObj["hasIframe"] as? Bool) ?? false,
        ], nil)

      case "relay.openSpace":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let href = (params["href"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let label = (params["label"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let wantSnap = (params["wantSnapshot"] as? Bool) ?? false
        let entry = try await prepareAccountViewForRelay(accId)
        let hasTarget = (href?.isEmpty == false) || (label?.isEmpty == false)
        let startedAt = nowMs()
        if hasTarget {
          let targetKey = "\(href ?? "")|\(label ?? "")"
          if lastOpenedSpaceKey[accId] != targetKey {
            childSpaceFrames.removeValue(forKey: accId)
            lastOpenedSpaceKey[accId] = targetKey
            _ = try? await entry.webView.evaluateJavaScript("window.__museClearChildSpaces && window.__museClearChildSpaces();")
          }
          let clickJs = MuseScripts.buildRelayClickItemJs(href: href, label: label)
          var raw = (try? await entry.webView.evaluateJavaScript(clickJs)) as? String ?? "{}"
          var res = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
          if (res["ok"] as? Bool) != true {
            let openSpRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSpacesJs)) as? String ?? "{}"
            let openSpObj = (try? JSONSerialization.jsonObject(with: Data(openSpRaw.utf8)) as? [String: Any]) ?? [:]
            if (openSpObj["clicked"] as? Bool) != true {
              _ = try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSideChatsJs)
            }
            try? await Task.sleep(nanoseconds: 500_000_000)
            raw = (try? await entry.webView.evaluateJavaScript(clickJs)) as? String ?? "{}"
            res = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
          }
          if (res["ok"] as? Bool) != true, let h = href, let u = URL(string: h),
             let host = u.host?.lowercased(), host == "muse.ai" || host.hasSuffix(".muse.ai") {
            entry.webView.load(URLRequest(url: u))
          }
          try? await Task.sleep(nanoseconds: 650_000_000)
        } else {
          try? await Task.sleep(nanoseconds: 200_000_000)
        }
        let payload = await collectSpaceDetailPayload(
          accId: accId,
          entry: entry,
          fallbackTitle: label,
          startedAtMs: startedAt,
          wantSnapshot: wantSnap,
          maxWaitAttempts: hasTarget ? 12 : 4
        )
        return (true, payload, nil)

      case "relay.interactSpace":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let action = ((params["action"] as? String) ?? "refresh").lowercased()
        let wantSnap = (params["wantSnapshot"] as? Bool) ?? (action == "tap" || action == "scroll" || action == "snapshot")
        let entry = try await prepareAccountViewForRelay(accId)
        let cropDict = params["cropRect"] as? [String: Any]
        let cx = (cropDict?["x"] as? NSNumber)?.doubleValue ?? 0
        let cy = (cropDict?["y"] as? NSNumber)?.doubleValue ?? 0
        let cw = (cropDict?["w"] as? NSNumber)?.doubleValue ?? Double(entry.webView.bounds.width)
        let ch = (cropDict?["h"] as? NSNumber)?.doubleValue ?? Double(entry.webView.bounds.height)
        let startedAt = nowMs()

        if action == "clickact" {
          let actId = (params["actId"] as? String) ?? ""
          let actLabel = (params["label"] as? String) ?? ""
          _ = try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayClickActJs(actId: actId, label: actLabel))
          try? await Task.sleep(nanoseconds: 600_000_000)
        } else if action == "tap" {
          let rx = max(0, min(1, (params["rx"] as? NSNumber)?.doubleValue ?? 0.5))
          let ry = max(0, min(1, (params["ry"] as? NSNumber)?.doubleValue ?? 0.5))
          let vx = cx + rx * cw
          let vy = cy + ry * ch
          let tapRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayTapPointJs(x: vx, y: vy))) as? String ?? "{}"
          let tapObj = (try? JSONSerialization.jsonObject(with: Data(tapRaw.utf8)) as? [String: Any]) ?? [:]
          if (tapObj["hitCrossOriginIframe"] as? Bool) == true {
            dispatchNativeWebViewClick(entry.webView, vx: vx, vy: vy)
          }
          try? await Task.sleep(nanoseconds: 550_000_000)
        } else if action == "scroll" {
          let dy = (params["deltaY"] as? NSNumber)?.doubleValue ?? 420
          let vx = cx + cw * 0.5
          let vy = cy + ch * 0.5
          _ = try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayScrollSpaceJs(x: vx, y: vy, deltaY: dy))
          try? await Task.sleep(nanoseconds: 350_000_000)
        } else {
          try? await Task.sleep(nanoseconds: 250_000_000)
        }

        let prevTitle = (params["title"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let payload = await collectSpaceDetailPayload(
          accId: accId,
          entry: entry,
          fallbackTitle: prevTitle,
          startedAtMs: startedAt,
          wantSnapshot: wantSnap,
          maxWaitAttempts: action == "clickact" ? 5 : 3
        )
        return (true, payload, nil)

      case "relay.selectThread":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let href = (params["href"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let label = (params["label"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let entry = try await prepareAccountViewForRelay(accId)
        let prevUrl = entry.webView.url?.absoluteString ?? ""
        let clickJs = MuseScripts.buildRelayClickItemJs(href: href, label: label)
        var raw = (try? await entry.webView.evaluateJavaScript(clickJs)) as? String ?? "{}"
        var res = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        if (res["ok"] as? Bool) != true {
          let openRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenSideChatsJs)) as? String ?? "{}"
          let openObj = (try? JSONSerialization.jsonObject(with: Data(openRaw.utf8)) as? [String: Any]) ?? [:]
          if (openObj["clicked"] as? Bool) == true {
            try? await Task.sleep(nanoseconds: 220_000_000)
            raw = (try? await entry.webView.evaluateJavaScript(clickJs)) as? String ?? "{}"
            res = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
          }
        }
        if (res["ok"] as? Bool) != true, let h = href, let u = URL(string: h),
           let host = u.host?.lowercased(), host == "muse.ai" || host.hasSuffix(".muse.ai") {
          entry.webView.load(URLRequest(url: u))
        }
        // Adaptive fast settle: return as soon as SPA route changes (~180-300ms instead of fixed 850ms)
        try? await Task.sleep(nanoseconds: 180_000_000)
        for _ in 0..<5 {
          let curUrl = entry.webView.url?.absoluteString ?? ""
          if !curUrl.isEmpty && curUrl != prevUrl { break }
          try? await Task.sleep(nanoseconds: 120_000_000)
        }
        let chatObj = await readChatWithHydrationRetry(entry)
        return (true, [
          "accountId": accId,
          "title": (chatObj["title"] as? String) ?? "Muse",
          "url": (chatObj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "isGenerating": (chatObj["isGenerating"] as? Bool) ?? (accountBotStates[accId] == "working"),
          "hasPendingApproval": (chatObj["hasPendingApproval"] as? Bool) ?? (accountBotStates[accId] == "needs_auth"),
          "messages": sanitizeRelayMessages((chatObj["messages"] as? [[String: Any]]) ?? []),
        ], nil)

      case "relay.navigateSection":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let section = ((params["section"] as? String) ?? "spaces").lowercased()
        let customUrl = (params["url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let clickLabel = (params["clickLabel"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)

        if section == "focusdesktop" {
          activeAccountId = accId
          activeSection = "accounts"
          _ = try await ensureAccountView(accId, foreground: true)
          layoutWebViews()
          emitSnapshot()
          return (true, ["ok": true, "section": section], nil)
        }

        let entry = try await prepareAccountViewForRelay(accId)
        switch section {
        case "reload":
          entry.webView.reload()
          try? await Task.sleep(nanoseconds: 900_000_000)
        case "chat":
          _ = try? await entry.webView.evaluateJavaScript(MuseScripts.relayCloseOverlayJs)
          let curUrl = entry.webView.url?.absoluteString ?? ""
          if curUrl.contains("/spaces") || curUrl.contains("/settings") {
            entry.webView.load(URLRequest(url: URL(string: "https://muse.ai/")!))
            try? await Task.sleep(nanoseconds: 850_000_000)
          }
        case "spaces":
          _ = try? await entry.webView.evaluateJavaScript(MuseScripts.relayCloseOverlayJs)
          let curPath = entry.webView.url?.path ?? ""
          if !curPath.hasPrefix("/spaces") {
            let js = MuseScripts.buildRelayClickItemJs(href: "https://muse.ai/spaces", label: "Spaces")
            _ = try? await entry.webView.evaluateJavaScript(js)
            try? await Task.sleep(nanoseconds: 900_000_000)
          }
        case "settings":
          let openRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayOpenMuseSettingsJs)) as? String ?? "{}"
          let openObj = (try? JSONSerialization.jsonObject(with: Data(openRaw.utf8)) as? [String: Any]) ?? [:]
          if (openObj["needsSecondClick"] as? Bool) == true {
            try? await Task.sleep(nanoseconds: 420_000_000)
            let r1 = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayClickItemJs(href: nil, label: "设置"))) as? String ?? "{}"
            let o1 = (try? JSONSerialization.jsonObject(with: Data(r1.utf8)) as? [String: Any]) ?? [:]
            if (o1["ok"] as? Bool) != true {
              _ = try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayClickItemJs(href: nil, label: "Settings"))
            }
          }
          try? await Task.sleep(nanoseconds: 750_000_000)
        case "openitem":
          let js = MuseScripts.buildRelayClickItemJs(href: customUrl, label: clickLabel)
          _ = try? await entry.webView.evaluateJavaScript(js)
          try? await Task.sleep(nanoseconds: 700_000_000)
        default:
          if let uStr = customUrl, let u = URL(string: uStr),
             let host = u.host?.lowercased(), host == "muse.ai" || host.hasSuffix(".muse.ai") {
            entry.webView.load(URLRequest(url: u))
            try? await Task.sleep(nanoseconds: 850_000_000)
          }
        }
        let viewRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadSectionViewJs)) as? String ?? "{}"
        let viewObj = (try? JSONSerialization.jsonObject(with: Data(viewRaw.utf8)) as? [String: Any]) ?? [:]
        return (true, [
          "accountId": accId,
          "section": section,
          "isDialog": (viewObj["isDialog"] as? Bool) ?? false,
          "title": (viewObj["title"] as? String) ?? "Muse",
          "url": (viewObj["url"] as? String) ?? (entry.webView.url?.absoluteString ?? "https://muse.ai/"),
          "tabs": (viewObj["tabs"] as? [[String: Any]]) ?? [],
          "items": (viewObj["items"] as? [[String: Any]]) ?? [],
          "actions": (viewObj["actions"] as? [[String: Any]]) ?? [],
          "navTabs": (viewObj["navTabs"] as? [[String: Any]]) ?? [],
          "summaryText": (viewObj["summaryText"] as? String) ?? "",
        ], nil)

      case "relay.approvePending":
        guard let accId = params["accountId"] as? String,
              let entry = warmPool[accId] else {
          return (false, nil, "该账号尚未预热")
        }
        let raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayApprovePendingJs)) as? String ?? "{}"
        let obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
        if (obj["approved"] as? Bool) == true {
          accountBotStates[accId] = "working"
          emitSnapshot()
        }
        return (true, obj, nil)

      case "relay.switchBest":
        let currentId = params["currentAccountId"] as? String
        let handoff = (params["handoff"] as? Bool) ?? false
        let candidates = store.accounts.filter { $0.authState != "logged_out" && (!handoff || $0.id != currentId) }
        let ranked = candidates.sorted { (a: MuseAccountRecord, b: MuseAccountRecord) -> Bool in
          let qa = evaluateAccountQuota(a)
          let qb = evaluateAccountQuota(b)
          if qa.depleted != qb.depleted { return !qa.depleted && qb.depleted }
          if qa.tier != qb.tier { return qa.tier < qb.tier }
          return qa.effectiveUsedPercent < qb.effectiveUsedPercent
        }
        guard let best = ranked.first ?? store.accounts.first else {
          return (false, nil, "暂无可用账号")
        }
        if handoff, let srcId = currentId, let srcEntry = warmPool[srcId] {
          let raw = (try? await srcEntry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
          if let obj = try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any],
             let msgs = obj["messages"] as? [[String: Any]], !msgs.isEmpty {
            let tail = msgs.suffix(6).map { m -> String in
              let role = (m["role"] as? String) == "user" ? "用户" : "Muse"
              let txt = String(((m["content"] as? String) ?? "").prefix(600))
              return "[\(role)] \(txt)"
            }.joined(separator: "\n")
            let prompt = "以下是我在上一个账号刚聊到一半的对话背景，请直接衔接继续：\n\n\(tail)\n\n请先确认已理解上下文，准备继续下一步。"
            let destEntry = try await ensureAccountView(best.id, foreground: false)
            _ = try? await destEntry.webView.evaluateJavaScript(MuseScripts.buildInjectComposerJs(text: prompt, autoSubmit: false))
          }
        } else {
          _ = try? await ensureAccountView(best.id, foreground: false)
        }
        return (true, ["accountId": best.id, "alias": best.alias], nil)

      case "relay.getGroup":
        guard let gid = params["groupId"] as? String,
              let g = store.groupChats.first(where: { $0.id == gid && $0.syncToOtherDevices }) else {
          return (false, nil, "群聊不存在")
        }
        let members: [[String: Any]] = g.members.map { ["kind": $0.kind, "id": $0.id, "name": resolveMemberDisplayName($0)] }
        let msgs: [[String: Any]] = g.messages.suffix(80).map { m in
          var item: [String: Any] = [
            "id": m.id,
            "role": m.role,
            "senderName": m.senderName,
            "content": String(m.content.prefix(12_000)),
            "status": m.status,
            "createdAtMs": m.createdAtMs,
          ]
          if let err = m.error { item["error"] = err }
          // 1.13.11: metadata + download reference (never localPath);
          // the phone pulls bodies via relay.mediaChunk (E2E).
          let files = remoteMediaFilesPayload(
            containerKind: "group", containerId: g.id, message: m)
          if !files.isEmpty { item["files"] = files }
          return item
        }
        return (true, [
          "id": g.id,
          "name": g.name,
          "workflowMode": g.workflowMode,
          "members": members,
          "messageCount": g.messages.count,
          "lastPreview": "",
          "messages": msgs,
          "memoryIsolated": g.memoryIsolated,
          "syncToOtherDevices": g.syncToOtherDevices,
        ], nil)

      case "relay.getDirect":
        guard let cid = params["chatId"] as? String,
              let c = store.directChats.first(
                where: { $0.id == cid && $0.syncToOtherDevices }) else {
          return (false, nil, "单聊不存在")
        }
        let directMsgs: [[String: Any]] = c.messages.suffix(80).map { m in
          var item: [String: Any] = [
            "id": m.id,
            "role": m.role,
            "senderName": m.senderName,
            "content": String(m.content.prefix(12_000)),
            "status": m.status,
            "createdAtMs": m.createdAtMs,
          ]
          if let err = m.error { item["error"] = err }
          let files = remoteMediaFilesPayload(
            containerKind: "direct", containerId: c.id, message: m)
          if !files.isEmpty { item["files"] = files }
          return item
        }
        return (true, [
          "id": c.id,
          "name": c.title,
          "memberName": directMemberAlias(c.member),
          "messageCount": c.messages.count,
          "messages": directMsgs,
          "memoryIsolated": c.memoryIsolated,
          "syncToOtherDevices": c.syncToOtherDevices,
        ], nil)

      case "relay.setGroupWorkflow":
        // Phone 协作模式 switch: same store + valid set as the Mac
        // workflow bar (updateGroupWorkflow), maxRelayHops preserved
        // unless explicitly sent. Bound + LAN callers both land here.
        guard let gid = params["groupId"] as? String,
              let idx = store.groupChats.firstIndex(where: { $0.id == gid && $0.syncToOtherDevices }) else {
          return (false, nil, "群聊不存在")
        }
        let rawMode = (params["workflowMode"] as? String) ?? ""
        let validModes = Set(["parallel", "review", "a2a_relay", "commander"])
        guard validModes.contains(rawMode) else {
          return (false, nil, "invalid_params: workflowMode 须为 parallel/commander/review/a2a_relay")
        }
        store.groupChats[idx].workflowMode = rawMode
        if let hops = (params["maxRelayHops"] as? NSNumber)?.intValue {
          store.groupChats[idx].maxRelayHops = max(1, min(3, hops))
        }
        _ = persistAndEmit()
        return (true, [
          "ok": true, "groupId": gid, "workflowMode": rawMode,
          "maxRelayHops": store.groupChats[idx].maxRelayHops,
        ], nil)

      case "relay.sendGroup":
        guard let gid = params["groupId"] as? String else { return (false, nil, "缺少 groupId") }
        var text = ((params["text"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let groupUploadIds = remoteAttachmentUploadIds(params)
        guard !groupUploadIds.invalid else {
          return (false, nil, "invalid_params: attachmentUploadIds 无效（最多 10 个）")
        }
        if text.isEmpty, !groupUploadIds.ids.isEmpty {
          text = "请查看并分析附件内容。"
        }
        guard !text.isEmpty else { return (false, nil, "消息不能为空") }
        guard let groupIdx = store.groupChats.firstIndex(where: { $0.id == gid && $0.syncToOtherDevices }) else {
          return (false, nil, "群聊不存在")
        }
        // 协作模式 may ride along with the send so the dispatch below
        // uses the phone-selected mode even if the switch raced it.
        if let rawMode = params["workflowMode"] as? String,
           Set(["parallel", "review", "a2a_relay", "commander"]).contains(rawMode),
           store.groupChats[groupIdx].workflowMode != rawMode {
          store.groupChats[groupIdx].workflowMode = rawMode
          _ = persistAndEmit()
        }
        // Optional @targets (member display names from the phone);
        // unknown names are ignored, empty result = whole group.
        // mentionAll (@全体成员） explicitly targets every member.
        var targetMembers: [MemberKey]? = nil
        let group = store.groupChats[groupIdx]
        if (params["mentionAll"] as? Bool) == true {
          targetMembers = group.members
        } else if let names = params["targets"] as? [String], !names.isEmpty {
          let resolved = group.members.filter { member in
            names.contains(resolveMemberDisplayName(member))
          }
          if !resolved.isEmpty { targetMembers = resolved }
        }
        var groupAttachments: [GroupChatAttachment] = []
        if !groupUploadIds.ids.isEmpty {
          guard let deviceId = caller.boundDeviceId else {
            return (false, nil, "attachment_bound_only: 附件发送仅限绑定设备加密通道")
          }
          do {
            groupAttachments = try resolveRemoteAttachments(
              deviceId: deviceId, uploadIds: groupUploadIds.ids,
              channel: remoteAttachmentChannel(caller))
          } catch {
            return (false, nil, error.localizedDescription)
          }
        }
        if remoteSelfTestAutoConfirm, gid == "selftest-ui-group" {
          // Emulator acceptance: never dispatch to real members.
          let t = nowMs()
          store.groupChats[groupIdx].messages.append(GroupChatMessage(
            id: UUID().uuidString.lowercased(), role: "user", sender: nil,
            senderName: "我", content: text, createdAtMs: t, status: "done",
            targets: targetMembers ?? group.members, error: nil,
            attachments: groupAttachments.isEmpty ? nil : groupAttachments))
          store.groupChats[groupIdx].messages.append(GroupChatMessage(
            id: UUID().uuidString.lowercased(), role: "assistant",
            sender: group.members.first, senderName: "成员甲（自测）",
            content: "（自测回复）已收到群消息\(groupAttachments.isEmpty ? "" : "与 \(groupAttachments.count) 个附件")，未发送给真实成员。",
            createdAtMs: t + 1, status: "done", targets: [], error: nil))
          _ = persistAndEmit()
        } else {
          _ = try await sendGroupMessage(
            groupId: gid, content: text, targetMembers: targetMembers,
            autoChannels: nil,
            attachments: groupAttachments.isEmpty ? nil : groupAttachments,
            remoteAttachments: !groupAttachments.isEmpty)
        }
        if !groupUploadIds.ids.isEmpty, let deviceId = caller.boundDeviceId {
          markRemoteAttachmentsConsumed(
            deviceId: deviceId, uploadIds: groupUploadIds.ids)
        }
        return (true, [
          "ok": true,
          "workflowMode": store.groupChats[groupIdx].workflowMode,
          "mentionAll": (params["mentionAll"] as? Bool) ?? false,
          "targets": (targetMembers ?? []).map { resolveMemberDisplayName($0) },
          "attachmentCount": groupUploadIds.ids.count,
        ], nil)

      case "relay.setChatIsolation":
        // Phone toggles a synced chat's isolation on the Mac. Turning
        // sync off makes it local-only on the Mac and invisible here.
        guard let gid = params["groupId"] as? String else {
          return (false, nil, "缺少 groupId")
        }
        do {
          let r = try setChatIsolation(
            kind: "group", id: gid,
            sync: params["sync"] as? Bool,
            isolated: params["isolated"] as? Bool,
            deleteRemoteCopy: params["deleteRemoteCopy"] as? Bool)
          return (true, [
            "ok": true, "groupId": gid,
            "syncToOtherDevices": r.sync, "memoryIsolated": r.isolated,
          ], nil)
        } catch {
          return (false, nil, error.localizedDescription)
        }

      case "relay.mobileMirror":
        guard let accId = params["accountId"] as? String,
              store.accounts.contains(where: { $0.id == accId }) else {
          return (false, nil, "账号不存在")
        }
        let action = ((params["action"] as? String) ?? "refresh").lowercased()
        let entry = try await ensureMobileMirrorView(accId)
        let mw = Double(entry.webView.bounds.width)
        let mh = Double(entry.webView.bounds.height)

        switch action {
        case "openspaces":
          if !entry.openedSpacesOnce {
            let clickRes = (try? await entry.webView.evaluateJavaScript(MuseScripts.mobileWebOpenSpacesTabJs)) as? String ?? "{}"
            let obj = (try? JSONSerialization.jsonObject(with: Data(clickRes.utf8)) as? [String: Any]) ?? [:]
            if (obj["ok"] as? Bool) == true {
              entry.openedSpacesOnce = true
              try? await Task.sleep(nanoseconds: 380_000_000)
            } else {
              try? await Task.sleep(nanoseconds: 450_000_000)
              let retryRes = (try? await entry.webView.evaluateJavaScript(MuseScripts.mobileWebOpenSpacesTabJs)) as? String ?? "{}"
              let retryObj = (try? JSONSerialization.jsonObject(with: Data(retryRes.utf8)) as? [String: Any]) ?? [:]
              if (retryObj["ok"] as? Bool) == true {
                entry.openedSpacesOnce = true
                try? await Task.sleep(nanoseconds: 380_000_000)
              }
            }
          }
        case "tap":
          let rx = max(0, min(1, (params["rx"] as? NSNumber)?.doubleValue ?? 0.5))
          let ry = max(0, min(1, (params["ry"] as? NSNumber)?.doubleValue ?? 0.5))
          let vx = rx * mw
          let vy = ry * mh
          let tapRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayTapPointJs(x: vx, y: vy))) as? String ?? "{}"
          let tapObj = (try? JSONSerialization.jsonObject(with: Data(tapRaw.utf8)) as? [String: Any]) ?? [:]
          if (tapObj["ok"] as? Bool) != true {
            dispatchNativeWebViewClick(entry.webView, vx: vx, vy: vy)
          }
          try? await Task.sleep(nanoseconds: 260_000_000)
        case "scroll":
          let rx = max(0, min(1, (params["rx"] as? NSNumber)?.doubleValue ?? 0.5))
          let ry = max(0, min(1, (params["ry"] as? NSNumber)?.doubleValue ?? 0.5))
          let dy = (params["deltaY"] as? NSNumber)?.doubleValue ?? 360
          let vx = rx * mw
          let vy = ry * mh
          let scrRaw = (try? await entry.webView.evaluateJavaScript(MuseScripts.buildRelayScrollSpaceJs(x: vx, y: vy, deltaY: dy))) as? String ?? "{}"
          let scrObj = (try? JSONSerialization.jsonObject(with: Data(scrRaw.utf8)) as? [String: Any]) ?? [:]
          if (scrObj["ok"] as? Bool) != true {
            dispatchNativeWebViewScroll(entry.webView, vx: vx, vy: vy, deltaY: dy)
          }
          try? await Task.sleep(nanoseconds: 220_000_000)
        case "back":
          if entry.webView.canGoBack {
            entry.webView.goBack()
            try? await Task.sleep(nanoseconds: 320_000_000)
          } else {
            _ = try? await entry.webView.evaluateJavaScript(MuseScripts.mobileWebOpenSpacesTabJs)
            try? await Task.sleep(nanoseconds: 320_000_000)
          }
        case "reload":
          entry.openedSpacesOnce = false
          entry.webView.reload()
          try? await Task.sleep(nanoseconds: 900_000_000)
          _ = try? await entry.webView.evaluateJavaScript(MuseScripts.mobileWebOpenSpacesTabJs)
          entry.openedSpacesOnce = true
          try? await Task.sleep(nanoseconds: 400_000_000)
        default:
          break
        }

        let lastHash = (params["lastHash"] as? String) ?? ""
        let snap = await captureMobileMirrorFrame(entry.webView)
        let title = (entry.webView.title ?? "Muse 空间").replacingOccurrences(of: " - Muse", with: "").trimmingCharacters(in: .whitespacesAndNewlines)
        var data: [String: Any] = [
          "accountId": accId,
          "title": title.isEmpty ? "Muse 空间" : title,
          "url": entry.webView.url?.absoluteString ?? "https://muse.ai/",
          "width": Int(mw),
          "height": Int(mh),
        ]
        if let snap {
          data["frameHash"] = snap.hash
          if action == "refresh" && !lastHash.isEmpty && lastHash == snap.hash {
            data["unchanged"] = true
          } else {
            data["snapshotDataUrl"] = snap.dataUrl
          }
        }
        return (true, data, nil)

      case "relay.refreshQuota":
        for acc in store.accounts where warmPool[acc.id] != nil {
          await probeAccountView(acc.id, forceQuota: true)
        }
        return (true, ["ok": true], nil)

      default:
        return (false, nil, "未知 Relay 指令：\(method)")
      }
    } catch {
      return (false, nil, error.localizedDescription)
    }
  }

  // MARK: - Multi-Account Shared Relay Vault & Auto-Handoff

  private func relayVaultStorageKey(_ cfg: RelayVaultConfig) -> String {
    switch cfg.storageMode {
    case "webdav": return "webdav:\(store.settings.webdav.url):\(cfg.webdavSubdir)"
    case "google_drive": return "gdrive:\(cfg.googleDriveFolderId):\(cfg.googleDriveFolderName)"
    default: return "local:\(cfg.localFolderPath)"
    }
  }

  private func markEmergencyDispatched(_ fileName: String) {
    if !dispatchedEmergencyFiles.contains(fileName) {
      dispatchedEmergencyFiles.append(fileName)
      if dispatchedEmergencyFiles.count > 200 {
        dispatchedEmergencyFiles.removeFirst(dispatchedEmergencyFiles.count - 200)
      }
    }
  }

  private func injectTextWithWait(
    accountId: String,
    foreground: Bool,
    text: String,
    autoSubmit: Bool,
    maxWaitMs: Int64 = 12_000
  ) async -> Bool {
    guard let entry = try? await ensureAccountView(accountId, foreground: foreground) else {
      return false
    }
    let deadline = nowMs() + maxWaitMs
    let injectJs = MuseScripts.buildInjectComposerJs(text: text, autoSubmit: autoSubmit)
    while nowMs() <= deadline {
      if store.accounts.first(where: { $0.id == accountId })?.authState == "logged_out" {
        return false
      }
      if entry.ready {
        let raw = (try? await entry.webView.evaluateJavaScript(injectJs)) as? String ?? "{}"
        let ok = ((try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any])?["ok"] as? Bool) ?? false
        if ok { return true }
      }
      try? await Task.sleep(nanoseconds: 400_000_000)
    }
    return false
  }

  private func extractConversationSummaryForAccount(_ accountId: String) async -> String {
    guard let entry = warmPool[accountId] else { return "" }
    var raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.relayReadChatJs)) as? String ?? "{}"
    var obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
    var msgs = (obj["messages"] as? [[String: Any]]) ?? []
    if msgs.isEmpty {
      raw = (try? await entry.webView.evaluateJavaScript(MuseScripts.exportConversationJs)) as? String ?? "{}"
      obj = (try? JSONSerialization.jsonObject(with: Data(raw.utf8)) as? [String: Any]) ?? [:]
      msgs = (obj["messages"] as? [[String: Any]]) ?? []
    }
    guard !msgs.isEmpty else { return "" }
    let recent = msgs.suffix(12)
    var lines: [String] = []
    if let title = obj["title"] as? String, !title.isEmpty {
      lines.append("## \(title)")
    }
    if let url = obj["url"] as? String, !url.isEmpty {
      lines.append("> URL: \(url)")
    }
    lines.append("")
    for m in recent {
      let role = ((m["role"] as? String) ?? "msg").uppercased()
      let content = ((m["content"] as? String) ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
      if content.isEmpty { continue }
      lines.append("**\(role)**: \(String(content.prefix(1200)))")
      lines.append("")
    }
    return lines.joined(separator: "\n")
  }

  private func soulMdForAccount(_ accountId: String) -> String {
    store.settings.relayVault.accountProfiles.first(where: { $0.accountId == accountId })?.soulMd ?? ""
  }

  private func upsertProfileBackupTimestamp(_ accountId: String, ts: Int64) {
    if let idx = store.settings.relayVault.accountProfiles.firstIndex(where: { $0.accountId == accountId }) {
      store.settings.relayVault.accountProfiles[idx].lastBackupAtMs = ts
    } else {
      store.settings.relayVault.accountProfiles.append(
        RelayVaultAccountProfile(accountId: accountId, soulMd: "", lastBackupAtMs: ts)
      )
    }
  }

  private func runRelayVaultBackup(onlyAccountId: String?) async throws -> (count: Int, targetLabel: String, message: String) {
    let cfg = store.settings.relayVault
    let targets: [MuseAccountRecord]
    if let oid = onlyAccountId {
      guard let found = store.accounts.first(where: { $0.id == oid }) else {
        throw AppError("未找到指定账号")
      }
      targets = [found]
    } else {
      targets = store.accounts
    }
    guard !targets.isEmpty else {
      throw AppError("当前还没有可备份的 Muse 账号")
    }
    var lastTarget = ""
    let ts = nowMs()
    for acc in targets {
      let conv = await extractConversationSummaryForAccount(acc.id)
      let docs = RelayVaultService.buildAccountVaultDocuments(
        account: acc,
        soulMd: soulMdForAccount(acc.id),
        skills: store.skills,
        agents: store.externalAgents,
        quickPrompts: store.quickPrompts,
        recentConversationMd: conv
      )
      lastTarget = try await RelayVaultService.writeAccountDocuments(docs, cfg: cfg, webdav: store.settings.webdav)
    }
    for acc in targets {
      upsertProfileBackupTimestamp(acc.id, ts: ts)
    }
    relayVaultStatus.lastBackupAtMs = ts
    let msg = "已将 \(targets.count) 个账号的记忆与任务档案备份至共享库（\(lastTarget)）"
    relayVaultStatus.lastMessage = msg
    notice = msg
    return (targets.count, lastTarget, msg)
  }

  private func runEmergencyHandoff(
    sourceAccountId: String,
    explicitTargetId: String?,
    reason: String
  ) async throws -> (dispatched: Bool, targetAlias: String?, fileName: String?, message: String) {
    guard let source = store.accounts.first(where: { $0.id == sourceAccountId }) else {
      throw AppError("未找到源账号")
    }
    let cfg = store.settings.relayVault
    let validChain = cfg.relayChainAccountIds.filter { cid in store.accounts.contains(where: { $0.id == cid }) }
    let chain = validChain.isEmpty ? store.accounts.map(\.id) : validChain
    let nextAcc: MuseAccountRecord? = {
      if let tid = explicitTargetId,
         let found = store.accounts.first(where: { $0.id == tid && $0.id != source.id && $0.authState != "logged_out" }) {
        return found
      }
      return RelayVaultService.pickNextRelayAccount(
        chainIds: chain,
        sourceAccountId: source.id,
        accounts: store.accounts,
        thresholdRemainingPct: cfg.relayThresholdRemainingPct
      )
    }()

    let conv = await extractConversationSummaryForAccount(source.id)
    let skillsSummary = store.skills.filter { $0.enabled }.prefix(12).map { "- \($0.name): \($0.description)" }.joined(separator: "\n")
    let ts = nowMs()
    let shortId = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(8)).lowercased()
    let slug = RelayVaultService.sanitizeVaultSlug(alias: source.alias, accountId: source.id)
    let fileName = "handoff-\(ts)-\(slug)-\(shortId).md"
    let md = RelayVaultService.buildEmergencyHandoffMarkdown(
      taskId: shortId,
      sourceAccountId: source.id,
      sourceAccountAlias: source.alias,
      targetAccountId: nextAcc?.id,
      reason: reason,
      soulMd: soulMdForAccount(source.id),
      skillsSummary: skillsSummary,
      conversationContext: conv,
      createdAtMs: ts
    )
    try await RelayVaultService.writeEmergencyTask(fileName: fileName, markdown: md, cfg: cfg, webdav: store.settings.webdav)

    guard let target = nextAcc else {
      let msg = "已将「\(source.alias)」的任务接力包写入 emergency-handoff/pending/\(fileName)，暂未找到可用健康接棒账号，待后续扫描自动认领"
      relayVaultStatus.lastMessage = msg
      notice = msg
      return (false, nil, fileName, msg)
    }

    activeAccountId = target.id
    store.lastActiveAccountId = target.id
    activeSection = "accounts"
    _ = try? await ensureAccountView(target.id, foreground: true)
    layoutWebViews()
    let ok = await injectTextWithWait(accountId: target.id, foreground: true, text: md, autoSubmit: true, maxWaitMs: 12_000)
    if ok {
      markEmergencyDispatched(fileName)
      var archiveWarning = ""
      do {
        try await RelayVaultService.archiveEmergencyTask(fileName: fileName, markdown: md, cfg: cfg, webdav: store.settings.webdav)
      } catch {
        archiveWarning = "（归档至 done/ 稍后重试：\(error.localizedDescription)）"
      }
      relayVaultStatus.lastRelayAtMs = ts
      let msg = "已将「\(source.alias)」任务自动接力给「\(target.alias)」\(archiveWarning.isEmpty ? "并归档至 done/" : archiveWarning)"
      relayVaultStatus.lastMessage = msg
      notice = msg
      return (true, target.alias, fileName, msg)
    } else {
      let msg = "已写入紧急接力包 \(fileName) 并切到「\(target.alias)」，页面尚未就绪，下次扫描将继续认领"
      relayVaultStatus.lastMessage = msg
      notice = msg
      return (false, target.alias, fileName, msg)
    }
  }

  private func runEmergencyScan(autoDispatch: Bool) async throws -> (pendingCount: Int, dispatchedCount: Int, message: String) {
    let cfg = store.settings.relayVault
    let ts = nowMs()
    relayVaultLastScanMs = ts
    let tasks = try await RelayVaultService.listPendingEmergencyTasks(cfg: cfg, webdav: store.settings.webdav)
    relayVaultStatus.lastScanAtMs = ts

    var remaining: [RelayVaultEmergencyTask] = []
    var dispatchedCount = 0
    let validChain = cfg.relayChainAccountIds.filter { cid in store.accounts.contains(where: { $0.id == cid }) }
    let chain = validChain.isEmpty ? store.accounts.map(\.id) : validChain

    for item in tasks {
      if dispatchedEmergencyFiles.contains(item.meta.fileName) {
        if (try? await RelayVaultService.archiveEmergencyTask(fileName: item.meta.fileName, markdown: item.rawMarkdown, cfg: cfg, webdav: store.settings.webdav)) == nil {
          remaining.append(item.meta)
        }
        continue
      }
      guard autoDispatch else {
        remaining.append(item.meta)
        continue
      }
      let excludeSet: Set<String> = item.meta.sourceAccountId.isEmpty ? [] : [item.meta.sourceAccountId]
      let target: MuseAccountRecord? = {
        if let tid = item.meta.targetAccountId,
           let explicit = store.accounts.first(where: { $0.id == tid && $0.authState != "logged_out" }) {
          if let rem = RelayVaultService.remainingQuotaPercent(explicit), rem <= cfg.relayThresholdRemainingPct {
            return RelayVaultService.pickNextRelayAccount(
              chainIds: chain,
              sourceAccountId: explicit.id,
              excludingIds: excludeSet,
              accounts: store.accounts,
              thresholdRemainingPct: cfg.relayThresholdRemainingPct
            )
          }
          return explicit
        }
        return RelayVaultService.pickNextRelayAccount(
          chainIds: chain,
          sourceAccountId: item.meta.sourceAccountId.isEmpty ? nil : item.meta.sourceAccountId,
          excludingIds: excludeSet,
          accounts: store.accounts,
          thresholdRemainingPct: cfg.relayThresholdRemainingPct
        )
      }()
      guard let dest = target else {
        remaining.append(item.meta)
        continue
      }
      let isFg = dest.id == activeAccountId
      let ok = await injectTextWithWait(accountId: dest.id, foreground: isFg, text: item.rawMarkdown, autoSubmit: true, maxWaitMs: 12_000)
      if ok {
        markEmergencyDispatched(item.meta.fileName)
        do {
          try await RelayVaultService.archiveEmergencyTask(fileName: item.meta.fileName, markdown: item.rawMarkdown, cfg: cfg, webdav: store.settings.webdav)
        } catch {
          remaining.append(item.meta)
        }
        dispatchedCount += 1
        relayVaultStatus.lastRelayAtMs = nowMs()
      } else {
        remaining.append(item.meta)
      }
    }

    relayVaultStatus.pendingTasks = remaining
    relayVaultStatus.pendingEmergencyCount = remaining.count
    let msg: String
    if dispatchedCount > 0 {
      msg = "扫描紧急文件夹完成：已自动认领并接力 \(dispatchedCount) 个任务，剩余 \(remaining.count) 个待处理"
    } else if remaining.isEmpty {
      msg = "扫描紧急文件夹完成：当前无待接力任务"
    } else {
      msg = "发现 \(remaining.count) 个待接力任务"
    }
    relayVaultStatus.lastMessage = msg
    notice = msg
    return (remaining.count, dispatchedCount, msg)
  }

  private func maybeAutoRelayForAccount(_ acc: MuseAccountRecord) async {
    let cfg = store.settings.relayVault
    if let rem = RelayVaultService.remainingQuotaPercent(acc), rem > cfg.relayThresholdRemainingPct + 5 {
      relayVaultLatchedAccounts.remove(acc.id)
    }
    guard cfg.enabled, cfg.autoRelayEnabled, !relayVaultInFlight else { return }
    guard !relayVaultLatchedAccounts.contains(acc.id) else { return }
    let now = nowMs()
    guard RelayVaultService.shouldTriggerAutoRelay(
      account: acc,
      chainIds: cfg.relayChainAccountIds,
      thresholdRemainingPct: cfg.relayThresholdRemainingPct,
      lastTriggeredAtMs: relayVaultCooldowns[acc.id],
      now: now
    ) else { return }
    relayVaultCooldowns[acc.id] = now
    relayVaultLatchedAccounts.insert(acc.id)
    relayVaultInFlight = true
    defer { relayVaultInFlight = false }
    let rem = RelayVaultService.remainingQuotaPercent(acc) ?? 0
    do {
      _ = try await runEmergencyHandoff(
        sourceAccountId: acc.id,
        explicitTargetId: nil,
        reason: "自动限额监测：剩余额度 \(rem)% ≤ 阈值 \(cfg.relayThresholdRemainingPct)%"
      )
    } catch {
      relayVaultLatchedAccounts.remove(acc.id)
    }
    _ = persistAndEmit()
  }

  private func tickRelayVaultAutomation() async {
    let cfg = store.settings.relayVault
    guard cfg.enabled, !relayVaultInFlight else { return }
    relayVaultInFlight = true
    defer { relayVaultInFlight = false }

    // 1. Daily scheduled backup
    if cfg.dailyBackupEnabled {
      let today = RelayVaultService.localDateString()
      let hour = Calendar.current.component(.hour, from: Date())
      let beforeKey = relayVaultStorageKey(cfg)
      if cfg.lastDailyBackupDate != today && hour >= cfg.dailyBackupHour {
        if (try? await runRelayVaultBackup(onlyAccountId: nil)) != nil {
          if relayVaultStorageKey(store.settings.relayVault) == beforeKey {
            store.settings.relayVault.lastDailyBackupDate = today
          }
          _ = persistAndEmit()
        }
      }
    }

    // 2. Periodic emergency-handoff/pending/ scan
    let intervalMs = Int64(max(5, cfg.emergencyScanIntervalMins)) * 60 * 1000
    let now = nowMs()
    if cfg.autoRelayEnabled && (now - relayVaultLastScanMs >= intervalMs) {
      relayVaultLastScanMs = now
      _ = try? await runEmergencyScan(autoDispatch: true)
      _ = persistAndEmit()
    }
  }
}
