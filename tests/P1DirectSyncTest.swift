// P1 direct-chat sync harness: derive/apply round-trip, key never synced.
// Compile with Models+CookieAndCrypto+SyncEngine+MemoryBackup as main.swift.
import Foundation

var failures = 0
func check(_ name: String, _ cond: Bool) {
  print("\(cond ? "PASS" : "FAIL") \(name)")
  if !cond { failures += 1 }
}

let dir = FileManager.default.temporaryDirectory
  .appendingPathComponent("p1-direct-sync-\(UUID().uuidString)", isDirectory: true)
try! FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)

func baseStore() -> MuseStoreFile {
  var s = MuseStoreFile(
    version: 1, accounts: [], lastActiveAccountId: nil, groupChats: [],
    externalAgents: [
      ExternalAgentRecord(
        id: "agent1", kind: "openai_api", name: "Magpie",
        baseUrl: "http://127.0.0.1:9/v1", apiKey: "SECRET-KEY-MUST-NOT-SYNC",
        model: "m1", command: "", args: [], workdir: nil, createdAtMs: 1)
    ],
    skills: [], plugins: [], siteAdapterOverrides: [], settings: defaultSettings())
  var chat = DirectChatRecord(
    id: "chat1", member: MemberKey(kind: "api", id: "agent1"),
    title: "与 Magpie 的单聊", createdAtMs: 100, updatedAtMs: 200,
    model: "model-x", messages: [])
  var reply = GroupChatMessage(
    id: "m2", role: "assistant", sender: MemberKey(kind: "api", id: "agent1"),
    senderName: "Magpie", content: "你好", createdAtMs: 150, status: "done",
    targets: [], error: nil)
  reply.model = "model-x"
  chat.messages = [
    GroupChatMessage(
      id: "m1", role: "user", sender: nil, senderName: "我",
      content: "hi", createdAtMs: 120, status: "done", targets: [], error: nil),
    reply,
  ]
  s.directChats = [chat]
  s.activeDirectChatId = "chat1"
  return s
}

let store = baseStore()
let payloads = SyncEngine.derivePayloads(store: store, artifactsDir: dir)
check("directChat record derived", payloads["directChat:chat1"] != nil)
check("directMessage records derived",
      payloads["directMessage:chat1:m1"] != nil && payloads["directMessage:chat1:m2"] != nil)
let allJson = payloads.values.map(\.payloadJson).joined()
check("api key never in sync payloads", !allJson.contains("SECRET-KEY-MUST-NOT-SYNC"))
check("model remembered in payload", allJson.contains("model-x"))

// Round-trip into an empty store (no external agent configured there).
var empty = MuseStoreFile(
  version: 1, accounts: [], lastActiveAccountId: nil, groupChats: [],
  externalAgents: [], skills: [], plugins: [], siteAdapterOverrides: [],
  settings: defaultSettings())
let records = payloads.map { (id, v) in
  SyncRecord(recordId: id, kind: v.kind, syncUpdatedAtMs: 1000, syncDeviceId: "dev",
             syncSeq: 1, deleted: false, payloadJson: v.payloadJson)
}
let (applied, _) = SyncEngine.applyRecordsWithWarnings(
  store: empty, records: records, artifactsDir: dir)
check("chat restored", applied.directChats.count == 1)
check("messages restored in order",
      applied.directChats.first?.messages.map(\.id) == ["m1", "m2"])
check("message model restored", applied.directChats.first?.messages.last?.model == "model-x")
check("chat model restored", applied.directChats.first?.model == "model-x")
check("member dangles without local agent (explicit, not fabricated)",
      applied.externalAgents.isEmpty
        && applied.directChats.first?.member.id == "agent1")

// Tombstone deletes chat + messages.
let tombstones = records.map {
  SyncRecord(recordId: $0.recordId, kind: $0.kind, syncUpdatedAtMs: 2000,
             syncDeviceId: "dev", syncSeq: 2, deleted: true, payloadJson: $0.payloadJson)
}
var withChat = applied
withChat.activeDirectChatId = "chat1"
let (afterDelete, _) = SyncEngine.applyRecordsWithWarnings(
  store: withChat, records: tombstones, artifactsDir: dir)
check("tombstone removes chat", afterDelete.directChats.isEmpty)
check("tombstone clears active", afterDelete.activeDirectChatId == nil)

print(failures == 0 ? "ALL PASS" : "\(failures) FAILURES")
exit(failures == 0 ? 0 : 1)
