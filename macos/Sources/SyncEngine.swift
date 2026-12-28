import CryptoKit
import Foundation

// MARK: - Milestone C: Mac <-> Android incremental sync
//
// Mirror of android/.../data/SyncModels.kt + SyncEngine.kt; wire JSON field
// names are byte-identical on both sides.
//
// Transport: user-owned WebDAV directory `muse-switcher-sync-v2/` holding
// an encrypted manifest + one encrypted shard per record, so changing one
// message uploads one small shard + the manifest, never the whole backup
// (the legacy whole-package `.musebackup` push/pull is untouched).
// Relay plaintext sync is not used. WebDAV address/account/password and
// the sync passphrase are entered in-app only, never logged.
//
// Crypto: AES-256-GCM, PBKDF2-HMAC-SHA256 600k iterations, passphrase
// >= 12 chars. One key derivation per session (salt lives in the manifest
// envelope header; every shard has a fresh IV). Wrong passphrase fails on
// the manifest before anything local is touched or overwritten.
//
// Merge: per-record LWW by (syncUpdatedAtMs, syncDeviceId, syncSeq);
// messages dedupe by id; deletions propagate as tombstones (pruned after
// 90 days); when both sides changed a record since the last sync the
// losing payload is kept as a conflict copy + log entry, never dropped.
// First pairing (no baseline): the side that synced first wins, the local
// differing copy is kept as a conflict copy.
//
// Never synced: cookies / login state / auth & quota state / context-
// delivery cursors / WebDAV & Relay credentials / auto-approve. Each
// device logs in by itself; credential sync is intentionally not built.

let SYNC_FORMAT = "muse-switcher-sync-v2"
let SYNC_PBKDF2_ITERATIONS = 600_000
let SYNC_MIN_PASSPHRASE = 12
let SYNC_REMOTE_DIR = "muse-switcher-sync-v2"
let SYNC_MANIFEST_NAME = "manifest.musesync"
let SYNC_TOMBSTONE_TTL_MS: Int64 = 90 * 24 * 3600 * 1000
let SYNC_ARTIFACT_MAX_BYTES = 64 * 1024 * 1024
let SYNC_ARTIFACT_TOTAL_MAX_BYTES = 200 * 1024 * 1024
// P1: artifact bodies sync as 512KB encrypted chunk shards
// (artifactChunk:<sha256>:<index>); artifact:<sha256> is metadata only.
let SYNC_ARTIFACT_CHUNK_BYTES = 512 * 1024

struct SyncRecord: Codable, Equatable {
  var recordId: String
  var kind: String
  var syncUpdatedAtMs: Int64
  var syncDeviceId: String
  var syncSeq: Int64
  var deleted: Bool = false
  var payloadJson: String = ""
  var payloadSha256: String = ""
}

struct SyncManifestEntry: Codable, Equatable {
  var recordId: String
  var kind: String
  var shard: String
  var syncUpdatedAtMs: Int64
  var syncDeviceId: String
  var syncSeq: Int64
  var deleted: Bool = false
  var payloadSha256: String = ""
  var sizeBytes: Int64 = 0
}

struct SyncManifest: Codable {
  var version: Int = 2
  var updatedAtMs: Int64 = 0
  var entries: [SyncManifestEntry] = []
}

struct SyncPackage: Codable {
  var version: Int = 2
  var exportedAtMs: Int64 = 0
  var deviceId: String = ""
  var records: [SyncRecord] = []
}

struct SyncKnownEntry: Codable, Equatable {
  var payloadSha256: String = ""
  var syncUpdatedAtMs: Int64 = 0
  var syncDeviceId: String = ""
  var syncSeq: Int64 = 0
  var deleted: Bool = false
}

struct SyncConflictCopy: Codable, Equatable {
  var recordId: String
  var keptDeviceId: String = ""
  var discardedDeviceId: String = ""
  var discardedPayloadJson: String = ""
  var discardedDeleted: Bool = false
  var atMs: Int64 = 0
}

/// Device-local sync bookkeeping (never synced itself).
struct SyncState: Codable, Equatable {
  var deviceId: String = ""
  var seq: Int64 = 0
  var lastSyncAtMs: Int64 = 0
  var lastStatus: String = ""
  var lastError: String = ""
  var lastSummary: String = ""
  var known: [String: SyncKnownEntry] = [:]
  var conflicts: [SyncConflictCopy] = []
  var log: [String] = []

  init() {}

  enum CodingKeys: String, CodingKey {
    case deviceId, seq, lastSyncAtMs, lastStatus, lastError, lastSummary
    case known, conflicts, log
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    deviceId = (try? c.decodeIfPresent(String.self, forKey: .deviceId)) ?? ""
    seq = (try? c.decodeIfPresent(Int64.self, forKey: .seq)) ?? 0
    lastSyncAtMs = (try? c.decodeIfPresent(Int64.self, forKey: .lastSyncAtMs)) ?? 0
    lastStatus = (try? c.decodeIfPresent(String.self, forKey: .lastStatus)) ?? ""
    lastError = (try? c.decodeIfPresent(String.self, forKey: .lastError)) ?? ""
    lastSummary = (try? c.decodeIfPresent(String.self, forKey: .lastSummary)) ?? ""
    known = (try? c.decodeIfPresent([String: SyncKnownEntry].self, forKey: .known)) ?? [:]
    conflicts = (try? c.decodeIfPresent([SyncConflictCopy].self, forKey: .conflicts)) ?? []
    log = (try? c.decodeIfPresent([String].self, forKey: .log)) ?? []
  }
}

struct SyncResultInfo: Codable {
  var pushedShards: Int
  var pulledShards: Int
  var appliedRecords: Int
  var conflictCount: Int
  var uploadedBytes: Int64
  var downloadedBytes: Int64
  var summary: String
}

// MARK: Payload DTOs (identical keys on Android)

struct SyncAccountPayload: Codable {
  var id: String
  var alias: String = ""
  var email: String?
  var note: String = ""
  var tags: [String] = []
  var pinned: Bool = false
  var timezone: String?
  var proxyUrl: String?
  var createdAtMs: Int64 = 0
  var protocolEnabled: Bool = true
  var order: Int = 0
}

struct SyncGroupPayload: Codable {
  var id: String
  var name: String = ""
  var members: [MemberKey] = []
  var createdAtMs: Int64 = 0
  var sharedContext: String = ""
  var sharedSkills: [GroupSharedSkill] = []
  var memberRoles: [GroupMemberRole] = []
  var workflowMode: String = "parallel"
  var maxRelayHops: Int = 2
  var threadBindings: [GroupThreadBinding] = []
  var protocolSessions: [GroupProtocolSession] = []
  var protocolTopicEpoch: Int = 0
  // P1: team brief + acks + per-member model choice sync with the group.
  var brief: GroupBrief?
  var briefAcks: [GroupBriefAck] = []
  var memberModels: [GroupMemberModel] = []
  // 1.13.8: isolation state of a SYNCED chat travels with it.
  // Local-only chats never produce sync records at all.
  var memoryIsolated: Bool = false

  enum CodingKeys: String, CodingKey {
    case id, name, members, createdAtMs, sharedContext, sharedSkills
    case memberRoles, workflowMode, maxRelayHops, threadBindings
    case protocolSessions, protocolTopicEpoch, brief, briefAcks, memberModels
    case memoryIsolated
  }

  // Omit empty P1 fields so pre-P1 (Android) records stay canonical
  // no-ops when re-derived on Mac.
  func encode(to encoder: Encoder) throws {
    var c = encoder.container(keyedBy: CodingKeys.self)
    try c.encode(id, forKey: .id)
    try c.encode(name, forKey: .name)
    try c.encode(members, forKey: .members)
    try c.encode(createdAtMs, forKey: .createdAtMs)
    try c.encode(sharedContext, forKey: .sharedContext)
    try c.encode(sharedSkills, forKey: .sharedSkills)
    try c.encode(memberRoles, forKey: .memberRoles)
    try c.encode(workflowMode, forKey: .workflowMode)
    try c.encode(maxRelayHops, forKey: .maxRelayHops)
    try c.encode(threadBindings, forKey: .threadBindings)
    try c.encode(protocolSessions, forKey: .protocolSessions)
    try c.encode(protocolTopicEpoch, forKey: .protocolTopicEpoch)
    try c.encodeIfPresent(brief, forKey: .brief)
    if !briefAcks.isEmpty { try c.encode(briefAcks, forKey: .briefAcks) }
    if !memberModels.isEmpty { try c.encode(memberModels, forKey: .memberModels) }
    if memoryIsolated { try c.encode(true, forKey: .memoryIsolated) }
  }

