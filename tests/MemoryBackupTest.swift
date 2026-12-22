import Foundation

// Memory backup acceptance (Mac core): parser / part reassembly /
// integrity rejection / encryption at rest / pruning / scheduling /
// restore chunking / verify scoring / sync derive+apply round-trip.
// Compile together with Models, CookieAndCrypto, SyncEngine,
// MemoryBackup:
//   cp tests/MemoryBackupTest.swift /tmp/main.swift
//   swiftc -O -framework CryptoKit macos/Sources/Models.swift \
//     macos/Sources/CookieAndCrypto.swift macos/Sources/SyncEngine.swift \
//     macos/Sources/MemoryBackup.swift /tmp/main.swift \
//     -o /tmp/memory-backup-test && /tmp/memory-backup-test

var failures = 0
func check(_ cond: Bool, _ label: String) {
  if cond { print("PASS \(label)") } else { failures += 1; print("FAIL \(label)") }
}
func checkThrows(_ label: String, _ body: () throws -> Void) {
  do { try body(); check(false, label) } catch { check(true, label) }
}

func makeSnapshot(_ overrides: [String: String]) -> MemorySnapshot {
  let sections = MEMORY_BACKUP_SECTIONS.map {
    MemorySnapshotSection(name: $0, content: overrides[$0] ?? "（无）")
  }
  return MemorySnapshot(
    sections: sections,
    sha256: MemoryBackupCore.snapshotHash(sections: sections))
}

let sample = makeSnapshot([
  "MEMORY": "- 用户喜欢喝手冲咖啡。\n- 正在做《示例项目》项目，版本 6.2.1。",
  "USER": "- 名字是 zhang，时区 Asia/Shanghai。\n- 喜欢直接实用的中文回复。",
  "SOUL": "温柔治愈型。",
])
let text = sample.canonicalText

// Parse + canonical round-trip
do {
  let parsed = try MemoryBackupCore.parseSnapshot(text)
  check(parsed.sha256 == sample.sha256, "parse sha256")
  check(parsed.sections.count == 9, "parse 9 sections")
  check(parsed.nonEmptySectionCount == 3, "non-empty section count")
  check(parsed.canonicalText == text, "canonical round-trip")
  check(parsed.previewCounts.count == 9, "preview counts only")
} catch {
  check(false, "parse threw \(error)")
}

// Multi-part: out-of-order + duplicate dedupe
do {
  let chars = Array(text)
  let third = chars.count / 3
  let pieces = [
    String(chars[0..<third]),
    String(chars[third..<(third * 2)]),
    String(chars[(third * 2)...]),
  ]
  var collector = MemoryBackupCore.PartCollector()
  var out = try collector.add(reply: "<<<SNAPSHOT-PART 2/3>>>\n\(pieces[1])")
  check(out == .incomplete(nextNeeded: 1, total: 3), "part out-of-order next=1")
  out = try collector.add(reply: "<<<SNAPSHOT-PART 2/3>>>\n\(pieces[1])")
  check(out == .incomplete(nextNeeded: 1, total: 3), "duplicate part deduped")
  out = try collector.add(reply: "<<<SNAPSHOT-PART 3/3>>>\n\(pieces[2])")
  check(out == .incomplete(nextNeeded: 1, total: 3), "still missing part 1")
  out = try collector.add(reply: "<<<SNAPSHOT-PART 1/3>>>\n\(pieces[0])")
  if case .complete(let joined) = out {
    let parsed = try MemoryBackupCore.parseSnapshot(joined)
    check(parsed.sha256 == sample.sha256, "reassembled snapshot parses")
  } else {
    check(false, "reassembly complete")
  }
  var single = MemoryBackupCore.PartCollector()
  let singleOut = try single.add(reply: text)
  check(singleOut == .complete(text), "single-part reply")
} catch {
  check(false, "parts threw \(error)")
}

// Incomplete / tampered rejection
checkThrows("unknown section rejected") {
  _ = try MemoryBackupCore.parseSnapshot(
    text.replacingOccurrences(of: "<<<SECTION:GOALS>>>", with: "<<<SECTION:GOALX>>>"))
}
checkThrows("truncated snapshot rejected") {
  _ = try MemoryBackupCore.parseSnapshot(String(text.dropLast(80)))
}
checkThrows("tampered content hash rejected") {
  _ = try MemoryBackupCore.parseSnapshot(
    text.replacingOccurrences(of: "手冲咖啡", with: "速溶咖啡"))
}
checkThrows("no markers rejected") {
  _ = try MemoryBackupCore.parseSnapshot("普通回复，没有快照")
}
checkThrows("part total mismatch rejected") {
  var c = MemoryBackupCore.PartCollector()
  _ = try c.add(reply: "<<<SNAPSHOT-PART 1/2>>>\nabc")
  _ = try c.add(reply: "<<<SNAPSHOT-PART 2/3>>>\ndef")
}

