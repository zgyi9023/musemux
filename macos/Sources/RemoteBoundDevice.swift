import CryptoKit
import Foundation
import Security

/// Bound-device remote control (docs/remote-relay.md): Android native app
/// pairs once with a one-time token + SAS confirmation on this Mac, then
/// talks over the public relay in per-session P-256 ECDH / AES-256-GCM
/// `e2ee2` frames with a dispatch-only method whitelist. The legacy
/// symmetric-key PWA channel (`e2ee` v1) is untouched.
///
/// This file holds the pure crypto/encoding layer plus the host identity
/// key (Keychain). Session/pairing state machines live in RelayService.

/// Who is calling `handleRelayRpc`. Bound devices get the §7 whitelist;
/// LAN and legacy relay keep the historical full method set.
/// 1.13.5: `boundDeviceLan` is a registered bound device that reached
/// this Mac over the LAN HTTP server inside an E2E session (same
/// P-256 ECDH + AES-GCM framing as the relay, channel id "lan").
/// It gets the same whitelist and the same signed-decision checks as
/// a relay bound device; plain `.lan` (token-only PWA / unbound
/// phone) still cannot decide confirmation cards.
enum RelayCaller: Sendable, Equatable {
  case lan
  case legacyRelay
  case boundDevice(id: String)
  case boundDeviceLan(id: String)

  var dedupeScope: String {
    switch self {
    case .lan: return "lan"
    case .legacyRelay: return "legacy"
    case .boundDevice(let id), .boundDeviceLan(let id): return id
    }
  }

  /// Registered-device id for bound callers (relay or LAN E2E), else nil.
  var boundDeviceId: String? {
    switch self {
    case .boundDevice(let id), .boundDeviceLan(let id): return id
    case .lan, .legacyRelay: return nil
    }
  }

  var isLanBound: Bool {
    if case .boundDeviceLan = self { return true }
    return false
  }
}

/// Registry mutations RelayService asks AppController to persist. Relay
/// config in the store is the durable copy; RelayService keeps its own
/// in-memory copy in sync and never triggers a full applyConfig restart
/// for these (that would drop the pairing socket mid-handshake).
enum BoundDeviceEvent: Sendable {
  case registered(BoundRelayDevice)
  case seen(deviceId: String, atMs: Int64)
  case pairFailedAttempts(Int)
  case pendingRevokesFlushed
}

enum RemoteCrypto {
  // MARK: base64url (no padding) — identity/ephemeral keys, nonces, sigs

  static func b64urlEncode(_ data: Data) -> String {
    data.base64EncodedString()
      .replacingOccurrences(of: "+", with: "-")
      .replacingOccurrences(of: "/", with: "_")
      .replacingOccurrences(of: "=", with: "")
  }

  static func b64urlDecode(_ str: String) -> Data? {
    var b64 = str.replacingOccurrences(of: "-", with: "+")
      .replacingOccurrences(of: "_", with: "/")
    let rem = b64.count % 4
    if rem == 1 { return nil }
    if rem > 0 { b64 += String(repeating: "=", count: 4 - rem) }
    return Data(base64Encoded: b64)
  }

  static func sha256Hex(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
  }

  static func constantTimeEquals(_ a: Data, _ b: Data) -> Bool {
    guard a.count == b.count, !a.isEmpty else { return false }
    var diff: UInt8 = 0
    for i in 0..<a.count { diff |= a[i] ^ b[i] }
    return diff == 0
  }

  /// deviceId = base64url(SHA256(idPub SPKI DER)[0..<16)) — 22 chars.
  static func deviceId(forIdPubDer der: Data) -> String {
    b64urlEncode(Data(SHA256.hash(data: der).prefix(16)))
  }

  /// hfp = first 16 hex chars of SHA256(host idPub SPKI DER).
  static func fingerprint(forIdPubDer der: Data) -> String {
    String(sha256Hex(der).prefix(16))
  }

  // MARK: manual short code (Crockford base32, 40 bit)

  private static let crockford = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")

  /// 8-char code from HMAC-SHA256(pt, "musemux-manual") first 5 bytes.
  static func manualCode(pairingToken pt: Data) -> String {
    let mac = HMAC<SHA256>.authenticationCode(
      for: Data("musemux-manual".utf8), using: SymmetricKey(data: pt))
    let bytes = Array(mac.prefix(5))
    var bits: UInt64 = 0
    for b in bytes { bits = (bits << 8) | UInt64(b) }
    var out = ""
    for i in 0..<8 {
      let shift = UInt64(35 - i * 5)
      out.append(crockford[Int((bits >> shift) & 0x1f)])
    }
    return out
  }