  init(
    id: String, name: String = "", members: [MemberKey] = [],
    createdAtMs: Int64 = 0, sharedContext: String = "",
    sharedSkills: [GroupSharedSkill] = [], memberRoles: [GroupMemberRole] = [],
    workflowMode: String = "parallel", maxRelayHops: Int = 2,
    threadBindings: [GroupThreadBinding] = [],
    protocolSessions: [GroupProtocolSession] = [], protocolTopicEpoch: Int = 0,
    brief: GroupBrief? = nil, briefAcks: [GroupBriefAck] = [],
    memberModels: [GroupMemberModel] = [], memoryIsolated: Bool = false
  ) {
    self.id = id; self.name = name; self.members = members
    self.createdAtMs = createdAtMs; self.sharedContext = sharedContext
    self.sharedSkills = sharedSkills; self.memberRoles = memberRoles
    self.workflowMode = workflowMode; self.maxRelayHops = maxRelayHops
    self.threadBindings = threadBindings
    self.protocolSessions = protocolSessions
    self.protocolTopicEpoch = protocolTopicEpoch
    self.brief = brief; self.briefAcks = briefAcks
    self.memberModels = memberModels
    self.memoryIsolated = memoryIsolated
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decode(String.self, forKey: .id)
    name = (try? c.decodeIfPresent(String.self, forKey: .name)) ?? ""
    members = (try? c.decodeIfPresent([MemberKey].self, forKey: .members)) ?? []
    createdAtMs = (try? c.decodeIfPresent(Int64.self, forKey: .createdAtMs)) ?? 0
    sharedContext = (try? c.decodeIfPresent(String.self, forKey: .sharedContext)) ?? ""
    sharedSkills = (try? c.decodeIfPresent([GroupSharedSkill].self, forKey: .sharedSkills)) ?? []
    memberRoles = (try? c.decodeIfPresent([GroupMemberRole].self, forKey: .memberRoles)) ?? []
    workflowMode = (try? c.decodeIfPresent(String.self, forKey: .workflowMode)) ?? "parallel"
    maxRelayHops = (try? c.decodeIfPresent(Int.self, forKey: .maxRelayHops)) ?? 2
    threadBindings = (try? c.decodeIfPresent([GroupThreadBinding].self, forKey: .threadBindings)) ?? []
    protocolSessions = (try? c.decodeIfPresent([GroupProtocolSession].self, forKey: .protocolSessions)) ?? []
    protocolTopicEpoch = (try? c.decodeIfPresent(Int.self, forKey: .protocolTopicEpoch)) ?? 0
    brief = try? c.decodeIfPresent(GroupBrief.self, forKey: .brief)
    briefAcks = (try? c.decodeIfPresent([GroupBriefAck].self, forKey: .briefAcks)) ?? []
    memberModels = (try? c.decodeIfPresent([GroupMemberModel].self, forKey: .memberModels)) ?? []
    memoryIsolated = (try? c.decodeIfPresent(Bool.self, forKey: .memoryIsolated)) ?? false
  }
}

struct SyncAttachmentMeta: Codable {
  var id: String
  var name: String?
  var mimeType: String = "image/png"
  var sizeBytes: Int64?
  var sha256: String?
  // P1: "image" | "video" | "file"
  var kind: String?
}

struct SyncArtifactMeta: Codable {
  var id: String
  var kind: String = "image"
  var url: String?
  var mimeType: String?
  var sizeBytes: Int64?
  var sha256: String?
  var createdAtMs: Int64 = 0
  // P1
  var name: String?
  var saveError: String?
}

struct SyncMessagePayload: Codable {
  var groupId: String
  var id: String
  var role: String = "assistant"
  var sender: MemberKey?
  var senderName: String = ""
  var content: String = ""
  var createdAtMs: Int64 = 0
  var status: String = "done"
  var targets: [MemberKey] = []
  var error: String?
  var channel: String?
  var attachments: [SyncAttachmentMeta] = []
  var quote: GroupQuoteRef?
  var artifacts: [SyncArtifactMeta] = []
  // P1 actual model label
  var model: String?
}

/// P1 direct chat header. External agent config/API key never syncs;
/// member may dangle on a device without that agent (explicit error UI).
struct SyncDirectChatPayload: Codable {
  var id: String
  var member: MemberKey
  var title: String = ""
  var createdAtMs: Int64 = 0
  var updatedAtMs: Int64 = 0
  var model: String?
  // 1.13.8 (see SyncGroupPayload); omitted when false on encode via
  // canonical JSON stripping of defaults is NOT assumed — encode
  // explicitly only when true to keep old records canonical.
  var memoryIsolated: Bool = false

  enum CodingKeys: String, CodingKey {
    case id, member, title, createdAtMs, updatedAtMs, model, memoryIsolated
  }

  func encode(to encoder: Encoder) throws {
    var c = encoder.container(keyedBy: CodingKeys.self)
    try c.encode(id, forKey: .id)
    try c.encode(member, forKey: .member)
    try c.encode(title, forKey: .title)
    try c.encode(createdAtMs, forKey: .createdAtMs)
    try c.encode(updatedAtMs, forKey: .updatedAtMs)
    try c.encodeIfPresent(model, forKey: .model)
    if memoryIsolated { try c.encode(true, forKey: .memoryIsolated) }
  }

  init(id: String, member: MemberKey, title: String = "",
       createdAtMs: Int64 = 0, updatedAtMs: Int64 = 0,
       model: String? = nil, memoryIsolated: Bool = false) {
    self.id = id; self.member = member; self.title = title
    self.createdAtMs = createdAtMs; self.updatedAtMs = updatedAtMs
    self.model = model; self.memoryIsolated = memoryIsolated
  }

  init(from decoder: Decoder) throws {
    let c = try decoder.container(keyedBy: CodingKeys.self)
    id = try c.decode(String.self, forKey: .id)
    member = try c.decode(MemberKey.self, forKey: .member)
    title = (try? c.decodeIfPresent(String.self, forKey: .title)) ?? ""
    createdAtMs = (try? c.decodeIfPresent(Int64.self, forKey: .createdAtMs)) ?? 0
    updatedAtMs = (try? c.decodeIfPresent(Int64.self, forKey: .updatedAtMs)) ?? 0
    model = try? c.decodeIfPresent(String.self, forKey: .model)
    memoryIsolated = (try? c.decodeIfPresent(Bool.self, forKey: .memoryIsolated)) ?? false
  }
}

struct SyncSettingsPayload: Codable {
  var theme: String = "system"
  var protocolGroupEnabled: Bool = true
  var notificationsEnabled: Bool = true
  var quickPrompts: [QuickPromptRecord] = []
}

struct SyncArtifactPayload: Codable {
  var sha256: String
  var mimeType: String?
  var sizeBytes: Int64 = 0
  // Legacy inline body (pre-P1). New records leave this empty and carry
  // chunkCount/chunkBytes; bodies live in artifactChunk records.
  var dataBase64: String = ""
  var chunkCount: Int = 0
  var chunkBytes: Int = 0
}

struct SyncArtifactChunkPayload: Codable {
  var sha256: String
  var index: Int
  var chunkCount: Int
  var sizeBytes: Int64 = 0
  var chunkSha256: String = ""
  var dataBase64: String = ""
}

