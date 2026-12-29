import AppKit
import CryptoKit
import Foundation

private let GITHUB_LATEST_RELEASE_URL = "https://api.github.com/repos/zgyi9023/musemux/releases/latest"
private let GITHUB_LATEST_PAGE_URL = "https://github.com/zgyi9023/musemux/releases/latest"

func cleanVersionString(_ raw: String) -> String {
  var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
  if s.hasPrefix("v") || s.hasPrefix("V") { s.removeFirst() }
  return s
}

func compareSemver(_ a: String, _ b: String) -> Int {
  let pa = cleanVersionString(a).split(separator: "-").first.map(String.init) ?? "0"
  let pb = cleanVersionString(b).split(separator: "-").first.map(String.init) ?? "0"
  let ca = pa.split(separator: ".").map { Int($0) ?? 0 }
  let cb = pb.split(separator: ".").map { Int($0) ?? 0 }
  let n = max(ca.count, cb.count)
  for i in 0..<n {
    let va = i < ca.count ? ca[i] : 0
    let vb = i < cb.count ? cb[i] : 0
    if va != vb { return va < vb ? -1 : 1 }
  }
  return 0
}

private final class TrustedMacUpdaterRedirectDelegate: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) {
    guard let nextUrl = request.url, isTrustedMacUpdaterHop(nextUrl) else {
      completionHandler(nil)
      return
    }
    completionHandler(request)
  }
}

private func isTrustedMacUpdaterHop(_ url: URL) -> Bool {
  guard url.scheme?.lowercased() == "https", let host = url.host?.lowercased() else { return false }
  if host == "api.github.com" {
    return url.path.hasPrefix("/repos/zgyi9023/musemux/")
  }
  if host == "github.com" {
    return url.path.hasPrefix("/zgyi9023/musemux/releases/download/")
  }
  return host == "objects.githubusercontent.com"
    || host == "release-assets.githubusercontent.com"
}

private func makeUpdaterSession(timeout: TimeInterval) -> URLSession {
  let cfg = URLSessionConfiguration.ephemeral
  cfg.timeoutIntervalForRequest = timeout
  cfg.timeoutIntervalForResource = max(timeout, 180)
  cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
  cfg.urlCache = nil
  return URLSession(configuration: cfg, delegate: TrustedMacUpdaterRedirectDelegate(), delegateQueue: nil)
}

