import Foundation

// Standalone test: swiftc macos/Sources/Models.swift \
//   macos/Sources/CookieAndCrypto.swift macos/Sources/SyncEngine.swift \
//   macos/Sources/MemoryBackup.swift macos/Sources/ApprovalNotify.swift \
//   macos/Sources/QQBotNotify.swift macos/Sources/Updater.swift \
//   tests/UpdateCheckTest.swift -framework AppKit -framework CryptoKit
// Mock GitHub Release payloads: newer / equal / local-ahead states,
// asset+digest selection, 6h-cache freshness, cached-state refresh,
// 1.13.12 mock-403 redirect fallback parsing + fixed asset naming.

@main struct T {
  static func release(tag: String) -> Data {
    Data("""
    {"tag_name":"\(tag)","name":"MuseMux \(tag)",
     "body":"## 中文\\n- 更新要点示例",
     "html_url":"https://github.com/zgyi9023/musemux/releases/tag/\(tag)",
     "published_at":"2026-12-24T00:00:00Z",
     "assets":[
       {"name":"MuseMux-\(tag)-android.apk","size":1000,
        "browser_download_url":"https://github.com/zgyi9023/musemux/releases/download/\(tag)/MuseMux-\(tag)-android.apk"},
       {"name":"MuseMux-\(tag)-macos-arm64.zip","size":2000,
        "digest":"sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "browser_download_url":"https://github.com/zgyi9023/musemux/releases/download/\(tag)/MuseMux-\(tag)-macos-arm64.zip"}
     ]}
    """.utf8)
  }

  static func main() {
    var failures = 0
    func check(_ name: String, _ cond: Bool) {
      print("\(cond ? "ok" : "FAIL") - \(name)"); if !cond { failures += 1 }
    }

    // Newer public release -> available, mac zip + digest picked
    let newer = updateStateFromReleaseData(
      release(tag: "v1.14.0"), currentVersion: "1.13.2", checkedAtMs: 1000)
    check("newer hasUpdate", newer.hasUpdate && newer.status == "available")
    check("newer message", newer.message?.contains("发现新版本 v1.14.0") == true)
    check("newer picks mac zip", newer.assetName?.hasSuffix("macos-arm64.zip") == true)
    check("newer digest parsed", newer.assetSha256?.count == 64)

    // Equal -> up to date
    let equal = updateStateFromReleaseData(
      release(tag: "v1.13.2"), currentVersion: "1.13.2", checkedAtMs: 1000)
    check("equal up_to_date", !equal.hasUpdate && equal.status == "up_to_date")
    check("equal message", equal.message?.contains("已是最新") == true)

    // Local ahead of public (1.13.2 vs public 1.12.1): accurate
    // wording, never a downgrade prompt
    let ahead = updateStateFromReleaseData(
      release(tag: "v1.12.1"), currentVersion: "1.13.2", checkedAtMs: 1000)
    check("ahead no update", !ahead.hasUpdate && ahead.status == "up_to_date")
    check("ahead message accurate",
          ahead.message?.contains("高于公开最新 v1.12.1") == true
            && ahead.message?.contains("不会降级") == true)

    // Garbage payload -> error, not up-to-date
    let garbage = updateStateFromReleaseData(
      Data("not json".utf8), currentVersion: "1.13.2", checkedAtMs: 1000)
    check("garbage is error", garbage.status == "error" && !garbage.hasUpdate)

    // 6h cache freshness; error-only cache never fresh (retry)
    let cache = UpdateCheckCache(state: newer, notifiedVersion: "1.14.0")
    check("cache fresh within 6h",
          UpdateCheckCacheStore.isFresh(cache, nowMs: 1000 + 5 * 3600 * 1000))
    check("cache stale after 6h",
          !UpdateCheckCacheStore.isFresh(cache, nowMs: 1000 + 7 * 3600 * 1000))
    check("no cache not fresh", !UpdateCheckCacheStore.isFresh(nil, nowMs: 1000))
    let errCache = UpdateCheckCache(state: garbage, notifiedVersion: nil)
    check("error cache not fresh",
          !UpdateCheckCacheStore.isFresh(errCache, nowMs: 1000 + 60 * 1000))

    // Mock 403 degradation: API rate-limited, releases/latest
    // 302 Location resolves to fixed-name Mac asset, no digest
    // (download must fetch .sha256 and abort if missing).
    check("403 classified rate_limited",
          classifyUpdateHttpError(403) == "rate_limited"
            && classifyUpdateHttpError(429) == "rate_limited"
            && classifyUpdateHttpError(500) == "http")
    let fb = fallbackStateAfterApiFailure(
      location: "https://github.com/zgyi9023/musemux/releases/tag/v1.14.0",
      currentVersion: "1.13.2", checkedAtMs: 2000)
    check("fallback newer available",
          fb?.hasUpdate == true && fb?.status == "available")
    check("fallback fixed asset name",
          fb?.assetName == "MuseMux-1.14.0-macos-arm64.zip")
    check("fallback fixed download url",
          fb?.downloadUrl
            == "https://github.com/zgyi9023/musemux/releases/download/v1.14.0/MuseMux-1.14.0-macos-arm64.zip")
    check("fallback has no digest", fb?.assetSha256 == nil)
    check("fallback message marked",
          fb?.message?.contains("备用通道") == true)
    let fbEqual = fallbackStateAfterApiFailure(
      location: "https://github.com/zgyi9023/musemux/releases/tag/v1.13.2",
      currentVersion: "1.13.2", checkedAtMs: 2000)
    check("fallback equal up_to_date",
          fbEqual?.hasUpdate == false && fbEqual?.status == "up_to_date")
    check("foreign redirect rejected",
          parseLatestReleaseTag(
            "https://evil.example/zgyi9023/musemux/releases/tag/v9.9.9") == nil)
    check("other repo redirect rejected",
          parseLatestReleaseTag(
            "https://github.com/other/repo/releases/tag/v9.9.9") == nil)
    check("latest page itself rejected",
          parseLatestReleaseTag(
            "https://github.com/zgyi9023/musemux/releases/latest") == nil)
    check("malformed tag rejected",
          parseLatestReleaseTag(
            "https://github.com/zgyi9023/musemux/releases/tag/not-a-version") == nil)

    // Cached available state refreshed after upgrading past it
    let refreshed = refreshedUpdateState(newer, currentVersion: "1.14.0")
    check("cached refreshed after upgrade",
          !refreshed.hasUpdate && refreshed.status == "up_to_date"
            && refreshed.currentVersion == "1.14.0")
    let stillNewer = refreshedUpdateState(newer, currentVersion: "1.13.2")
    check("cached still available", stillNewer.hasUpdate && stillNewer.status == "available")

    // Cache roundtrip on disk
    let dir = FileManager.default.temporaryDirectory
      .appendingPathComponent("update-cache-test-\(UUID().uuidString)")
    UpdateCheckCacheStore.save(cache, userDataDir: dir)
    let loaded = UpdateCheckCacheStore.load(userDataDir: dir)
    check("cache roundtrip",
          loaded?.state.latestVersion == "1.14.0"
            && loaded?.notifiedVersion == "1.14.0")

    print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
    exit(failures == 0 ? 0 : 1)
  }
}