// Encryption: no plaintext at rest, wrong passphrase fails, short rejected
let pass = "test-passphrase-123"
do {
  let record = try MemoryBackupCore.makeRecord(
    snapshot: sample, accountId: "acc-1", accountAlias: "成员A",
    deviceId: "mac-test", passphrase: pass, nowMs: 1_700_000_000_000)
  check(record.formatVersion == 1, "record formatVersion=1")
  check(record.sectionCount == 3, "record sectionCount")
  check(record.sizeBytes == Int64(text.utf8.count), "record sizeBytes")
  let recordJson = String(
    data: try JSONEncoder().encode(record), encoding: .utf8) ?? ""
  check(!recordJson.contains("示例项目"), "no plaintext in record JSON")
  check(!recordJson.contains("手冲咖啡"), "no fact plaintext in record JSON")
  check(!record.encryptedSnapshot.contains("MEMORY"), "ciphertext opaque")
  let back = try MemoryBackupCore.decryptSnapshot(record: record, passphrase: pass)
  check(back.sha256 == sample.sha256, "decrypt round-trip")
  checkThrows("wrong passphrase rejected") {
    _ = try MemoryBackupCore.decryptSnapshot(
      record: record, passphrase: "wrong-passphrase-99")
  }
  checkThrows("short passphrase rejected") {
    _ = try MemoryBackupCore.makeRecord(
      snapshot: sample, accountId: "acc-1", accountAlias: "成员A",
      deviceId: "mac-test", passphrase: "short", nowMs: 0)
  }
  // Sync derive + apply round-trip (ciphertext record, tombstone on delete)
  var storeA = StorePersistence.createDefaultStore()
  storeA.memoryBackups = [record]
  let artifactsDir = FileManager.default.temporaryDirectory
  let derived = SyncEngine.derivePayloads(store: storeA, artifactsDir: artifactsDir)
  let key = "memoryBackup:\(record.id)"
  check(derived[key]?.kind == "memoryBackup", "sync derive kind")
  check(
    derived[key]?.payloadJson.contains("示例项目") == false,
    "sync payload ciphertext only")
  let syncRecord = SyncRecord(
    recordId: key, kind: "memoryBackup", syncUpdatedAtMs: 1000,
    syncDeviceId: "mac-test", syncSeq: 1, deleted: false,
    payloadJson: derived[key]?.payloadJson ?? "",
    payloadSha256: SyncEngine.sha256Hex(
      Data((derived[key]?.payloadJson ?? "").utf8)))
  var storeB = StorePersistence.createDefaultStore()
  storeB = SyncEngine.applyRecords(
    store: storeB, records: [syncRecord], artifactsDir: artifactsDir)
  check(storeB.memoryBackups.first?.id == record.id, "sync apply upsert")
  var tombstone = syncRecord
  tombstone.deleted = true
  tombstone.payloadJson = ""
  storeB = SyncEngine.applyRecords(
    store: storeB, records: [tombstone], artifactsDir: artifactsDir)
  check(storeB.memoryBackups.isEmpty, "sync tombstone deletes")
  // Old store JSON without memoryBackups decodes with defaults.
  let oldStore = try JSONDecoder().decode(
    MuseStoreFile.self, from: Data("{\"version\":4}".utf8))
  check(oldStore.memoryBackups.isEmpty, "old store compat")
  check(oldStore.settings.memoryBackupInterval == "daily", "default interval daily")
  check(oldStore.settings.memoryBackupKeep == 10, "default keep 10")
} catch {
  check(false, "crypto/sync threw \(error)")
}