private func curlFetchData(url: String, headers: [String: String], timeoutSec: Int = 20) throws -> Data {
  guard let parsed = URL(string: url), isTrustedMacUpdaterHop(parsed) else {
    throw AppError("更新请求地址不在受信任白名单内")
  }
  let proc = Process()
  proc.executableURL = URL(fileURLWithPath: "/usr/bin/curl")
  var args = ["-fsS", "--proto", "=https", "--proto-redir", "=https", "--max-redirs", "0", "--http1.1", "--retry", "2", "--retry-delay", "1", "--connect-timeout", "\(timeoutSec)", "--max-time", "\(timeoutSec + 15)"]
  for (k, v) in headers {
    args.append("-H")
    args.append("\(k): \(v)")
  }
  args.append("--")
  args.append(url)
  proc.arguments = args
  let outPipe = Pipe()
  let errPipe = Pipe()
  proc.standardOutput = outPipe
  proc.standardError = errPipe
  try proc.run()
  let data = outPipe.fileHandleForReading.readDataToEndOfFile()
  let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
  proc.waitUntilExit()
  guard proc.terminationStatus == 0 else {
    let errTxt = String(data: errData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    throw AppError(errTxt.isEmpty ? "curl 请求失败（退出码 \(proc.terminationStatus)）" : errTxt)
  }
  return data
}

/// rate_limited (403/429 from the unauthenticated GitHub API,
/// 60 req/h per IP — shared proxy exits exhaust it fast) vs other.
func classifyUpdateHttpError(_ code: Int) -> String {
  (code == 403 || code == 429) ? "rate_limited" : "http"
}

/// Parse the tag out of a releases/latest 302 Location. Strict:
/// only this repo's tag pages count, anything else is rejected.
func parseLatestReleaseTag(_ location: String?) -> String? {
  guard let loc = location?.trimmingCharacters(in: .whitespacesAndNewlines),
        !loc.isEmpty else { return nil }
  let pattern =
    #"^(?:https://github\.com)?/zgyi9023/musemux/releases/tag/(v\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?)/?$"#
  guard let re = try? NSRegularExpression(pattern: pattern),
        let m = re.firstMatch(
          in: loc, range: NSRange(loc.startIndex..., in: loc)),
        m.numberOfRanges > 1,
        let r = Range(m.range(at: 1), in: loc) else { return nil }
  return String(loc[r])
}

/// Build update state from a fallback tag using the fixed release
/// asset naming (MuseMux-<ver>-macos-arm64.zip + .sha256). No
/// digest is known here, so download must fetch the .sha256 file
/// and abort if it is missing — never install unverified.
func updateStateFromFallbackTag(
  _ tag: String, currentVersion: String, checkedAtMs: Int64?
) -> UpdateState {
  var state = UpdateState.initial(currentVersion: currentVersion)
  state.checkedAtMs = checkedAtMs
  let latest = cleanVersionString(tag)
  let assetName = "MuseMux-\(latest)-macos-arm64.zip"
  let hasUpdate = compareSemver(currentVersion, latest) < 0
  state.latestVersion = latest
  state.hasUpdate = hasUpdate
  state.releaseTitle = "MuseMux \(tag)"
  state.releaseNotes =
    "经备用通道确认版本（GitHub 接口限流或不可达），更新说明见 Release 页面。"
  state.releaseUrl = "https://github.com/zgyi9023/musemux/releases/tag/\(tag)"
  state.downloadUrl =
    "https://github.com/zgyi9023/musemux/releases/download/\(tag)/\(assetName)"
  state.assetName = assetName
  state.assetSize = nil
  state.assetSha256 = nil
  state.status = hasUpdate ? "available" : "up_to_date"
  state.message = updateCheckMessage(
    currentVersion: currentVersion, latestVersion: latest) + "（经备用通道确认）"
  return state
}

/// Pure mock-testable core of the degradation: given the API
/// failure and the redirect Location, resolve fallback state.
func fallbackStateAfterApiFailure(
  location: String?, currentVersion: String, checkedAtMs: Int64?
) -> UpdateState? {
  guard let tag = parseLatestReleaseTag(location) else { return nil }
  return updateStateFromFallbackTag(
    tag, currentVersion: currentVersion, checkedAtMs: checkedAtMs)
}

/// Fetch releases/latest without following the redirect and read
/// the tag from its Location. This page is not API-rate-limited.
/// The trusted-hop delegate blocks the tag-page hop, so the task
/// completes with the 302 response itself.
private func fetchLatestTagViaRedirect(currentVersion: String) async throws -> String {
  guard let url = URL(string: GITHUB_LATEST_PAGE_URL) else {
    throw AppError("备用通道地址无效")
  }
  var req = URLRequest(url: url, timeoutInterval: 15)
  req.setValue("text/html", forHTTPHeaderField: "Accept")
  req.setValue("MuseMux/\(currentVersion)", forHTTPHeaderField: "User-Agent")
  let session = makeUpdaterSession(timeout: 15)
  defer { session.invalidateAndCancel() }
  do {
    let (_, resp) = try await session.data(for: req)
    if let http = resp as? HTTPURLResponse,
       (300..<400).contains(http.statusCode),
       let tag = parseLatestReleaseTag(
         http.value(forHTTPHeaderField: "Location")) {
      return tag
    }
    if let final = resp.url?.absoluteString,
       let tag = parseLatestReleaseTag(final) {
      return tag
    }
    throw AppError(
      "备用通道未返回版本重定向（HTTP \((resp as? HTTPURLResponse)?.statusCode ?? 0)）")
  } catch let e as AppError {
    throw e
  } catch {
    // URLSession may surface the blocked redirect as an error on
    // some systems; the curl header probe below is the backstop.
    return try await Task.detached(priority: .utility) {
      try curlFetchRedirectTag(currentVersion: currentVersion)
    }.value
  }
}

private func curlFetchRedirectTag(currentVersion: String) throws -> String {
  let proc = Process()
  proc.executableURL = URL(fileURLWithPath: "/usr/bin/curl")
  proc.arguments = [
    "-sS", "-D", "-", "-o", "/dev/null",
    "--proto", "=https", "--proto-redir", "=https", "--max-redirs", "0",
    "--http1.1", "--connect-timeout", "15", "--max-time", "30",
    "-A", "MuseMux/\(currentVersion)", "--", GITHUB_LATEST_PAGE_URL,
  ]
  let outPipe = Pipe()
  let errPipe = Pipe()
  proc.standardOutput = outPipe
  proc.standardError = errPipe
  try proc.run()
  let data = outPipe.fileHandleForReading.readDataToEndOfFile()
  _ = errPipe.fileHandleForReading.readDataToEndOfFile()
  proc.waitUntilExit()
  let headers = String(data: data, encoding: .utf8) ?? ""
  for line in headers.split(whereSeparator: \.isNewline) {
    let parts = line.split(separator: ":", maxSplits: 1)
    if parts.count == 2,
       parts[0].trimmingCharacters(in: .whitespaces).lowercased() == "location",
       let tag = parseLatestReleaseTag(
         String(parts[1]).trimmingCharacters(in: .whitespaces)) {
      return tag
    }
  }
  throw AppError("备用通道未返回版本重定向（curl 退出码 \(proc.terminationStatus)）")
}

func fetchLatestGithubRelease(currentVersion: String) async -> UpdateState {
  var state = UpdateState.initial(currentVersion: currentVersion)
  state.checkedAtMs = nowMs()

  guard let url = URL(string: GITHUB_LATEST_RELEASE_URL) else {
    state.status = "error"
    state.message = "更新地址无效"
    return state
  }

  var req = URLRequest(url: url, timeoutInterval: 15)
  req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
  req.setValue("MuseMux/\(currentVersion)", forHTTPHeaderField: "User-Agent")

  var releaseData: Data?
  var lastErrMsg: String?
  var apiErrorKind = "network"
  var apiRateLimited = false

  let session = makeUpdaterSession(timeout: 15)
  defer { session.invalidateAndCancel() }
  for attempt in 1...2 {
    do {
      let (data, resp) = try await session.data(for: req)
      let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
      if (200..<300).contains(code) {
        releaseData = data
        break
      }
      apiErrorKind = classifyUpdateHttpError(code)
      apiRateLimited = apiErrorKind == "rate_limited"
      lastErrMsg = code == 404 ? "仓库暂未发布任何 Release" : "检查更新失败（HTTP \(code)）"
      // Rate limit / 404 will not heal on an immediate retry; go
      // straight to the redirect fallback (not rate-limited).
      if code == 404 || apiRateLimited { break }
    } catch {
      apiErrorKind = "network"
      lastErrMsg = error.localizedDescription
    }
    if attempt < 2 {
      try? await Task.sleep(nanoseconds: 500_000_000)
    }
  }

  if releaseData == nil && !apiRateLimited {
    do {
      releaseData = try await Task.detached(priority: .utility) {
        try curlFetchData(
          url: GITHUB_LATEST_RELEASE_URL,
          headers: [
            "Accept": "application/vnd.github+json",
            "User-Agent": "MuseMux/\(currentVersion)",
          ],
          timeoutSec: 15
        )
      }.value
    } catch {
      if lastErrMsg == nil { lastErrMsg = error.localizedDescription }
    }
  }

  if let data = releaseData {
    let parsed = updateStateFromReleaseData(
      data, currentVersion: currentVersion, checkedAtMs: state.checkedAtMs)
    if parsed.status != "error" { return parsed }
    // Unparseable API payload also degrades to the redirect.
    apiErrorKind = "http"
    lastErrMsg = parsed.message ?? lastErrMsg
  }

  // 1.13.12 degradation: ANY API failure (403 rate limit on shared
  // proxy exits, other HTTP, network, parse) falls back to the
  // releases/latest 302 redirect, which is not rate-limited.
  do {
    let tag = try await fetchLatestTagViaRedirect(currentVersion: currentVersion)
    return updateStateFromFallbackTag(
      tag, currentVersion: currentVersion, checkedAtMs: state.checkedAtMs)
  } catch {
    state.status = "error"
    let fbMsg = error.localizedDescription
    switch apiErrorKind {
    case "rate_limited":
      state.message =
        "检查更新失败：GitHub 接口限流，备用通道也未成功（\(fbMsg)）。请稍后重试，自动检查下次启动会再试"
    case "http":
      state.message =
        "检查更新失败：\(lastErrMsg ?? "未知错误")；备用通道也未成功（\(fbMsg)）。请稍后重试"
    default:
      state.message =
        "检查更新失败：网络错误（\(lastErrMsg ?? "未知错误")），备用通道也未成功（\(fbMsg)）。请检查网络后重试"
    }
    return state
  }

}

/// Accurate three-state wording: newer / equal / local ahead of the
/// public release (never suggest a downgrade).
func updateCheckMessage(currentVersion: String, latestVersion: String) -> String {
  let cmp = compareSemver(currentVersion, latestVersion)
  if cmp < 0 { return "发现新版本 v\(latestVersion)（当前 v\(currentVersion)）" }
  if cmp > 0 {
    return "当前 v\(currentVersion) 高于公开最新 v\(latestVersion)，已是最新，不会降级"
  }
  return "当前已是最新版本（v\(currentVersion)）"
}

/// Recompute hasUpdate/message for a cached result against the
/// running version (the app may have been upgraded since caching).
func refreshedUpdateState(_ cached: UpdateState, currentVersion: String) -> UpdateState {
  var state = cached
  state.currentVersion = currentVersion
  guard let latest = cached.latestVersion, cached.status != "error" else {
    return state
  }
  let hasUpdate = compareSemver(currentVersion, latest) < 0
  state.hasUpdate = hasUpdate
  if state.status != "downloading" && state.status != "downloaded" {
    state.status = hasUpdate ? "available" : "up_to_date"
    state.message = updateCheckMessage(
      currentVersion: currentVersion, latestVersion: latest)
  }
  return state
}

/// Pure Release-JSON -> UpdateState mapping (mock-testable).
func updateStateFromReleaseData(
  _ data: Data, currentVersion: String, checkedAtMs: Int64?
) -> UpdateState {
  var state = UpdateState.initial(currentVersion: currentVersion)
  state.checkedAtMs = checkedAtMs
  do {
    guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any],
          let tagName = obj["tag_name"] as? String else {
      state.status = "error"
      state.message = "无法解析 Release 数据"
      return state
    }

    let latest = cleanVersionString(tagName)
    let releaseTitle = (obj["name"] as? String) ?? tagName
    let releaseNotes = (obj["body"] as? String) ?? ""
    let releaseUrl = (obj["html_url"] as? String) ?? "https://github.com/zgyi9023/musemux/releases"
    let publishedAt = obj["published_at"] as? String

    var downloadUrl: String? = nil
    var assetName: String? = nil
    var assetSize: Int64? = nil
    var assetSha256: String? = nil

    if let assets = obj["assets"] as? [[String: Any]] {
      // Prefer the macOS arm64 .zip asset for manual replacement
      let zipAsset = assets.first(where: {
        let n = (($0["name"] as? String) ?? "").lowercased()
        return n.hasSuffix(".zip") && (n.contains("arm64") || n.contains("macos"))
      }) ?? assets.first(where: {
        (($0["name"] as? String) ?? "").lowercased().hasSuffix(".zip")
      })

      let chosen = zipAsset ?? assets.first(where: {
        (($0["name"] as? String) ?? "").lowercased().hasSuffix(".dmg")
      })

      if let c = chosen {
        downloadUrl = c["browser_download_url"] as? String
        assetName = c["name"] as? String
        if let sz = c["size"] as? Int64 { assetSize = sz }
        else if let sz = c["size"] as? Int { assetSize = Int64(sz) }
        assetSha256 = parseGithubSha256Digest(c["digest"] as? String)
      }
    }

    let cmp = compareSemver(currentVersion, latest)
    let hasUpdate = cmp < 0
    state.latestVersion = latest
    state.hasUpdate = hasUpdate
    state.releaseTitle = releaseTitle
    state.releaseNotes = releaseNotes
    state.releaseUrl = releaseUrl
    state.downloadUrl = downloadUrl
    state.assetName = assetName
    state.assetSize = assetSize
    state.assetSha256 = assetSha256
    state.publishedAt = publishedAt
    state.status = hasUpdate ? "available" : "up_to_date"
    state.message = updateCheckMessage(
      currentVersion: currentVersion, latestVersion: latest)
    return state
  } catch {
    state.status = "error"
    state.message = "解析更新信息失败：\(error.localizedDescription)"
    return state
  }
}