  static func normalizeManualCode(_ raw: String) -> String {
    raw.uppercased()
      .replacingOccurrences(of: "-", with: "")
      .replacingOccurrences(of: " ", with: "")
      .replacingOccurrences(of: "O", with: "0")
      .replacingOccurrences(of: "I", with: "1")
      .replacingOccurrences(of: "L", with: "1")
  }

  static func groupedManualCode(_ code: String) -> String {
    guard code.count == 8 else { return code }
    let mid = code.index(code.startIndex, offsetBy: 4)
    return "\(code[..<mid])-\(code[mid...])"
  }

  // MARK: handshake transcript / keys / SAS (§6.2–§6.4)

  static func transcript(
    roomId: String, deviceId: String, hostDeviceId: String,
    idPub: String, hostIdPub: String,
    ephPubC: String, ephPubH: String,
    nonceC: String, nonceH: String
  ) -> String {
    ["musemux-remote/v2", roomId, deviceId, hostDeviceId,
     idPub, hostIdPub, ephPubC, ephPubH, nonceC, nonceH].joined(separator: "\n")
  }

  static func sessionKeys(sharedSecret: Data, transcript: String)
    -> (c2h: SymmetricKey, h2c: SymmetricKey)
  {
    let salt = Data(SHA256.hash(data: Data(transcript.utf8)))
    let ikm = SymmetricKey(data: sharedSecret)
    let c2h = HKDF<SHA256>.deriveKey(
      inputKeyMaterial: ikm, salt: salt,
      info: Data("musemux-remote/v2/c2h".utf8), outputByteCount: 32)
    let h2c = HKDF<SHA256>.deriveKey(
      inputKeyMaterial: ikm, salt: salt,
      info: Data("musemux-remote/v2/h2c".utf8), outputByteCount: 32)
    return (c2h, h2c)
  }

  static func sasCode(transcript: String) -> String {
    let digest = SHA256.hash(data: Data(("musemux-remote/v2/sas\n" + transcript).utf8))
    let b = Array(digest.prefix(4))
    let v = (UInt32(b[0]) << 24) | (UInt32(b[1]) << 16) | (UInt32(b[2]) << 8) | UInt32(b[3])
    return String(format: "%06d", v % 1_000_000)
  }

  static func helloSigningString(
    roomId: String, deviceId: String, idPub: String,
    ephPub: String, nonceC: String, ts: Int64
  ) -> String {
    "musemux-remote/v2/hello\n\(roomId)\n\(deviceId)\n\(idPub)\n\(ephPub)\n\(nonceC)\n\(ts)"
  }

  /// Channel id used in place of roomId for LAN-direct E2E sessions
  /// (hello/welcome/transcript/AAD/inner roomId). Relay roomIds are
  /// random hex, so "lan" can never collide with a relay session:
  /// frames and signatures are domain-separated by construction.
  static let lanChannelId = "lan"

  /// LAN decision signature (1.13.5): same fields as the relay decide
  /// string plus a fresh 16-byte nonce the Mac caches, so a captured
  /// decision cannot be replayed even inside the timestamp window.
  static func decideLanSigningString(
    deviceId: String, cardId: String, decision: String,
    clientRequestId: String, nonce: String, ts: Int64
  ) -> String {
    "musemux-remote/v2/decide-lan\n\(deviceId)\n\(cardId)\n\(decision)\n\(clientRequestId)\n\(nonce)\n\(ts)"
  }

  /// 1.13.7 login-sync pull (phone -> Mac, LAN E2E only): the phone
  /// signs a fresh nonce so a captured pull cannot be replayed; the
  /// Mac additionally requires a one-time offer it created after the
  /// user ticked accounts + confirmed on the Mac.
  static func loginSyncPullSigningString(
    deviceId: String, nonce: String, ts: Int64
  ) -> String {
    "musemux-remote/v2/login-sync-pull\n\(deviceId)\n\(nonce)\n\(ts)"
  }

  /// 1.13.7 phone-logout command (Mac -> phone, relay or LAN; carries
  /// no cookie): signed with the host identity key, verified by the
  /// phone against the pinned host public key.
  static func loginSyncLogoutSigningString(
    deviceId: String, commandId: String, accountId: String, requestedAtMs: Int64
  ) -> String {
    "musemux-remote/v2/login-sync-logout\n\(deviceId)\n\(commandId)\n\(accountId)\n\(requestedAtMs)"
  }

