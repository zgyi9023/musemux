import Foundation

// 1.13.9 remote attachment core tests (pure logic, no I/O):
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

    check("limits", C.maxCount == 4
      && C.maxSingleBytes == 10 * 1024 * 1024
      && C.maxTotalBytes == 16 * 1024 * 1024
      && C.chunkBytes == 192 * 1024)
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
    check("single over limit refused",
      C.validateDeclaration(
        name: "photo.jpg", sizeBytes: C.maxSingleBytes + 1) != nil)
    check("total over limit refused",
      C.validateDeclaration(
        name: "photo.jpg", sizeBytes: 2 * 1024 * 1024,
        existingTotalBytes: 15 * 1024 * 1024) != nil)
    check("path name refused",
      C.validateDeclaration(name: "../evil.png", sizeBytes: 10) != nil)
    check("slash name refused",
      C.validateDeclaration(name: "a/b.png", sizeBytes: 10) != nil)

    check("chunk count 1", C.chunkCount(sizeBytes: 1) == 1)
    check("chunk count exact", C.chunkCount(sizeBytes: C.chunkBytes) == 1)
    check("chunk count spill", C.chunkCount(sizeBytes: C.chunkBytes + 1) == 2)
    check("chunk count 10MB",
      C.chunkCount(sizeBytes: C.maxSingleBytes) == 54)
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