/// Auto-check cache (6h since 1.13.12): last successful result +
/// which version already got a system notification, so auto checks
/// hit GitHub at most once per 6h and never re-notify the same
/// version. The last failure is kept separately so the settings
/// card shows the reason durably across restarts; it never
/// refreshes the success timestamp, so failures retry next launch.
/// Plain JSON in the app data dir (no secrets).
struct UpdateCheckCache: Codable {
  var state: UpdateState
  var notifiedVersion: String?
  var lastError: UpdateState? = nil
}

enum UpdateCheckCacheStore {
  static func fileUrl(userDataDir: URL) -> URL {
    userDataDir.appendingPathComponent("update-check-cache.json")
  }
  static func load(userDataDir: URL) -> UpdateCheckCache? {
    guard let data = try? Data(contentsOf: fileUrl(userDataDir: userDataDir))
    else { return nil }
    return try? JSONDecoder().decode(UpdateCheckCache.self, from: data)
  }
  static func save(_ cache: UpdateCheckCache, userDataDir: URL) {
    let enc = JSONEncoder()
    enc.outputFormatting = [.prettyPrinted, .sortedKeys]
    guard let data = try? enc.encode(cache) else { return }
    try? FileManager.default.createDirectory(
      at: userDataDir, withIntermediateDirectories: true)
    try? data.write(to: fileUrl(userDataDir: userDataDir), options: .atomic)
  }
  /// Auto checks are due at most once per 6h. An error-only cache
  /// is never fresh: the next launch retries.
  static func isFresh(_ cache: UpdateCheckCache?, nowMs: Int64) -> Bool {
    guard let cache, cache.state.status != "error",
          let checked = cache.state.checkedAtMs else { return false }
    let age = nowMs - checked
    return age >= 0 && age < 6 * 60 * 60 * 1000
  }
}