  /// 1.13.7 phone ack after executing a logout command.
  static func loginSyncLogoutAckSigningString(
    deviceId: String, commandId: String, accountId: String,
    nonce: String, ts: Int64
  ) -> String {
    "musemux-remote/v2/login-sync-logout-ack\n\(deviceId)\n\(commandId)\n\(accountId)\n\(nonce)\n\(ts)"
  }

  static func welcomeSigningString(
    roomId: String, hostDeviceId: String, hostIdPub: String,
    ephPub: String, nonceH: String, ts: Int64
  ) -> String {
    "musemux-remote/v2/welcome\n\(roomId)\n\(hostDeviceId)\n\(hostIdPub)\n\(ephPub)\n\(nonceH)\n\(ts)"
  }

  /// ptMac = base64url(HMAC-SHA256(pt, "musemux-remote/v2/pt\n…"))
  static func pairingTokenMac(
    pt: Data, roomId: String, deviceId: String, ephPub: String, nonceC: String
  ) -> Data {
    let msg = "musemux-remote/v2/pt\n\(roomId)\n\(deviceId)\n\(ephPub)\n\(nonceC)"
    return Data(HMAC<SHA256>.authenticationCode(
      for: Data(msg.utf8), using: SymmetricKey(data: pt)))
  }

  // MARK: e2ee2 frames (§6.5): iv = 4×0x00 ‖ uint64BE(seq), AAD binds header

  static func frameIv(seq: UInt64) -> Data {
    var iv = Data(count: 4)
    var be = seq.bigEndian
    withUnsafeBytes(of: &be) { iv.append(contentsOf: $0) }
    return iv
  }

  static func frameSeq(fromIv iv: Data) -> UInt64? {
    guard iv.count == 12, iv.prefix(4).allSatisfy({ $0 == 0 }) else { return nil }
    var v: UInt64 = 0
    for b in iv.suffix(8) { v = (v << 8) | UInt64(b) }
    return v
  }

  static func frameAad(roomId: String, from: String, to: String, id: String) -> Data {
    Data("2|\(roomId)|\(from)|\(to)|\(id)".utf8)
  }

  /// Returns (iv, ct) standard-base64 strings; ct = ciphertext ‖ tag.
  static func sealFrame(
    plaintext: Data, key: SymmetricKey, seq: UInt64,
    roomId: String, from: String, to: String, id: String
  ) -> (iv: String, ct: String)? {
    let iv = frameIv(seq: seq)
    guard let nonce = try? AES.GCM.Nonce(data: iv),
          let sealed = try? AES.GCM.seal(
            plaintext, using: key, nonce: nonce,
            authenticating: frameAad(roomId: roomId, from: from, to: to, id: id))
    else { return nil }
    var combined = Data()
    combined.append(sealed.ciphertext)
    combined.append(sealed.tag)
    return (iv.base64EncodedString(), combined.base64EncodedString())
  }

  static func openFrame(
    ivB64: String, ctB64: String, key: SymmetricKey,
    roomId: String, from: String, to: String, id: String
  ) -> (seq: UInt64, plaintext: Data)? {
    guard let iv = Data(base64Encoded: ivB64),
          let seq = frameSeq(fromIv: iv),
          let combined = Data(base64Encoded: ctB64), combined.count > 16,
          let nonce = try? AES.GCM.Nonce(data: iv),
          let box = try? AES.GCM.SealedBox(
            nonce: nonce,
            ciphertext: combined.prefix(combined.count - 16),
            tag: combined.suffix(16)),
          let plain = try? AES.GCM.open(
            box, using: key,
            authenticating: frameAad(roomId: roomId, from: from, to: to, id: id))
    else { return nil }
    return (seq, plain)
  }