// Pruning
do {
  func rec(_ id: String, _ acc: String, _ at: Int64) -> MemoryBackupRecord {
    MemoryBackupRecord(
      id: id, accountId: acc, accountAlias: acc, createdAtMs: at,
      deviceId: "mac-test", sectionCount: 1, sizeBytes: 10, sha256: "x",
      encryptedSnapshot: "AA==", kdfSalt: "AA==")
  }
  let all = [rec("a1", "a", 100), rec("a2", "a", 300), rec("a3", "a", 200),
             rec("b1", "b", 50), rec("b2", "b", 60)]
  let pruned = MemoryBackupCore.prune(all, keep: 2)
  check(Set(pruned.kept.map(\.id)) == ["a2", "a3", "b1", "b2"], "prune keep newest")
  check(pruned.removed.map(\.id) == ["a1"], "prune removed oldest")
  check(MemoryBackupCore.prune(all, keep: 0).kept.count == 2, "prune keep clamped")
}

// Scheduling / catch-up
do {
  let now: Int64 = 1_000_000_000_000
  check(MemoryBackupCore.isDue(enabled: true, interval: "daily", lastBackupAtMs: nil, nowMs: now), "due never backed up")
  check(!MemoryBackupCore.isDue(enabled: true, interval: "daily", lastBackupAtMs: now - 23 * 3600_000, nowMs: now), "not due within day")
  check(MemoryBackupCore.isDue(enabled: true, interval: "daily", lastBackupAtMs: now - 24 * 3600_000, nowMs: now), "due after day (catch-up)")
  check(MemoryBackupCore.isDue(enabled: true, interval: "6h", lastBackupAtMs: now - 7 * 3600_000, nowMs: now), "due 6h")
  check(!MemoryBackupCore.isDue(enabled: true, interval: "weekly", lastBackupAtMs: now - 6 * 24 * 3600_000, nowMs: now), "not due weekly")
  check(!MemoryBackupCore.isDue(enabled: true, interval: "off", lastBackupAtMs: nil, nowMs: now), "off never due")
  check(!MemoryBackupCore.isDue(enabled: false, interval: "daily", lastBackupAtMs: nil, nowMs: now), "disabled never due")
}

// Restore chunking <=6000 chars, payload reassembles
do {
  let big = makeSnapshot(["MEMORY": String(repeating: "记忆内容。", count: 4000)])
  for mode in ["merge", "overwrite"] {
    let chunks = MemoryBackupCore.restoreChunks(
      snapshot: big, backupId: "backup-1", mode: mode)
    check(chunks.count > 2, "restore \(mode) multi-chunk")
    check(
      chunks.allSatisfy { $0.count <= MEMORY_BACKUP_RESTORE_CHUNK_MAX_CHARS },
      "restore \(mode) chunks <=6000 (max \(chunks.map(\.count).max() ?? 0))")
    check(chunks.last?.contains("RESTORE-DONE") == true, "restore \(mode) final instructions")
    check(
      chunks.dropLast().allSatisfy { $0.contains("已收到") },
      "restore \(mode) intermediate ack-only")
  }
  let small = MemoryBackupCore.restoreChunks(
    snapshot: sample, backupId: "backup-2", mode: "merge")
  check(small.count == 1 && small[0].count <= 6000, "restore small single chunk")
}

// Verify questions + scoring
do {
  let questions = MemoryBackupCore.verifyQuestions(snapshot: sample)
  check(questions.count >= 2 && questions.count <= 3, "verify questions 2-3")
  check(questions.allSatisfy { $0.question.contains("____") }, "verify blanked")
  let allRight = questions.enumerated()
    .map { "\($0.offset + 1). \($0.element.keyword)" }.joined(separator: "\n")
  check(
    MemoryBackupCore.scoreVerify(answer: allRight, questions: questions).verdict == "success",
    "verify success")
  check(
    MemoryBackupCore.scoreVerify(answer: questions[0].keyword, questions: questions).verdict == "partial",
    "verify partial")
  check(
    MemoryBackupCore.scoreVerify(answer: "不知道", questions: questions).verdict == "failed",
    "verify failed")
}

// Prompts carry the safety/format contract
do {
  let prompt = MemoryBackupCore.backupPrompt(accountAlias: "成员A")
  check(prompt.contains("<<<SWITCHER-MEMORY-SNAPSHOT v1>>>"), "backup prompt marker")
  check(prompt.contains("[已省略凭据]"), "backup prompt credential redaction")
  check(prompt.contains("<<<SNAPSHOT-PART i/n>>>"), "backup prompt part format")
  check(
    MemoryBackupCore.continuePrompt(nextPart: 2, total: 3).contains("继续第 2 片"),
    "continue prompt")
}

print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
exit(failures == 0 ? 0 : 1)