enum SyncEngine {
  static func sha256Hex(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  static func shardName(_ recordId: String) -> String {
    sha256Hex(Data(recordId.utf8)) + ".musesync"
  }

  static func passphraseStrength(_ pass: String) -> Int {
    if pass.count < SYNC_MIN_PASSPHRASE { return 0 }
    var score = 1
    if pass.count >= 16 { score += 1 }
    let classes = [
      pass.contains(where: { $0.isLowercase }),
      pass.contains(where: { $0.isUppercase }),
      pass.contains(where: { $0.isNumber }),
      pass.contains(where: { !$0.isLetter && !$0.isNumber }),
    ].filter { $0 }.count
    if classes >= 3 { score += 1 }
    if classes == 4 && pass.count >= 20 { score += 1 }
    return min(score, 4)
  }

  static func requireSyncPassphrase(_ pass: String) throws {
    guard pass.trimmingCharacters(in: .whitespacesAndNewlines).count >= SYNC_MIN_PASSPHRASE else {
      throw AppError("同步口令至少 \(SYNC_MIN_PASSPHRASE) 位（新同步包 PBKDF2 600k 迭代；旧 .musebackup 导入仍按原口令）")
    }
  }

  static func ensureDeviceId(_ state: SyncState) -> SyncState {
    var s = state
    if s.deviceId.isEmpty {
      s.deviceId = "mac-" + String(UUID().uuidString.lowercased().prefix(8))
    }
    return s
  }

  private static func encodeJson<T: Encodable>(_ value: T) -> String {
    let enc = JSONEncoder()
    enc.outputFormatting = [.sortedKeys]
    guard let data = try? enc.encode(value),
          let json = String(data: data, encoding: .utf8) else { return "{}" }
    return canonicalJson(json)
  }

  /// Canonical payload JSON (sorted keys, null object values dropped,
  /// minimal escaping) so the same logical record hashes identically on
  /// Mac and Android; otherwise every cross-device sync would re-upload
  /// unchanged records. Kotlin mirror: SyncEngine.canonicalJson.
  static func canonicalJson(_ json: String) -> String {
    guard let obj = try? JSONSerialization.jsonObject(with: Data(json.utf8)) else {
      return json
    }
    var out = ""
    writeCanonical(obj, into: &out)
    return out
  }

  private static func writeCanonical(_ value: Any, into out: inout String) {
    switch value {
    case let dict as [String: Any]:
      out += "{"
      var first = true
      for key in dict.keys.sorted() {
        guard let v = dict[key], !(v is NSNull) else { continue }
        if !first { out += "," }
        first = false
        writeCanonicalString(key, into: &out)
        out += ":"
        writeCanonical(v, into: &out)
      }
      out += "}"
    case let arr as [Any]:
      out += "["
      for (i, v) in arr.enumerated() {
        if i > 0 { out += "," }
        writeCanonical(v, into: &out)
      }
      out += "]"
    case let str as String:
      writeCanonicalString(str, into: &out)
    case let num as NSNumber:
      if CFGetTypeID(num) == CFBooleanGetTypeID() {
        out += num.boolValue ? "true" : "false"
      } else if num.doubleValue == Double(num.int64Value) {
        out += String(num.int64Value)
      } else {
        out += String(num.doubleValue)
      }
    default:
      out += "null"
    }
  }

  private static func writeCanonicalString(_ value: String, into out: inout String) {
    out += "\""
    for scalar in value.unicodeScalars {
      switch scalar {
      case "\"": out += "\\\""
      case "\\": out += "\\\\"
      case "\n": out += "\\n"
      case "\r": out += "\\r"
      case "\t": out += "\\t"
      case "\u{08}": out += "\\b"
      case "\u{0C}": out += "\\f"
      default:
        if scalar.value < 0x20 {
          out += String(format: "\\u%04x", scalar.value)
        } else {
          out.unicodeScalars.append(scalar)
        }
      }
    }
    out += "\""
  }

  // MARK: derive local records from store

  static func derivePayloads(
    store: MuseStoreFile, artifactsDir: URL
  ) -> [String: (kind: String, payloadJson: String)] {
    var out: [String: (kind: String, payloadJson: String)] = [:]
    for (idx, acc) in store.accounts.enumerated() {
      let p = SyncAccountPayload(
        id: acc.id, alias: acc.alias, email: acc.email, note: acc.note,
        tags: acc.tags, pinned: acc.pinned, timezone: acc.timezone,
        proxyUrl: acc.proxyUrl, createdAtMs: acc.createdAtMs,
        protocolEnabled: acc.protocolEnabled, order: idx
      )
      out["account:\(acc.id)"] = ("account", encodeJson(p))
    }
    var artifactTotal = 0
    var artifactBodies: [String: (meta: SyncArtifactPayload, data: Data)] = [:]
    let maxFile = min(store.settings.artifactSyncMaxFileBytes, SYNC_ARTIFACT_MAX_BYTES)
    let maxTotal = store.settings.artifactSyncMaxTotalBytes
    func collectArtifactBody(sha: String?, mime: String?, localPath: String?, dataUrl: String?) {
      guard store.settings.artifactSyncEnabled, let sha, !sha.isEmpty,
            artifactBodies[sha] == nil else { return }
      var bytes: Data?
      if let localPath, !localPath.isEmpty {
        bytes = try? Data(contentsOf: URL(fileURLWithPath: localPath))
      }
      if bytes == nil, let dataUrl, let comma = dataUrl.firstIndex(of: ",") {
        bytes = Data(base64Encoded: String(dataUrl[dataUrl.index(after: comma)...]))
      }
      if bytes == nil {
        bytes = try? Data(contentsOf: artifactsDir.appendingPathComponent("sync-\(sha)"))
      }
      guard let data = bytes, !data.isEmpty, data.count <= maxFile,
            sha256Hex(data) == sha,
            artifactTotal + data.count <= maxTotal else { return }
      artifactTotal += data.count
      let chunkCount = max(1, (data.count + SYNC_ARTIFACT_CHUNK_BYTES - 1) / SYNC_ARTIFACT_CHUNK_BYTES)
      artifactBodies[sha] = (
        SyncArtifactPayload(
          sha256: sha, mimeType: mime, sizeBytes: Int64(data.count),
          dataBase64: "", chunkCount: chunkCount, chunkBytes: SYNC_ARTIFACT_CHUNK_BYTES),
        data)
    }
    func messagePayload(containerId: String, m: GroupChatMessage) -> SyncMessagePayload {
      let atts: [SyncAttachmentMeta] = (m.attachments ?? []).map { att in
        var sha: String? = att.sha256
        if sha == nil, let comma = att.dataUrl.firstIndex(of: ","),
           let data = Data(base64Encoded: String(att.dataUrl[att.dataUrl.index(after: comma)...])) {
          sha = sha256Hex(data)
        }
        collectArtifactBody(sha: sha, mime: att.mimeType, localPath: att.localPath, dataUrl: att.dataUrl)
        return SyncAttachmentMeta(
          id: att.id, name: att.name, mimeType: att.mimeType,
          sizeBytes: att.sizeBytes.map(Int64.init), sha256: sha,
          kind: att.effectiveKind
        )
      }
      let arts: [SyncArtifactMeta] = (m.artifacts ?? []).map { art in
        collectArtifactBody(sha: art.sha256, mime: art.mimeType, localPath: art.localPath, dataUrl: art.dataUrl)
        return SyncArtifactMeta(
          id: art.id, kind: art.kind, url: art.url, mimeType: art.mimeType,
          sizeBytes: art.sizeBytes.map(Int64.init), sha256: art.sha256,
          createdAtMs: art.createdAtMs, name: art.name, saveError: art.saveError
        )
      }
      let inFlight = ["queued", "sending", "streaming", "waiting_approval"].contains(m.status)
      return SyncMessagePayload(
        groupId: containerId, id: m.id, role: m.role, sender: m.sender,
        senderName: m.senderName, content: m.content, createdAtMs: m.createdAtMs,
        status: inFlight ? "error" : m.status, targets: m.targets,
        error: inFlight ? "在其他设备执行中/待授权，未同步执行状态" : m.error,
        channel: m.channel, attachments: atts, quote: m.quote, artifacts: arts,
        model: m.model
      )
    }
    for g in store.groupChats where g.syncToOtherDevices {
      let gp = SyncGroupPayload(
        id: g.id, name: g.name, members: g.members, createdAtMs: g.createdAtMs,
        sharedContext: g.sharedContext, sharedSkills: g.sharedSkills,
        memberRoles: g.memberRoles, workflowMode: g.workflowMode,
        maxRelayHops: g.maxRelayHops, threadBindings: g.threadBindings,
        protocolSessions: g.protocolSessions, protocolTopicEpoch: g.protocolTopicEpoch,
        brief: g.brief, briefAcks: g.briefAcks, memberModels: g.memberModels,
        memoryIsolated: g.memoryIsolated
      )
      out["group:\(g.id)"] = ("group", encodeJson(gp))
      for m in g.messages {
        out["message:\(g.id):\(m.id)"] = ("message", encodeJson(messagePayload(containerId: g.id, m: m)))
      }
    }
    for chat in store.directChats where chat.syncToOtherDevices {
      let dp = SyncDirectChatPayload(
        id: chat.id, member: chat.member, title: chat.title,
        createdAtMs: chat.createdAtMs, updatedAtMs: chat.updatedAtMs,
        model: chat.model, memoryIsolated: chat.memoryIsolated)
      out["directChat:\(chat.id)"] = ("directChat", encodeJson(dp))
      for m in chat.messages {
        out["directMessage:\(chat.id):\(m.id)"] =
          ("directMessage", encodeJson(messagePayload(containerId: chat.id, m: m)))
      }
    }
    let sp = SyncSettingsPayload(
      theme: store.settings.theme,
      protocolGroupEnabled: store.settings.protocolGroupEnabled,
      notificationsEnabled: store.settings.desktopNotifications,
      quickPrompts: store.quickPrompts
    )
    out["settings:global"] = ("settings", encodeJson(sp))
    for (sha, entry) in artifactBodies {
      out["artifact:\(sha)"] = ("artifact", encodeJson(entry.meta))
      // Hash dedupe: one chunk set per body, shared by every reference.
      for index in 0..<entry.meta.chunkCount {
        let start = index * SYNC_ARTIFACT_CHUNK_BYTES
        let end = min(start + SYNC_ARTIFACT_CHUNK_BYTES, entry.data.count)
        let chunk = entry.data.subdata(in: start..<end)
        let payload = SyncArtifactChunkPayload(
          sha256: sha, index: index, chunkCount: entry.meta.chunkCount,
          sizeBytes: Int64(entry.data.count), chunkSha256: sha256Hex(chunk),
          dataBase64: chunk.base64EncodedString())
        out["artifactChunk:\(sha):\(index)"] = ("artifactChunk", encodeJson(payload))
      }
    }
    // Memory backups: ciphertext records sync as-is (passphrase-derived
    // encryption, see MemoryBackup.swift); pruning/deleting a record
    // locally turns into a tombstone via stampLocal.
    for backup in store.memoryBackups {
      out["memoryBackup:\(backup.id)"] = ("memoryBackup", encodeJson(backup))
    }
    return out
  }

  static func kindOf(_ recordId: String) -> String {
    String(recordId.split(separator: ":", maxSplits: 1).first ?? "unknown")
  }

  /// Record-id prefixes frozen by local-only chats (1.13.8): their
  /// previously synced records stay as placeholders so turning sync
  /// off does NOT tombstone (delete) the other device's copy, unless
  /// the user explicitly chose remoteCopyDeletePending.
  static func frozenRecordPrefixes(store: MuseStoreFile) -> [String] {
    var out: [String] = []
    for g in store.groupChats where !g.syncToOtherDevices && !g.remoteCopyDeletePending {
      out.append("group:\(g.id)")
      out.append("message:\(g.id):")
    }
    for c in store.directChats where !c.syncToOtherDevices && !c.remoteCopyDeletePending {
      out.append("directChat:\(c.id)")
      out.append("directMessage:\(c.id):")
    }
    return out
  }

  static func stampLocal(
    payloads: [String: (kind: String, payloadJson: String)],
    sync: SyncState, nowMs: Int64,
    frozenPrefixes: [String] = []
  ) -> (records: [SyncRecord], sync: SyncState) {
    var sync = sync
    var records: [SyncRecord] = []
    for recordId in payloads.keys.sorted() {
      let (kind, payloadJson) = payloads[recordId]!
      let sha = sha256Hex(Data(payloadJson.utf8))
      if let known = sync.known[recordId], !known.deleted, known.payloadSha256 == sha {
        records.append(SyncRecord(
          recordId: recordId, kind: kind, syncUpdatedAtMs: known.syncUpdatedAtMs,
          syncDeviceId: known.syncDeviceId, syncSeq: known.syncSeq,
          deleted: false, payloadJson: payloadJson, payloadSha256: sha
        ))
      } else {
        sync.seq += 1
        records.append(SyncRecord(
          recordId: recordId, kind: kind, syncUpdatedAtMs: nowMs,
          syncDeviceId: sync.deviceId, syncSeq: sync.seq,
          deleted: false, payloadJson: payloadJson, payloadSha256: sha
        ))
      }
    }
    for (recordId, known) in sync.known where payloads[recordId] == nil {
      if frozenPrefixes.contains(where: { recordId == $0 || recordId.hasPrefix($0) }) {
        // Local-only chat: keep the remote copy untouched (placeholder).
        records.append(SyncRecord(
          recordId: recordId, kind: kindOf(recordId), syncUpdatedAtMs: known.syncUpdatedAtMs,
          syncDeviceId: known.syncDeviceId, syncSeq: known.syncSeq,
          deleted: known.deleted, payloadJson: "", payloadSha256: known.payloadSha256
        ))
        continue
      }
      if recordId.hasPrefix("artifact:") || recordId.hasPrefix("artifactChunk:") {
        // Opt-in bodies: switch off / body unavailable must not delete remotely.
        records.append(SyncRecord(
          recordId: recordId, kind: kindOf(recordId), syncUpdatedAtMs: known.syncUpdatedAtMs,
          syncDeviceId: known.syncDeviceId, syncSeq: known.syncSeq,
          deleted: known.deleted, payloadJson: "", payloadSha256: known.payloadSha256
        ))
        continue
      }
      if known.deleted {
        if nowMs - known.syncUpdatedAtMs <= SYNC_TOMBSTONE_TTL_MS {
          records.append(SyncRecord(
            recordId: recordId, kind: kindOf(recordId), syncUpdatedAtMs: known.syncUpdatedAtMs,
            syncDeviceId: known.syncDeviceId, syncSeq: known.syncSeq,
            deleted: true, payloadJson: "", payloadSha256: ""
          ))
        }
      } else {
        sync.seq += 1
        records.append(SyncRecord(
          recordId: recordId, kind: kindOf(recordId), syncUpdatedAtMs: nowMs,
          syncDeviceId: sync.deviceId, syncSeq: sync.seq,
          deleted: true, payloadJson: "", payloadSha256: ""
        ))
      }
    }
    return (records, sync)
  }

  // MARK: merge

  struct MergeOutcome {
    var winners: [String: SyncRecord]
    var toApply: [SyncRecord]
    var toPush: [SyncRecord]
    var conflicts: [SyncConflictCopy]
  }

  private static func compareStamp(_ a: SyncRecord, _ b: SyncRecord) -> Int {
    if a.syncUpdatedAtMs != b.syncUpdatedAtMs { return a.syncUpdatedAtMs < b.syncUpdatedAtMs ? -1 : 1 }
    if a.syncDeviceId != b.syncDeviceId { return a.syncDeviceId < b.syncDeviceId ? -1 : 1 }
    if a.syncSeq != b.syncSeq { return a.syncSeq < b.syncSeq ? -1 : 1 }
    if a.payloadSha256 != b.payloadSha256 { return a.payloadSha256 < b.payloadSha256 ? -1 : 1 }
    return 0
  }

  static func merge(
    local: [SyncRecord], remote: [SyncRecord], sync: SyncState, nowMs: Int64
  ) -> MergeOutcome {
    let localById = Dictionary(uniqueKeysWithValues: local.map { ($0.recordId, $0) })
    let remoteById = Dictionary(uniqueKeysWithValues: remote.map { ($0.recordId, $0) })
    var winners: [String: SyncRecord] = [:]
    var toApply: [SyncRecord] = []
    var toPush: [SyncRecord] = []
    var conflicts: [SyncConflictCopy] = []
    for recordId in Set(localById.keys).union(remoteById.keys) {
      let l = localById[recordId]
      let r = remoteById[recordId]
      // Placeholder = frozen local record (artifact bodies, local-only
      // chats): never pushed, never applied over, remote copy kept.
      let localIsPlaceholder = l != nil && l!.payloadJson.isEmpty && !l!.deleted
      if l == nil, let r {
        winners[recordId] = r; toApply.append(r)
      } else if r == nil, let l {
        winners[recordId] = l
        if !localIsPlaceholder { toPush.append(l) }
      } else if let l, let r {
        if l.payloadSha256 == r.payloadSha256 && l.deleted == r.deleted {
          winners[recordId] = compareStamp(l, r) >= 0 ? l : r
        } else if localIsPlaceholder {
          winners[recordId] = r
        } else {
          let known = sync.known[recordId]
          let localDirty = known == nil || known!.payloadSha256 != l.payloadSha256 || known!.deleted != l.deleted
          let remoteChanged = known == nil || known!.payloadSha256 != r.payloadSha256 || known!.deleted != r.deleted
          // First pairing: first-synced side is the baseline.
          let localWins = known != nil && compareStamp(l, r) >= 0
          let winner = localWins ? l : r
          let loser = localWins ? r : l
          winners[recordId] = winner
          if localDirty && remoteChanged {
            conflicts.append(SyncConflictCopy(
              recordId: recordId, keptDeviceId: winner.syncDeviceId,
              discardedDeviceId: loser.syncDeviceId,
              discardedPayloadJson: loser.payloadJson,
              discardedDeleted: loser.deleted, atMs: nowMs
            ))
          }
          if localWins { toPush.append(l) } else { toApply.append(r) }
        }
      }
    }
    return MergeOutcome(winners: winners, toApply: toApply, toPush: toPush, conflicts: conflicts)
  }

  // MARK: apply remote winners to store

  static func applyRecords(
    store: MuseStoreFile, records: [SyncRecord], artifactsDir: URL
  ) -> MuseStoreFile {
    applyRecordsWithWarnings(store: store, records: records, artifactsDir: artifactsDir).store
  }

  /// P1: artifact bodies reassemble from chunk shards with metadata
  /// consistency checks; problems surface as warnings, never silent.
  static func applyRecordsWithWarnings(
    store: MuseStoreFile, records: [SyncRecord], artifactsDir: URL
  ) -> (store: MuseStoreFile, warnings: [String]) {
    var store = store
    var warnings: [String] = []
    try? FileManager.default.createDirectory(at: artifactsDir, withIntermediateDirectories: true)
    func writeBody(_ sha: String, _ data: Data) {
      let dest = artifactsDir.appendingPathComponent("sync-\(sha)")
      try? data.write(to: dest, options: .atomic)
      try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: dest.path)
    }
    // Legacy inline bodies + metadata records.
    var artifactMetas: [String: SyncArtifactPayload] = [:]
    for rec in records where rec.kind == "artifact" && !rec.deleted {
      guard let body = try? JSONDecoder().decode(
        SyncArtifactPayload.self, from: Data(rec.payloadJson.utf8)) else {
        warnings.append("产物元数据损坏，已跳过一条")
        continue
      }
      artifactMetas[body.sha256] = body
      if !body.dataBase64.isEmpty {
        guard let data = Data(base64Encoded: body.dataBase64),
              data.count <= SYNC_ARTIFACT_MAX_BYTES, sha256Hex(data) == body.sha256 else {
          warnings.append("产物本体校验失败（旧格式），已跳过")
          continue
        }
        writeBody(body.sha256, data)
      }
    }
    // Chunk shards: cache parts, reassemble when complete.
    let chunkDir = artifactsDir.appendingPathComponent("artifact-chunks", isDirectory: true)
    var touchedShas = Set<String>()
    for rec in records where rec.kind == "artifactChunk" && !rec.deleted {
      guard let chunk = try? JSONDecoder().decode(
        SyncArtifactChunkPayload.self, from: Data(rec.payloadJson.utf8)),
        chunk.index >= 0, chunk.chunkCount > 0, chunk.index < chunk.chunkCount,
        let data = Data(base64Encoded: chunk.dataBase64),
        data.count <= SYNC_ARTIFACT_CHUNK_BYTES,
        sha256Hex(data) == chunk.chunkSha256 else {
        warnings.append("产物分片校验失败，已跳过一片")
        continue
      }
      try? FileManager.default.createDirectory(at: chunkDir, withIntermediateDirectories: true)
      let part = chunkDir.appendingPathComponent("\(chunk.sha256)-\(chunk.index).part")
      try? data.write(to: part, options: .atomic)
      try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: part.path)
      // Persist chunk-set metadata beside parts for later rounds.
      let metaUrl = chunkDir.appendingPathComponent("\(chunk.sha256).meta")
      let metaJson = "{\"chunkCount\":\(chunk.chunkCount),\"sizeBytes\":\(chunk.sizeBytes)}"
      try? Data(metaJson.utf8).write(to: metaUrl, options: .atomic)
      touchedShas.insert(chunk.sha256)
    }
    for sha in touchedShas {
      let metaUrl = chunkDir.appendingPathComponent("\(sha).meta")
      var chunkCount = artifactMetas[sha]?.chunkCount ?? 0
      var sizeBytes = artifactMetas[sha]?.sizeBytes ?? 0
      if chunkCount == 0,
         let raw = try? Data(contentsOf: metaUrl),
         let obj = try? JSONSerialization.jsonObject(with: raw) as? [String: Any] {
        chunkCount = (obj["chunkCount"] as? NSNumber)?.intValue ?? 0
        sizeBytes = (obj["sizeBytes"] as? NSNumber)?.int64Value ?? 0
      }
      guard chunkCount > 0 else { continue }
      var assembled = Data()
      var complete = true
      for index in 0..<chunkCount {
        let part = chunkDir.appendingPathComponent("\(sha)-\(index).part")
        guard let data = try? Data(contentsOf: part) else { complete = false; break }
        assembled.append(data)
      }
      if !complete {
        warnings.append("产物分片不完整，待下次同步补齐（\(String(sha.prefix(8)))…）")
        continue
      }
      if sizeBytes > 0, Int64(assembled.count) != sizeBytes {
        warnings.append("产物分片大小与元数据不一致，已拒绝重组")
        continue
      }
      guard assembled.count <= SYNC_ARTIFACT_MAX_BYTES, sha256Hex(assembled) == sha else {
        warnings.append("产物重组后哈希校验失败，已拒绝")
        continue
      }
      writeBody(sha, assembled)
      for index in 0..<chunkCount {
        try? FileManager.default.removeItem(
          at: chunkDir.appendingPathComponent("\(sha)-\(index).part"))
      }
      try? FileManager.default.removeItem(at: metaUrl)
    }
    func artifactDataUrl(_ sha: String?, _ mime: String?) -> String? {
      guard let sha, !sha.isEmpty else { return nil }
      let f = artifactsDir.appendingPathComponent("sync-\(sha)")
      guard let data = try? Data(contentsOf: f), data.count <= 1_500_000 else { return nil }
      return "data:\(mime ?? "image/png");base64,\(data.base64EncodedString())"
    }
    func artifactLocalPath(_ sha: String?) -> String? {
      guard let sha, !sha.isEmpty else { return nil }
      let f = artifactsDir.appendingPathComponent("sync-\(sha)")
      return FileManager.default.fileExists(atPath: f.path) ? f.path : nil
    }
    func buildSyncedMessage(_ p: SyncMessagePayload, existing: GroupChatMessage?) -> GroupChatMessage {
                var msg = GroupChatMessage(
          id: p.id, role: p.role, sender: p.sender, senderName: p.senderName,
          content: p.content, createdAtMs: p.createdAtMs, status: p.status,
          targets: p.targets, error: p.error, stageLabel: nil, hopDepth: nil, autoRoutedChannel: nil,
          attachments: p.attachments.isEmpty ? nil : p.attachments.map { att in
            let old = existing?.attachments?.first(where: { $0.id == att.id })
            return GroupChatAttachment(
              id: att.id, name: att.name ?? old?.name ?? "",
              mimeType: att.mimeType,
              dataUrl: artifactDataUrl(att.sha256, att.mimeType) ?? old?.dataUrl ?? "",
              sizeBytes: att.sizeBytes.map(Int.init) ?? old?.sizeBytes,
              kind: att.kind ?? old?.kind,
              localPath: artifactLocalPath(att.sha256) ?? old?.localPath,
              sha256: att.sha256 ?? old?.sha256
            )
          },
          quote: p.quote,
          artifacts: p.artifacts.isEmpty ? nil : p.artifacts.map { art in
            let old = existing?.artifacts?.first(where: { $0.id == art.id })
            // Metadata consistency: synced body size must match meta.
            var localPath: String? = artifactLocalPath(art.sha256) ?? old?.localPath
            var saveError = art.saveError ?? old?.saveError
            if let lp = localPath, let metaSize = art.sizeBytes, metaSize > 0,
               let attrs = try? FileManager.default.attributesOfItem(atPath: lp),
               let actual = (attrs[.size] as? NSNumber)?.int64Value,
               actual != metaSize {
              saveError = "同步产物大小与元数据不一致（元数据 \(metaSize)B，实际 \(actual)B）"
              localPath = nil
            }
            return GroupArtifact(
              id: art.id, kind: art.kind, url: art.url,
              localPath: localPath,
              dataUrl: artifactDataUrl(art.sha256, art.mimeType) ?? old?.dataUrl,
              mimeType: art.mimeType,
              sizeBytes: art.sizeBytes.map(Int.init) ?? old?.sizeBytes,
              sha256: art.sha256, createdAtMs: art.createdAtMs,
              name: art.name ?? old?.name, saveError: saveError
            )
          },
          channel: p.channel, protocolApproval: nil
        )
        msg.model = p.model ?? existing?.model
        if msg.attachments == nil { msg.attachments = existing?.attachments }
        if msg.artifacts == nil { msg.artifacts = existing?.artifacts }
        return msg
    }
    var accountOrder: [String: Int] = [:]
    let ordered = records.sorted { a, b in
      func rank(_ k: String) -> Int {
        switch k {
        case "account": return 0
        case "group": return 1
        case "directChat": return 1
        case "directMessage": return 3
        case "settings": return 2
        case "message": return 3
        case "memoryBackup": return 4
        default: return 5
        }
      }
      return rank(a.kind) < rank(b.kind)
    }
    // 1.13.8: never apply remote records onto a local-only chat —
    // its history stays exactly as this device left it.
    let localOnlyGroupIds = Set(store.groupChats.filter { !$0.syncToOtherDevices }.map(\.id))
    let localOnlyDirectIds = Set(store.directChats.filter { !$0.syncToOtherDevices }.map(\.id))
    for rec in ordered {
      let recParts = rec.recordId.split(separator: ":", maxSplits: 2).map(String.init)
      if (rec.kind == "group" || rec.kind == "message"),
         recParts.count >= 2, localOnlyGroupIds.contains(recParts[1]) { continue }
      if (rec.kind == "directChat" || rec.kind == "directMessage"),
         recParts.count >= 2, localOnlyDirectIds.contains(recParts[1]) { continue }
      switch rec.kind {
      case "account":
        let id = String(rec.recordId.dropFirst("account:".count))
        if rec.deleted {
          store.accounts.removeAll { $0.id == id }
        } else if let p = try? JSONDecoder().decode(
          SyncAccountPayload.self, from: Data(rec.payloadJson.utf8)) {
          accountOrder[p.id] = p.order
          if let idx = store.accounts.firstIndex(where: { $0.id == p.id }) {
            store.accounts[idx].alias = p.alias
            store.accounts[idx].email = p.email
            store.accounts[idx].note = p.note
            store.accounts[idx].tags = p.tags
            store.accounts[idx].pinned = p.pinned
            store.accounts[idx].timezone = p.timezone
            store.accounts[idx].proxyUrl = p.proxyUrl
            store.accounts[idx].createdAtMs = p.createdAtMs
            store.accounts[idx].protocolEnabled = p.protocolEnabled
          } else {
            store.accounts.append(MuseAccountRecord(
              id: p.id, alias: p.alias, email: p.email, displayName: nil,
              note: p.note, createdAtMs: p.createdAtMs, autoAlias: false,
              proxyUrl: p.proxyUrl, timezone: p.timezone, avatarUrl: nil,
              quotaText: nil, quotaPercent: nil, quotaDetail: nil,
              // Login state never syncs: log in on this device.
              authState: "unknown", cookieExpiresAtMs: nil, cookieSessionOnly: false,
              lastSyncedAtMs: nil, pinned: p.pinned, tags: p.tags,
              emailLocked: false, protocolEnabled: p.protocolEnabled
            ))
          }
        }
      case "group":
        let id = String(rec.recordId.dropFirst("group:".count))
        if rec.deleted {
          store.groupChats.removeAll { $0.id == id }
        } else if let p = try? JSONDecoder().decode(
          SyncGroupPayload.self, from: Data(rec.payloadJson.utf8)) {
          let existing = store.groupChats.first(where: { $0.id == p.id })
          let merged = GroupChatRecord(
            id: p.id, name: p.name, members: p.members, createdAtMs: p.createdAtMs,
            messages: existing?.messages ?? [],
            sharedContext: p.sharedContext, sharedSkills: p.sharedSkills,
            memberRoles: p.memberRoles, workflowMode: p.workflowMode,
            maxRelayHops: p.maxRelayHops, threadBindings: p.threadBindings,
            contextDelivery: existing?.contextDelivery ?? [],
            protocolSessions: p.protocolSessions,
            protocolTopicEpoch: p.protocolTopicEpoch
          )
          var mergedWithBrief = merged
          mergedWithBrief.memoryIsolated = p.memoryIsolated
          mergedWithBrief.syncToOtherDevices = existing?.syncToOtherDevices ?? true
          mergedWithBrief.remoteCopyDeletePending = existing?.remoteCopyDeletePending ?? false
          mergedWithBrief.brief = p.brief ?? existing?.brief
          mergedWithBrief.briefAcks = p.briefAcks.isEmpty ? (existing?.briefAcks ?? []) : p.briefAcks
          mergedWithBrief.memberModels = p.memberModels.isEmpty ? (existing?.memberModels ?? []) : p.memberModels
          let mergedFinal = mergedWithBrief
          if let idx = store.groupChats.firstIndex(where: { $0.id == p.id }) {
            store.groupChats[idx] = mergedFinal
          } else {
            store.groupChats.append(mergedFinal)
          }
        }
      case "message":
        let parts = rec.recordId.split(separator: ":", maxSplits: 2).map(String.init)
        guard parts.count == 3 else { continue }
        let groupId = parts[1]
        let messageId = parts[2]
        if rec.deleted {
          for gi in store.groupChats.indices where store.groupChats[gi].id == groupId {
            store.groupChats[gi].messages.removeAll { $0.id == messageId }
          }
        } else if let p = try? JSONDecoder().decode(
          SyncMessagePayload.self, from: Data(rec.payloadJson.utf8)) {
          if !store.groupChats.contains(where: { $0.id == groupId }) {
            store.groupChats.append(GroupChatRecord(
              id: groupId, name: groupId, members: [], createdAtMs: p.createdAtMs,
              messages: [], sharedContext: "", sharedSkills: [], memberRoles: [],
              workflowMode: "parallel", maxRelayHops: 2, threadBindings: []
            ))
          }
          guard let gi = store.groupChats.firstIndex(where: { $0.id == groupId }) else { continue }
          let existing = store.groupChats[gi].messages.first(where: { $0.id == messageId })
          let msg = buildSyncedMessage(p, existing: existing)
          if let mi = store.groupChats[gi].messages.firstIndex(where: { $0.id == messageId }) {
            store.groupChats[gi].messages[mi] = msg
          } else {
            store.groupChats[gi].messages.append(msg)
          }
          store.groupChats[gi].messages.sort { $0.createdAtMs < $1.createdAtMs }
        }
        case "directChat":
        let id = String(rec.recordId.dropFirst("directChat:".count))
        if rec.deleted {
          store.directChats.removeAll { $0.id == id }
          if store.activeDirectChatId == id { store.activeDirectChatId = nil }
        } else if let p = try? JSONDecoder().decode(
          SyncDirectChatPayload.self, from: Data(rec.payloadJson.utf8)) {
          if let idx = store.directChats.firstIndex(where: { $0.id == p.id }) {
            store.directChats[idx].member = p.member
            store.directChats[idx].title = p.title
            store.directChats[idx].updatedAtMs = p.updatedAtMs
            store.directChats[idx].model = p.model ?? store.directChats[idx].model
            store.directChats[idx].memoryIsolated = p.memoryIsolated
          } else {
            var rec0 = DirectChatRecord(
              id: p.id, member: p.member, title: p.title,
              createdAtMs: p.createdAtMs, updatedAtMs: p.updatedAtMs,
              model: p.model, messages: [])
            rec0.memoryIsolated = p.memoryIsolated
            store.directChats.append(rec0)
          }
        }
      case "directMessage":
        let parts = rec.recordId.split(separator: ":", maxSplits: 2).map(String.init)
        guard parts.count == 3 else { continue }
        let chatId = parts[1]
        let messageId = parts[2]
        if rec.deleted {
          for ci in store.directChats.indices where store.directChats[ci].id == chatId {
            store.directChats[ci].messages.removeAll { $0.id == messageId }
          }
        } else if let p = try? JSONDecoder().decode(
          SyncMessagePayload.self, from: Data(rec.payloadJson.utf8)),
          let ci = store.directChats.firstIndex(where: { $0.id == chatId }) {
          let existing = store.directChats[ci].messages.first(where: { $0.id == messageId })
          let msg = buildSyncedMessage(p, existing: existing)
          if let mi = store.directChats[ci].messages.firstIndex(where: { $0.id == messageId }) {
            store.directChats[ci].messages[mi] = msg
          } else {
            store.directChats[ci].messages.append(msg)
          }
          store.directChats[ci].messages.sort { $0.createdAtMs < $1.createdAtMs }
        }
      case "settings":
        if !rec.deleted, let p = try? JSONDecoder().decode(
          SyncSettingsPayload.self, from: Data(rec.payloadJson.utf8)) {
          store.settings.theme = p.theme
          store.settings.protocolGroupEnabled = p.protocolGroupEnabled
          store.settings.desktopNotifications = p.notificationsEnabled
          if !p.quickPrompts.isEmpty { store.quickPrompts = p.quickPrompts }
        }
      case "memoryBackup":
        let id = String(rec.recordId.dropFirst("memoryBackup:".count))
        if rec.deleted {
          store.memoryBackups.removeAll { $0.id == id }
        } else if let backup = try? JSONDecoder().decode(
          MemoryBackupRecord.self, from: Data(rec.payloadJson.utf8)),
          backup.id == id, !backup.encryptedSnapshot.isEmpty {
          if let idx = store.memoryBackups.firstIndex(where: { $0.id == id }) {
            store.memoryBackups[idx] = backup
          } else {
            store.memoryBackups.append(backup)
          }
        }
      default:
        break
      }
    }
    if !accountOrder.isEmpty {
      store.accounts.sort {
        (accountOrder[$0.id] ?? Int.max) < (accountOrder[$1.id] ?? Int.max)
      }
    }
    store.memoryBackups.sort { $0.createdAtMs > $1.createdAtMs }
    return (store, warnings)
  }

  // MARK: session crypto

  final class SessionCipher {
    let salt: Data
    let iterations: Int
    private let key: SymmetricKey

    init(passphrase: String, salt: Data, iterations: Int) throws {
      self.salt = salt
      self.iterations = iterations
      self.key = try pbkdf2Sha256(
        password: passphrase.trimmingCharacters(in: .whitespacesAndNewlines),
        salt: salt, iterations: iterations
      )
    }

    func encryptJson(_ json: String) throws -> Data {
      let nonce = AES.GCM.Nonce()
      let sealed = try AES.GCM.seal(Data(json.utf8), using: key, nonce: nonce)
      let env = EncryptedBackupEnvelope(
        format: SYNC_FORMAT, kdf: "pbkdf2-sha256", iterations: iterations,
        salt: salt.base64EncodedString(), iv: Data(nonce).base64EncodedString(),
        tag: sealed.tag.base64EncodedString(),
        ciphertext: sealed.ciphertext.base64EncodedString(),
        exportedAtMs: nowMs(),
        summary: .init(accountCount: 0, cookieAccountCount: 0, groupCount: 0, skillCount: 0, pluginCount: 0)
      )
      let enc = JSONEncoder()
      enc.outputFormatting = [.sortedKeys]
      return try enc.encode(env)
    }

    func decryptToJson(_ raw: Data) throws -> String {
      guard let env = try? JSONDecoder().decode(EncryptedBackupEnvelope.self, from: raw) else {
        throw AppError("同步文件格式无效")
      }
      guard env.format == SYNC_FORMAT else {
        throw AppError("不支持的同步文件格式：\(env.format)")
      }
      guard let iv = Data(base64Encoded: env.iv),
            let tag = Data(base64Encoded: env.tag),
            let ct = Data(base64Encoded: env.ciphertext) else {
        throw AppError("同步文件数据损坏")
      }
      do {
        let box = try AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv), ciphertext: ct, tag: tag)
        let plain = try AES.GCM.open(box, using: key)
        return String(data: plain, encoding: .utf8) ?? ""
      } catch {
        throw AppError("口令错误或同步文件已损坏（本地数据未改动）")
      }
    }
  }

  static func envelopeHeader(_ raw: Data) throws -> EncryptedBackupEnvelope {
    guard let env = try? JSONDecoder().decode(EncryptedBackupEnvelope.self, from: raw) else {
      throw AppError("同步文件格式无效")
    }
    return env
  }

  // MARK: WebDAV sync

  /// One bidirectional sync round. Returns the merged store (remote winners
  /// applied + updated bookkeeping) and a result summary; the caller
  /// persists. Wrong passphrase throws before anything is applied/pushed.
  static func syncViaWebDav(
    store: MuseStoreFile, cfg: WebDavConfig, passphrase: String,
    artifactsDir: URL, forceReset: Bool = false, nowMs: Int64 = nowMs()
  ) async throws -> (store: MuseStoreFile, result: SyncResultInfo) {
    try requireSyncPassphrase(passphrase)
    var sync = ensureDeviceId(store.syncState)
    let payloads = derivePayloads(store: store, artifactsDir: artifactsDir)
    let (localRecords, stamped) = stampLocal(
      payloads: payloads, sync: sync, nowMs: nowMs,
      frozenPrefixes: frozenRecordPrefixes(store: store))
    sync = stamped
    let manifestPath = "\(SYNC_REMOTE_DIR)/\(SYNC_MANIFEST_NAME)"
    var downloaded: Int64 = 0
    var uploaded: Int64 = 0

    let remoteManifestRaw = forceReset ? nil : try await webDavSyncGet(cfg, relativePath: manifestPath)
    let cipher: SessionCipher
    let remoteManifest: SyncManifest
    if let raw = remoteManifestRaw {
      downloaded += Int64(raw.count)
      let header = try envelopeHeader(raw)
      guard header.format == SYNC_FORMAT else {
        throw AppError("远端同步文件格式不支持：\(header.format)")
      }
      guard let salt = Data(base64Encoded: header.salt) else {
        throw AppError("远端同步文件损坏（salt 无效），本地数据未改动")
      }
      cipher = try SessionCipher(passphrase: passphrase, salt: salt, iterations: header.iterations)
      let manifestJson = try cipher.decryptToJson(raw)
      remoteManifest = try JSONDecoder().decode(SyncManifest.self, from: Data(manifestJson.utf8))
    } else {
      cipher = try SessionCipher(
        passphrase: passphrase, salt: generateRandomBytes(16),
        iterations: SYNC_PBKDF2_ITERATIONS
      )
      remoteManifest = SyncManifest(version: 2, updatedAtMs: 0, entries: [])
    }

    let localById = Dictionary(uniqueKeysWithValues: localRecords.map { ($0.recordId, $0) })
    var remoteRecords: [SyncRecord] = []
    var pulledShards = 0
    for entry in remoteManifest.entries {
      if let local = localById[entry.recordId],
         local.payloadSha256 == entry.payloadSha256, local.deleted == entry.deleted {
        remoteRecords.append(SyncRecord(
          recordId: entry.recordId, kind: entry.kind,
          syncUpdatedAtMs: entry.syncUpdatedAtMs, syncDeviceId: entry.syncDeviceId,
          syncSeq: entry.syncSeq, deleted: entry.deleted,
          payloadJson: local.payloadJson, payloadSha256: entry.payloadSha256
        ))
        continue
      }
      guard let raw = try await webDavSyncGet(
        cfg, relativePath: "\(SYNC_REMOTE_DIR)/shards/\(entry.shard)") else {
        throw AppError("远端同步分片缺失（\(entry.kind)），已中止且本地未改动")
      }
      downloaded += Int64(raw.count)
      pulledShards += 1
      let recJson = try cipher.decryptToJson(raw)
      let rec = try JSONDecoder().decode(SyncRecord.self, from: Data(recJson.utf8))
      guard rec.recordId == entry.recordId else {
        throw AppError("远端同步分片与清单不一致，已中止")
      }
      if !rec.deleted && !rec.payloadJson.isEmpty {
        guard sha256Hex(Data(rec.payloadJson.utf8)) == rec.payloadSha256 else {
          throw AppError("远端同步分片校验失败，已中止且本地未改动")
        }
      }
      remoteRecords.append(rec)
    }

    let outcome = merge(local: localRecords, remote: remoteRecords, sync: sync, nowMs: nowMs)
    let applied = applyRecordsWithWarnings(store: store, records: outcome.toApply, artifactsDir: artifactsDir)
    var nextStore = applied.store

    if !outcome.toPush.isEmpty || remoteManifestRaw == nil {
      try await webDavSyncMkcol(cfg, relativePath: SYNC_REMOTE_DIR)
      try await webDavSyncMkcol(cfg, relativePath: "\(SYNC_REMOTE_DIR)/shards")
    }
    var entrySizes: [String: Int64] = [:]
    for e in remoteManifest.entries { entrySizes[e.recordId] = e.sizeBytes }
    for rec in outcome.toPush {
      let body = try cipher.encryptJson(encodeJson(rec))
      try await webDavSyncPut(
        cfg, relativePath: "\(SYNC_REMOTE_DIR)/shards/\(shardName(rec.recordId))", body: body)
      uploaded += Int64(body.count)
      entrySizes[rec.recordId] = Int64(body.count)
    }
    let entries = outcome.winners.values
      .filter { !(($0.kind == "artifact" || $0.kind == "artifactChunk") && $0.payloadJson.isEmpty && !$0.deleted && entrySizes[$0.recordId] == nil) }
      .map { rec in
        SyncManifestEntry(
          recordId: rec.recordId, kind: rec.kind, shard: shardName(rec.recordId),
          syncUpdatedAtMs: rec.syncUpdatedAtMs, syncDeviceId: rec.syncDeviceId,
          syncSeq: rec.syncSeq, deleted: rec.deleted,
          payloadSha256: rec.payloadSha256, sizeBytes: entrySizes[rec.recordId] ?? 0
        )
      }
      .sorted { $0.recordId < $1.recordId }
    let manifestBody = try cipher.encryptJson(encodeJson(
      SyncManifest(version: 2, updatedAtMs: nowMs, entries: entries)))
    try await webDavSyncPut(cfg, relativePath: manifestPath, body: manifestBody)
    uploaded += Int64(manifestBody.count)

    var summary = "同步完成：上传 \(outcome.toPush.count) 条、下载 \(pulledShards) 条、应用 \(outcome.toApply.count) 条"
    if !applied.warnings.isEmpty {
      summary += "；产物警告：\(applied.warnings.joined(separator: "；"))"
    }
    if !outcome.conflicts.isEmpty {
      summary += "、冲突 \(outcome.conflicts.count) 条（副本已保留）"
    }
    sync.lastSyncAtMs = nowMs
    sync.lastStatus = "ok"
    sync.lastError = ""
    sync.lastSummary = summary
    sync.known = outcome.winners.mapValues { rec in
      SyncKnownEntry(
        payloadSha256: rec.payloadSha256, syncUpdatedAtMs: rec.syncUpdatedAtMs,
        syncDeviceId: rec.syncDeviceId, syncSeq: rec.syncSeq, deleted: rec.deleted
      )
    }
    sync.conflicts = Array((sync.conflicts + outcome.conflicts).suffix(50))
    sync.log = Array((sync.log + ["\(nowMs) \(summary) ↑\(uploaded)B ↓\(downloaded)B"]).suffix(50))
    nextStore.syncState = sync
    return (nextStore, SyncResultInfo(
      pushedShards: outcome.toPush.count, pulledShards: pulledShards,
      appliedRecords: outcome.toApply.count, conflictCount: outcome.conflicts.count,
      uploadedBytes: uploaded, downloadedBytes: downloaded, summary: summary
    ))
  }

  // MARK: manual package export / import

  static func exportPackage(
    store: MuseStoreFile, passphrase: String, artifactsDir: URL
  ) throws -> Data {
    try requireSyncPassphrase(passphrase)
    let sync = ensureDeviceId(store.syncState)
    let (records, _) = stampLocal(
      payloads: derivePayloads(store: store, artifactsDir: artifactsDir),
      sync: sync, nowMs: nowMs(),
      frozenPrefixes: frozenRecordPrefixes(store: store)
    )
    let pkg = SyncPackage(
      version: 2, exportedAtMs: nowMs(), deviceId: sync.deviceId,
      records: records.filter { !($0.payloadJson.isEmpty && !$0.deleted) }
    )
    let cipher = try SessionCipher(
      passphrase: passphrase, salt: generateRandomBytes(16),
      iterations: SYNC_PBKDF2_ITERATIONS
    )
    return try cipher.encryptJson(encodeJson(pkg))
  }

  static func importPackage(
    store: MuseStoreFile, raw: Data, passphrase: String,
    artifactsDir: URL, nowMs: Int64 = nowMs()
  ) throws -> (store: MuseStoreFile, result: SyncResultInfo) {
    try requireSyncPassphrase(passphrase)
    let header = try envelopeHeader(raw)
    guard header.format == SYNC_FORMAT else {
      throw AppError("这不是增量同步包（.musesync）；旧 .musebackup 请用「导入并增量合并」")
    }
    guard let salt = Data(base64Encoded: header.salt) else {
      throw AppError("同步包损坏（salt 无效），本地数据未改动")
    }
    let cipher = try SessionCipher(passphrase: passphrase, salt: salt, iterations: header.iterations)
    let pkg = try JSONDecoder().decode(
      SyncPackage.self, from: Data(try cipher.decryptToJson(raw).utf8))
    var sync = ensureDeviceId(store.syncState)
    let (localRecords, stamped) = stampLocal(
      payloads: derivePayloads(store: store, artifactsDir: artifactsDir),
      sync: sync, nowMs: nowMs,
      frozenPrefixes: frozenRecordPrefixes(store: store)
    )
    sync = stamped
    let outcome = merge(local: localRecords, remote: pkg.records, sync: sync, nowMs: nowMs)
    let applied = applyRecordsWithWarnings(store: store, records: outcome.toApply, artifactsDir: artifactsDir)
    var nextStore = applied.store
    var summary = "同步包导入：应用 \(outcome.toApply.count) 条"
    if !applied.warnings.isEmpty {
      summary += "；产物警告：\(applied.warnings.joined(separator: "；"))"
    }
    if !outcome.conflicts.isEmpty {
      summary += "、冲突 \(outcome.conflicts.count) 条（副本已保留）"
    }
    sync.lastSyncAtMs = nowMs
    sync.lastStatus = "ok"
    sync.lastError = ""
    sync.lastSummary = summary
    sync.known = outcome.winners.mapValues { rec in
      SyncKnownEntry(
        payloadSha256: rec.payloadSha256, syncUpdatedAtMs: rec.syncUpdatedAtMs,
        syncDeviceId: rec.syncDeviceId, syncSeq: rec.syncSeq, deleted: rec.deleted
      )
    }
    sync.conflicts = Array((sync.conflicts + outcome.conflicts).suffix(50))
    sync.log = Array((sync.log + ["\(nowMs) \(summary)（手动包）"]).suffix(50))
    nextStore.syncState = sync
    return (nextStore, SyncResultInfo(
      pushedShards: 0, pulledShards: pkg.records.count,
      appliedRecords: outcome.toApply.count, conflictCount: outcome.conflicts.count,
      uploadedBytes: 0, downloadedBytes: Int64(raw.count), summary: summary
    ))
  }
}