  /// §6.6 fixed test vector (HKDF + AES-GCM). Run by --remote-selftest so
  /// a crypto regression fails loudly before any phone is involved.
  static func verifyTestVector() -> Bool {
    func hex(_ s: String) -> Data {
      var d = Data()
      var i = s.startIndex
      while i < s.endIndex {
        let j = s.index(i, offsetBy: 2)
        d.append(UInt8(s[i..<j], radix: 16) ?? 0)
        i = j
      }
      return d
    }
    let ikm = hex("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff")
    let salt = Data(SHA256.hash(data: Data("musemux-test-transcript".utf8)))
    guard sha256Hex(Data("musemux-test-transcript".utf8))
      == "6804202583e50dde64a47b6885aff6a72c1e9c2f0ced472edd77c8951f2dca3f"
    else { return false }
    let key = HKDF<SHA256>.deriveKey(
      inputKeyMaterial: SymmetricKey(data: ikm), salt: salt,
      info: Data("musemux-remote/v2/c2h".utf8), outputByteCount: 32)
    let keyBytes = key.withUnsafeBytes { Data($0) }
    guard keyBytes == hex("6e3b052624b6c7024f113e320ba7eba202ab09f896276462fb5f3207a755e4d2")
    else { return false }
    let plain = Data(
      "{\"id\":\"msg1\",\"method\":\"relay.dispatchMembers\",\"params\":{},\"ts\":1700000000000,\"dir\":\"c2h\",\"roomId\":\"roomtest\",\"seq\":1}".utf8)
    guard let nonce = try? AES.GCM.Nonce(data: frameIv(seq: 1)),
          let sealed = try? AES.GCM.seal(
            plain, using: key, nonce: nonce,
            authenticating: Data("2|roomtest|devtest|host|msg1".utf8))
    else { return false }
    return sealed.ciphertext.base64EncodedString()
        == "ieLzls7Z/tT250h4hqiDiY4HGJgUx/8mEYPsyE0Q4n5u/ZpDiMG2pSkD4rtwclIy7y+PkoJJtzoFRwTq6g9EuyQaSO6oaYjTGtmwAeZ6dJJDDz9+8wr+d2yvIz2m+QQEA8jJ5fNLlZni7uCVRV+dgqtxRGrM"
      && sealed.tag.base64EncodedString() == "+RwuQ7kuGyq8tFay/nTxPg=="
  }
}

/// Host P-256 identity key. Private key lives in the macOS Keychain
/// (generic password, raw representation); it is created lazily the first
/// time the relay is manually enabled — never while remote is off.
/// Resetting relay secrets deletes it, forcing re-pairing (by design).
enum HostIdentityStore {
  private static let service = "com.lucaisgrowing.muse-switcher.remote-host-identity"
  private static let account = "host-p256-v1"

  private static func baseQuery() -> [String: Any] {
    [
      kSecClass as String: kSecClassGenericPassword,
      kSecAttrService as String: service,
      kSecAttrAccount as String: account,
    ]
  }

  /// Load existing identity, or generate + persist a fresh one.
  /// Returns nil only if the Keychain is unavailable/denied; callers must
  /// surface that instead of silently minting a new identity each launch
  /// (which would break every bound device).
  /// Returns (key, errSecSuccess) or (nil, OSStatus) for diagnostics —
  /// e.g. -25308 errSecInteractionNotAllowed when launched outside the
  /// GUI session, or user denial of the Keychain ACL prompt.
  private static var ephemeralKey: P256.Signing.PrivateKey?

  static func loadOrCreate() -> (key: P256.Signing.PrivateKey?, status: OSStatus) {
    // --remote-selftest only (setenv in runRemoteSelfTest): an in-memory
    // identity so headless CI/SSH runs never touch the user's Keychain.
    // Never set in normal launches; not persisted, so bound devices
    // would not survive a restart in this mode by design.
    if getenv("MUSEMUX_EPHEMERAL_HOST_IDENTITY").map({ String(cString: $0) }) == "1" {
      if ephemeralKey == nil { ephemeralKey = P256.Signing.PrivateKey() }
      return (ephemeralKey, errSecSuccess)
    }
    var query = baseQuery()
    query[kSecReturnData as String] = true
    query[kSecMatchLimit as String] = kSecMatchLimitOne
    var item: CFTypeRef?
    let status = SecItemCopyMatching(query as CFDictionary, &item)
    if status == errSecSuccess, let data = item as? Data,
       let key = try? P256.Signing.PrivateKey(rawRepresentation: data) {
      return (key, errSecSuccess)
    }
    guard status == errSecItemNotFound else { return (nil, status) }
    let key = P256.Signing.PrivateKey()
    var add = baseQuery()
    add[kSecValueData as String] = key.rawRepresentation
    add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
    let addStatus = SecItemAdd(add as CFDictionary, nil)
    guard addStatus == errSecSuccess else { return (nil, addStatus) }
    return (key, errSecSuccess)
  }

  static func delete() {
    SecItemDelete(baseQuery() as CFDictionary)
  }
}
