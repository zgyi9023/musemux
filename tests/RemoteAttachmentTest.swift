import Foundation

// Remote attachment core tests (pure logic, no I/O; channel-aware limits 1.13.10):
// limits, type allowlist, chunk math and magic-byte sniffing.
// Compile:
//   swiftc -O macos/Sources/Models.swift macos/Sources/CookieAndCrypto.swift \
//     macos/Sources/SyncEngine.swift \
//     macos/Sources/MemoryBackup.swift macos/Sources/ApprovalNotify.swift \
//     macos/Sources/QQBotNotify.swift \
//     tests/RemoteAttachmentTest.swift -o /tmp/remote-attachment-test
//   /tmp/remote-attachment-test

var failures = 0
func check(_ name: String, _ cond: Bool) {
  print("\(cond ? "ok" : "FAIL") - \(name)")
  if !cond { failures += 1 }
}

@main
struct RemoteAttachmentTest {
  static func main() {
    typealias C = RemoteAttachmentCore

    check("limits", C.maxCount == 10
      && C.relayMaxSingleBytes == 50 * 1024 * 1024
      && C.relayMaxTotalBytes == 100 * 1024 * 1024
      && C.chunkBytes == 192 * 1024)
    check("lan limits unlimited",
      C.limits(for: .lan).maxCount == 10
        && C.limits(for: .lan).maxSingleBytes == nil
        && C.limits(for: .lan).maxTotalBytes == nil)
    check("relay limits",
      C.limits(for: .relay).maxCount == 10
        && C.limits(for: .relay).maxSingleBytes == 50 * 1024 * 1024
        && C.limits(for: .relay).maxTotalBytes == 100 * 1024 * 1024)
    check("chunk frame fits relay cap",
      C.chunkBytes * 4 / 3 < 512 * 1024)

    check("png allowed", C.canonicalMime(name: "a.PNG") == "image/png")
    check("pdf allowed", C.canonicalMime(name: "报告.pdf") == "application/pdf")
    check("docx allowed", C.canonicalMime(name: "a.docx") != nil)
    check("exe refused", C.canonicalMime(name: "a.exe") == nil)
    check("sh refused", C.canonicalMime(name: "a.sh") == nil)
    check("dmg refused", C.canonicalMime(name: "a.dmg") == nil)
    check("apk refused", C.canonicalMime(name: "a.apk") == nil)
    check("no ext refused", C.canonicalMime(name: "README") == nil)
    check("double ext uses last", C.canonicalMime(name: "a.png.exe") == nil)

    check("valid declaration",
      C.validateDeclaration(name: "photo.jpg", sizeBytes: 1024) == nil)
    check("empty refused",
      C.validateDeclaration(name: "photo.jpg", sizeBytes: 0) != nil)
    check("empty refused on lan",
      C.validateDeclaration(
        name: "photo.jpg", sizeBytes: 0, channel: .lan) != nil)
    // LAN: oversized declarations pass (no single/total cap).
    check("lan 25MB declaration passes",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: 25 * 1024 * 1024,
        channel: .lan) == nil)
    check("lan huge declaration passes",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: 3 * 1024 * 1024 * 1024,
        existingTotalBytes: 5 * 1024 * 1024 * 1024,
        channel: .lan) == nil)
    check("lan type allowlist still applies",
      C.validateDeclaration(
        name: "evil.exe", sizeBytes: 25 * 1024 * 1024,
        channel: .lan) != nil)
    // Relay: 50MB single / 100MB total boundaries.
    check("relay 50MB exactly passes",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: C.relayMaxSingleBytes,
        channel: .relay) == nil)
    check("relay single over limit refused",
      C.validateDeclaration(
        name: "photo.jpg", sizeBytes: C.relayMaxSingleBytes + 1,
        channel: .relay) != nil)
    check("relay total exactly 100MB passes",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: 50 * 1024 * 1024,
        existingTotalBytes: 50 * 1024 * 1024,
        channel: .relay) == nil)
    check("relay total over limit refused",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: 50 * 1024 * 1024,
        existingTotalBytes: 50 * 1024 * 1024 + 1,
        channel: .relay) != nil)
    check("relay refusal suggests lan",
      C.validateDeclaration(
        name: "clip.mp4", sizeBytes: C.relayMaxSingleBytes + 1,
        channel: .relay)?.contains("局域网") == true)
    // Whole-set validation (resolve time, send channel governs).
    check("lan set 10 huge passes",
      C.validateSet(
        sizes: Array(repeating: 500 * 1024 * 1024, count: 10),
        channel: .lan) == nil)
    check("lan set 11 refused",
      C.validateSet(
        sizes: Array(repeating: 1024, count: 11),
        channel: .lan) != nil)
    check("relay set 10 small passes",
      C.validateSet(
        sizes: Array(repeating: 1024, count: 10),
        channel: .relay) == nil)
    check("relay set 11 refused",
      C.validateSet(
        sizes: Array(repeating: 1024, count: 11),
        channel: .relay) != nil)
    check("relay set 2x50MB passes",
      C.validateSet(
        sizes: [50 * 1024 * 1024, 50 * 1024 * 1024],
        channel: .relay) == nil)
    check("relay set over total refused",
      C.validateSet(
        sizes: [50 * 1024 * 1024, 50 * 1024 * 1024, 1],
        channel: .relay) != nil)
    check("relay set single over refused",
      C.validateSet(
        sizes: [C.relayMaxSingleBytes + 1], channel: .relay) != nil)
    check("path name refused",
      C.validateDeclaration(name: "../evil.png", sizeBytes: 10) != nil)
    check("slash name refused",
      C.validateDeclaration(name: "a/b.png", sizeBytes: 10) != nil)

    check("chunk count 1", C.chunkCount(sizeBytes: 1) == 1)
    check("chunk count exact", C.chunkCount(sizeBytes: C.chunkBytes) == 1)
    check("chunk count spill", C.chunkCount(sizeBytes: C.chunkBytes + 1) == 2)
    check("chunk count 50MB",
      C.chunkCount(sizeBytes: C.relayMaxSingleBytes) == 267)
    check("chunk count 25MB",
      C.chunkCount(sizeBytes: 25 * 1024 * 1024) == 134)
    check("last chunk size",
      C.expectedChunkBytes(sizeBytes: C.chunkBytes + 5, index: 1) == 5)
    check("chunk index oob",
      C.expectedChunkBytes(sizeBytes: 100, index: 1) == nil)
    check("chunk index negative",
      C.expectedChunkBytes(sizeBytes: 100, index: -1) == nil)

    let pngHead = Data([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0])
    check("png sniff ok", C.sniffMatches(name: "a.png", head: pngHead))
    check("png sniff mismatch",
      !C.sniffMatches(name: "a.jpg", head: pngHead))
    let jpgHead = Data([0xFF, 0xD8, 0xFF, 0xE0, 0, 0])
    check("jpg sniff ok", C.sniffMatches(name: "a.jpeg", head: jpgHead))
    check("exe-as-png refused",
      !C.sniffMatches(name: "a.png", head: Data([0x4D, 0x5A, 0x90, 0])))
    check("pdf sniff ok",
      C.sniffMatches(name: "a.pdf", head: Data("%PDF-1.7".utf8)))
    check("zip sniff ok",
      C.sniffMatches(name: "a.zip", head: Data([0x50, 0x4B, 0x03, 0x04])))
    check("docx is zip sniff",
      C.sniffMatches(name: "a.docx", head: Data([0x50, 0x4B, 0x03, 0x04])))
    check("text sniff ok",
      C.sniffMatches(name: "a.txt", head: Data("hello 世界".utf8)))
    check("binary-as-text refused",
      !C.sniffMatches(name: "a.txt", head: Data([0x41, 0x00, 0x42])))
    var webp = Data("RIFF".utf8)
    webp.append(Data([0x24, 0, 0, 0]))
    webp.append(Data("WEBP".utf8))
    check("webp sniff ok", C.sniffMatches(name: "a.webp", head: webp))
    var mp4 = Data([0, 0, 0, 0x18])
    mp4.append(Data("ftypmp42".utf8))
    check("mp4 sniff ok", C.sniffMatches(name: "a.mp4", head: mp4))

    check("kind image", C.kind(mimeType: "image/png") == "image")
    check("kind video", C.kind(mimeType: "video/mp4") == "video")
    check("kind file", C.kind(mimeType: "application/pdf") == "file")

    // Send dedupe record roundtrip + old-store decode (missing field).
    let rec = RelaySendDedupeRecord(
      key: "k", method: "relay.sendGroup",
      resultJson: "{\"ok\":true}", createdAtMs: 42)
    let encoded = try! JSONEncoder().encode(rec)
    let decoded = try! JSONDecoder().decode(
      RelaySendDedupeRecord.self, from: encoded)
    check("send dedupe roundtrip", decoded == rec)
    let oldConfig = try! JSONDecoder().decode(
      RelayConfig.self, from: Data("{}".utf8))
    check("old config sendDedupe defaults empty",
      oldConfig.sendDedupe.isEmpty && oldConfig.dispatchDedupe.isEmpty)

    if failures > 0 {
      print("FAILURES: \(failures)")
      exit(1)
    }
    print("ALL PASS")
  }
}