private func downloadViaURLSession(
  url: URL,
  zipFile: URL,
  expectedSize: Int64?,
  currentVersion: String,
  onProgress: @escaping @Sendable (String, Double, String) -> Void
) async throws -> Int64 {
  let session = makeUpdaterSession(timeout: 45)
  defer { session.invalidateAndCancel() }
  var req = URLRequest(url: url, timeoutInterval: 180)
  req.setValue("MuseMux/\(currentVersion)", forHTTPHeaderField: "User-Agent")

  let (bytes, resp) = try await session.bytes(for: req)
  let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
  guard (200..<300).contains(code) else {
    throw AppError("下载更新包失败（HTTP \(code)）")
  }

  let totalBytes = max(expectedSize ?? 0, resp.expectedContentLength)
  try? FileManager.default.removeItem(at: zipFile)
  FileManager.default.createFile(atPath: zipFile.path, contents: nil)
  let fh = try FileHandle(forWritingTo: zipFile)
  var received: Int64 = 0
  var chunk = Data()
  chunk.reserveCapacity(65536)
  var lastEmitMs = nowMs()

  do {
    for try await byte in bytes {
      chunk.append(byte)
      if chunk.count >= 65536 {
        try fh.write(contentsOf: chunk)
        received += Int64(chunk.count)
        chunk.removeAll(keepingCapacity: true)
        let now = nowMs()
        if now - lastEmitMs > 180 {
          lastEmitMs = now
          let frac = totalBytes > 0 ? min(0.82, Double(received) / Double(totalBytes) * 0.82) : 0.4
          let mb = String(format: "%.1f MB", Double(received) / 1_048_576.0)
          onProgress("downloading", frac, "正在下载更新包（\(mb)）…")
        }
      }
    }
    if !chunk.isEmpty {
      try fh.write(contentsOf: chunk)
      received += Int64(chunk.count)
    }
    try fh.close()
  } catch {
    try? fh.close()
    throw error
  }
  return received
}

