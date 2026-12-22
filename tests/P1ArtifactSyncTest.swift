import Foundation

// P1 artifact-body chunk sync harness (Mac).
// Compile:
//   cp tests/P1ArtifactSyncTest.swift /tmp/main.swift
//   swiftc -O -framework CryptoKit macos/Sources/Models.swift \
//     macos/Sources/CookieAndCrypto.swift macos/Sources/SyncEngine.swift \
//     macos/Sources/MemoryBackup.swift /tmp/main.swift \
//     -o /tmp/p1-sync-test && /tmp/p1-sync-test

var failures = 0
func check(_ cond: Bool, _ label: String) {
  if cond { print("PASS \(label)") } else { failures += 1; print("FAIL \(label)") }
}

let tmp = URL(fileURLWithPath: NSTemporaryDirectory())
  .appendingPathComponent("p1-artifact-sync-\(UUID().uuidString)")
let artifactsDir = tmp.appendingPathComponent("artifacts")
try! FileManager.default.createDirectory(at: artifactsDir, withIntermediateDirectories: true)
defer { try? FileManager.default.removeItem(at: tmp) }

// 1.2MB body -> 3 chunks.
var body = Data()
for i in 0..<(1200 * 1024) { body.append(UInt8(i % 251)) }
let sha = SyncEngine.sha256Hex(body)
let bodyUrl = artifactsDir.appendingPathComponent("msg1-0.mp4")
try! body.write(to: bodyUrl)

func makeStore(enabled: Bool, maxFile: Int = 25 * 1024 * 1024) -> MuseStoreFile {
  var store = StorePersistence.createDefaultStore()
  store.settings.artifactSyncEnabled = enabled
  store.settings.artifactSyncMaxFileBytes = maxFile
  store.groupChats = [GroupChatRecord(
    id: "g1", name: "测试群", members: [], createdAtMs: 1,
    messages: [GroupChatMessage(
      id: "m1", role: "assistant", sender: nil, senderName: "成员B",
      content: "视频", createdAtMs: 2, status: "done", targets: [], error: nil,
      stageLabel: nil, hopDepth: nil, autoRoutedChannel: nil,
      artifacts: [GroupArtifact(
        id: "a1", kind: "video", url: nil, localPath: bodyUrl.path, dataUrl: nil,
        mimeType: "video/mp4", sizeBytes: body.count, sha256: sha, createdAtMs: 2,
        name: "clip.mp4")])],
    sharedContext: "", sharedSkills: [], memberRoles: [],
    workflowMode: "parallel", maxRelayHops: 2, threadBindings: [])]
  return store
}

// derive: metadata + 3 chunk records, hash dedupe.
let payloads = SyncEngine.derivePayloads(store: makeStore(enabled: true), artifactsDir: artifactsDir)
check(payloads["artifact:\(sha)"] != nil, "derive artifact metadata record")
check(payloads["artifactChunk:\(sha):0"] != nil, "derive chunk 0")
check(payloads["artifactChunk:\(sha):2"] != nil, "derive chunk 2")
check(payloads["artifactChunk:\(sha):3"] == nil, "no chunk 3")

// switch off: no body records.
let offPayloads = SyncEngine.derivePayloads(store: makeStore(enabled: false), artifactsDir: artifactsDir)
check(offPayloads["artifact:\(sha)"] == nil, "switch off derives no body")

// over file cap: skipped.
let capped = SyncEngine.derivePayloads(
  store: makeStore(enabled: true, maxFile: 1024 * 1024), artifactsDir: artifactsDir)
check(capped["artifact:\(sha)"] == nil, "over file cap skipped")

// apply chunks out of order -> reassembled + verified.
func record(_ id: String, _ kind: String, _ json: String) -> SyncRecord {
  SyncRecord(recordId: id, kind: kind, syncUpdatedAtMs: 10, syncDeviceId: "dev-b",
             syncSeq: 1, deleted: false, payloadJson: json,
             payloadSha256: SyncEngine.sha256Hex(Data(json.utf8)))
}
let chunkRecords = [2, 0, 1].map { i in
  record("artifactChunk:\(sha):\(i)", "artifactChunk", payloads["artifactChunk:\(sha):\(i)"]!.payloadJson)
}
let metaRecord = record("artifact:\(sha)", "artifact", payloads["artifact:\(sha)"]!.payloadJson)
let msgRecord = record("message:g1:m1", "message", payloads["message:g1:m1"]!.payloadJson)
let groupRecord = record("group:g1", "group", payloads["group:g1"]!.payloadJson)
let applied = SyncEngine.applyRecordsWithWarnings(
  store: StorePersistence.createDefaultStore(),
  records: [groupRecord, metaRecord] + chunkRecords + [msgRecord],
  artifactsDir: artifactsDir)
check(applied.warnings.isEmpty, "apply chunk set no warnings \(applied.warnings)")
let synced = artifactsDir.appendingPathComponent("sync-\(sha)")
check((try? Data(contentsOf: synced)) == body, "reassembled body identical")
let art = applied.store.groupChats.first?.messages.first?.artifacts?.first
check(art?.localPath == synced.path, "message artifact localPath points at synced body")
check(art?.name == "clip.mp4" && art?.kind == "video", "artifact name/kind synced")

// incomplete chunk set -> warning, no body.
let sha2 = SyncEngine.sha256Hex(Data("hello".utf8))
let chunkPayload = SyncArtifactChunkPayload(
  sha256: sha2, index: 0, chunkCount: 2, sizeBytes: 10,
  chunkSha256: SyncEngine.sha256Hex(Data("hello".utf8)),
  dataBase64: Data("hello".utf8).base64EncodedString())
let enc = JSONEncoder(); enc.outputFormatting = [.sortedKeys]
let chunkJson = String(data: try! enc.encode(chunkPayload), encoding: .utf8)!
let incomplete = SyncEngine.applyRecordsWithWarnings(
  store: StorePersistence.createDefaultStore(),
  records: [record("artifactChunk:\(sha2):0", "artifactChunk", chunkJson)],
  artifactsDir: artifactsDir)
check(incomplete.warnings.contains { $0.contains("不完整") }, "incomplete chunk set warns")
check(!FileManager.default.fileExists(
  atPath: artifactsDir.appendingPathComponent("sync-\(sha2)").path),
  "incomplete body not written")

// switch-off placeholder: known chunk record absent locally must not tombstone.
var syncState = SyncState()
syncState.deviceId = "dev-a"
syncState.known["artifactChunk:\(sha):0"] = SyncKnownEntry(
  payloadSha256: "x", syncUpdatedAtMs: 5, syncDeviceId: "dev-b", syncSeq: 1, deleted: false)
let (stamped, _) = SyncEngine.stampLocal(payloads: [:], sync: syncState, nowMs: 100)
check(stamped.first?.deleted == false && stamped.first?.payloadJson.isEmpty == true,
      "absent chunk stays placeholder, not tombstone")

print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
exit(failures == 0 ? 0 : 1)