private func downloadViaCurlFallback(
  downloadUrl: String,
  zipFile: URL,
  expectedSize: Int64?,
  currentVersion: String,
  onProgress: @escaping @Sendable (String, Double, String) -> Void
) async throws -> Int64 {
  guard let parsed = URL(string: downloadUrl), isTrustedMacReleaseUrl(parsed) else {
    throw AppError("更新下载地址不在官方受信任白名单内")
  }
  try? FileManager.default.removeItem(at: zipFile)
  let totalBytes = expectedSize ?? 0
  return try await Task.detached(priority: .userInitiated) {
    let proc = Process()
    proc.executableURL = URL(fileURLWithPath: "/usr/bin/curl")
    proc.arguments = [
      "-fL",
      "--proto", "=https",
      "--proto-redir", "=https",
      "--max-redirs", "5",
      "--http1.1",
      "--retry", "3",
      "--retry-delay", "1",
      "--connect-timeout", "20",
      "--max-time", "240",
      "-A", "MuseMux/\(currentVersion)",
      "-o", zipFile.path,
      "--",
      downloadUrl,
    ]
    let errPipe = Pipe()
    proc.standardOutput = FileHandle.nullDevice
    proc.standardError = errPipe
    try proc.run()

    while proc.isRunning {
      try? await Task.sleep(nanoseconds: 220_000_000)
      if let attrs = try? FileManager.default.attributesOfItem(atPath: zipFile.path),
         let sz = (attrs[.size] as? NSNumber)?.int64Value, sz > 0 {
        let frac = totalBytes > 0 ? min(0.82, Double(sz) / Double(totalBytes) * 0.82) : 0.45
        let mb = String(format: "%.1f MB", Double(sz) / 1_048_576.0)
        onProgress("downloading", frac, "正在通过兼容通道下载更新包（\(mb)）…")
      }
    }
    proc.waitUntilExit()
    let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
    guard proc.terminationStatus == 0 else {
      let errTxt = String(data: errData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
      let lastLine = errTxt.split(whereSeparator: \.isNewline).last.map(String.init) ?? ""
      throw AppError(lastLine.isEmpty ? "兼容通道下载失败（退出码 \(proc.terminationStatus)）" : "兼容通道下载失败：\(lastLine)")
    }
    let attrs = try FileManager.default.attributesOfItem(atPath: zipFile.path)
    return (attrs[.size] as? NSNumber)?.int64Value ?? 0
  }.value
}

private func parseGithubSha256Digest(_ raw: String?) -> String? {
  guard let s = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(), !s.isEmpty else { return nil }
  let hex = s.hasPrefix("sha256:") ? String(s.dropFirst("sha256:".count)) : s
  let hexSet = CharacterSet(charactersIn: "0123456789abcdef")
  guard hex.count == 64 && hex.unicodeScalars.allSatisfy({ hexSet.contains($0) }) else { return nil }
  return hex
}

private func isTrustedMacReleaseUrl(_ url: URL) -> Bool {
  guard url.scheme?.lowercased() == "https", let host = url.host?.lowercased() else { return false }
  if host == "github.com" {
    return url.path.hasPrefix("/zgyi9023/musemux/releases/download/")
  }
  return host == "objects.githubusercontent.com"
    || host == "release-assets.githubusercontent.com"
}

/// Throws when the release ships no .sha256 asset: since 1.13.12
/// a missing checksum aborts the download (never install
/// unverified), matching the Android installer.
private func fetchExpectedZipSha256(downloadUrl: String, currentVersion: String) async throws -> String? {
  guard let shaUrl = URL(string: "\(downloadUrl).sha256"), isTrustedMacReleaseUrl(shaUrl) else {
    throw AppError("SHA-256 校验文件地址无效")
  }
  var req = URLRequest(url: shaUrl)
  req.timeoutInterval = 20
  req.setValue("MuseMux/\(currentVersion)", forHTTPHeaderField: "User-Agent")
  let session = makeUpdaterSession(timeout: 20)
  defer { session.finishTasksAndInvalidate() }
  let (data, resp) = try await session.data(for: req)
  let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
  if code == 404 {
    throw AppError("该版本未提供 SHA-256 校验文件，已中止下载（无校验不安装），请前往 GitHub 手动下载并核对")
  }
  guard code == 200 else {
    throw AppError("获取 .sha256 校验文件失败（HTTP \(code)），已中止下载，请稍后重试或前往 GitHub 手动下载")
  }
  let text = String(data: data, encoding: .utf8) ?? ""
  let first = text.split(whereSeparator: { $0.isWhitespace }).first.map { String($0).lowercased() } ?? ""
  let hexSet = CharacterSet(charactersIn: "0123456789abcdef")
  guard first.count == 64 && first.unicodeScalars.allSatisfy({ hexSet.contains($0) }) else {
    throw AppError("官方 .sha256 校验文件格式无效，已中止下载")
  }
  return first
}

/// Download the release asset into ~/Downloads and verify SHA-256
/// (asset digest or .sha256 file; missing checksum aborts).
/// Deliberately NO self-replacement: the user unzips and replaces
/// the app manually after confirming. A checksum mismatch deletes
/// the file and throws.
func downloadUpdateAsset(
  downloadUrl: String,
  assetName: String?,
  expectedSize: Int64?,
  expectedSha256 expectedSha256Hint: String? = nil,
  currentVersion: String,
  destinationDir: URL,
  onProgress: @escaping @Sendable (String, Double, String) -> Void
) async throws -> (fileUrl: URL, shaVerified: Bool, sha256Hex: String) {
  guard let url = URL(string: downloadUrl), isTrustedMacReleaseUrl(url) else {
    throw AppError("更新下载地址非受信任的 GitHub 官方域名，已拦截")
  }
  let rawName = (assetName?.isEmpty == false ? assetName! : url.lastPathComponent)
  let safeName = rawName.components(separatedBy: CharacterSet(charactersIn: "/\\:"))
    .joined(separator: "-")
  guard safeName.lowercased().hasSuffix(".zip") || safeName.lowercased().hasSuffix(".dmg")
  else {
    throw AppError("当前 Release 的 Mac 资产不是 zip/dmg，请点击「前往 GitHub」手动下载")
  }

  var expectedSha256 = parseGithubSha256Digest(expectedSha256Hint)
  if expectedSha256 == nil {
    onProgress("downloading", 0.03, "正在获取官方 SHA-256 校验指纹…")
    expectedSha256 = try await fetchExpectedZipSha256(
      downloadUrl: downloadUrl, currentVersion: currentVersion)
  }

  let workDir = FileManager.default.temporaryDirectory
    .appendingPathComponent("muse-switcher-update-\(UUID().uuidString.prefix(8))", isDirectory: true)
  try FileManager.default.createDirectory(at: workDir, withIntermediateDirectories: true)
  defer { try? FileManager.default.removeItem(at: workDir) }
  let tempFile = workDir.appendingPathComponent(safeName)

  onProgress("downloading", 0.05, "正在连接 GitHub 下载更新包…")
  var downloadedBytes: Int64 = 0
  var lastDownloadErr: Error?
  for attempt in 1...2 {
    do {
      if attempt > 1 {
        onProgress("downloading", 0.08, "网络连接波动，正在第 \(attempt) 次重试下载…")
      }
      let sz = try await downloadViaURLSession(
        url: url, zipFile: tempFile, expectedSize: expectedSize,
        currentVersion: currentVersion, onProgress: onProgress)
      if sz >= 100_000 { downloadedBytes = sz; break }
      lastDownloadErr = AppError("下载文件不完整（仅 \(sz) 字节）")
    } catch {
      lastDownloadErr = error
      try? await Task.sleep(nanoseconds: 700_000_000)
    }
  }
  if downloadedBytes < 100_000 {
    onProgress("downloading", 0.12, "TLS 直连波动，正在自动切换 HTTP/1.1 兼容通道重试…")
    do {
      let sz = try await downloadViaCurlFallback(
        downloadUrl: downloadUrl, zipFile: tempFile, expectedSize: expectedSize,
        currentVersion: currentVersion, onProgress: onProgress)
      if sz >= 100_000 {
        downloadedBytes = sz
      } else {
        throw AppError("兼容通道下载不完整（仅 \(sz) 字节）")
      }
    } catch {
      let firstMsg = lastDownloadErr?.localizedDescription ?? ""
      let msg = firstMsg.isEmpty
        ? error.localizedDescription
        : "\(firstMsg)（兼容通道：\(error.localizedDescription)）"
      throw AppError(msg)
    }
  }

  onProgress("downloading", 0.9, "正在计算 SHA-256…")
  let data = try Data(contentsOf: tempFile, options: .mappedIfSafe)
  let actualSha256 = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  var shaVerified = false
  guard let expectedSha256 else {
    throw AppError("该版本未提供 SHA-256 校验文件，已中止下载（无校验不安装），请前往 GitHub 手动下载并核对")
  }
  if true {
    guard actualSha256 == expectedSha256 else {
      throw AppError(
        "安装包 SHA-256 校验失败（期望 \(expectedSha256.prefix(12))…，实际 \(actualSha256.prefix(12))…），已删除下载文件并阻止使用，文件可能损坏或被篡改")
    }
    shaVerified = true
    onProgress("downloading", 0.96, "SHA-256 校验通过，正在保存到「下载」文件夹…")
  }

  try FileManager.default.createDirectory(
    at: destinationDir, withIntermediateDirectories: true)
  var dest = destinationDir.appendingPathComponent(safeName)
  if FileManager.default.fileExists(atPath: dest.path) {
    let base = (safeName as NSString).deletingPathExtension
    let ext = (safeName as NSString).pathExtension
    var n = 1
    repeat {
      dest = destinationDir.appendingPathComponent("\(base)-\(n).\(ext)")
      n += 1
    } while FileManager.default.fileExists(atPath: dest.path)
  }
  try FileManager.default.moveItem(at: tempFile, to: dest)
  return (fileUrl: dest, shaVerified: shaVerified, sha256Hex: actualSha256)
}
