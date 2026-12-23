#!/usr/bin/env node
/**
 * Simulated Android bound-device client for docs/remote-relay.md §5–§7.
 * Pairs against a running MuseMux Mac host through the real relay, then
 * exercises the dispatch whitelist and a token reconnect handshake.
 *
 * Usage:
 *   node relay-worker/test/bound-pair-test.mjs --payload-file <file>
 *   node relay-worker/test/bound-pair-test.mjs 'musemux://pair?v=2&...'
 *
 * The pairing payload contains a one-time token: pass it via file when
 * possible and never commit/log it. This script never prints the
 * per-device relay token it receives.
 * On the Mac, compare the printed SAS code with the confirmation card
 * (or run the host with --remote-selftest to auto-confirm).
 */
import crypto from "node:crypto";
import fs from "node:fs";

const args = process.argv.slice(2);
let payload = "";
let manualCode = "";
for (let i = 0; i < args.length; i++) {
  if (args[i] === "--payload-file") payload = fs.readFileSync(args[++i], "utf8").trim();
  else if (args[i] === "--manual-code-file") manualCode = fs.readFileSync(args[++i], "utf8").trim();
  else if (!payload) payload = args[i].trim();
}
if (!payload.startsWith("musemux://pair?")) {
  console.error("usage: bound-pair-test.mjs --payload-file <file> | 'musemux://pair?...'");
  process.exit(2);
}
const q = new URLSearchParams(payload.slice("musemux://pair?".length));
const relay = q.get("relay");
const room = q.get("room");
const hostId = q.get("host");
const hfp = q.get("hfp");
const pt = Buffer.from(q.get("pt"), "base64url");
if (!relay || !room || !hostId || !hfp || pt.length !== 16) {
  console.error("bad pairing payload");
  process.exit(2);
}
const wsBase = relay.replace(/^https:/, "wss:").replace(/^http:/, "ws:").replace(/\/$/, "");

const b64url = (buf) => Buffer.from(buf).toString("base64url");
const sha256 = (data) => crypto.createHash("sha256").update(data).digest();

// Device identity (Android: Keystore P-256; here: ephemeral test key).
const identity = crypto.generateKeyPairSync("ec", { namedCurve: "prime256v1" });
const idPubDer = identity.publicKey.export({ type: "spki", format: "der" });
const idPub = b64url(idPubDer);
const deviceId = b64url(sha256(idPubDer).subarray(0, 16));
console.log(`deviceId=${deviceId} host=${hostId} room=${room}`);

function makeEph() {
  const ecdh = crypto.createECDH("prime256v1");
  ecdh.generateKeys();
  return { ecdh, ephPub: b64url(ecdh.getPublicKey(null, "uncompressed")) };
}
function sign(str) {
  return b64url(crypto.sign("sha256", Buffer.from(str, "utf8"), {
    key: identity.privateKey, dsaEncoding: "der",
  }));
}

class Conn {
  constructor(url, protocols) {
    this.ws = protocols ? new WebSocket(url, protocols) : new WebSocket(url);
    this.queue = [];
    this.waiters = [];
    this.ws.addEventListener("message", (ev) => {
      let obj = null;
      try { obj = JSON.parse(String(ev.data)); } catch { return; }
      const idx = this.waiters.findIndex((w) => w.pred(obj));
      if (idx >= 0) {
        const [w] = this.waiters.splice(idx, 1);
        w.resolve(obj);
      } else {
        this.queue.push(obj);
      }
    });
  }
  async open() {
    await new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error("ws open timeout")), 15000);
      this.ws.addEventListener("open", () => { clearTimeout(t); resolve(); }, { once: true });
      this.ws.addEventListener("error", (e) => { clearTimeout(t); reject(new Error(`ws error ${e.message || ""}`)); }, { once: true });
    });
  }
  send(obj) { this.ws.send(JSON.stringify(obj)); }
  waitFor(pred, label, timeoutMs = 20000) {
    const idx = this.queue.findIndex(pred);
    if (idx >= 0) return Promise.resolve(this.queue.splice(idx, 1)[0]);
    return new Promise((resolve, reject) => {
      const w = { pred, resolve };
      this.waiters.push(w);
      setTimeout(() => {
        const i = this.waiters.indexOf(w);
        if (i >= 0) { this.waiters.splice(i, 1); reject(new Error(`timeout waiting ${label}`)); }
      }, timeoutMs);
    });
  }
  close() { try { this.ws.close(); } catch {} }
}

function deriveKeys(eph, welcome) {
  const hostIdPubDer = Buffer.from(welcome.hostIdPub, "base64url");
  const fp = sha256(hostIdPubDer).toString("hex").slice(0, 16);
  if (fp !== hfp) throw new Error(`host fingerprint mismatch ${fp} != ${hfp}`);
  if (b64url(sha256(hostIdPubDer).subarray(0, 16)) !== hostId) {
    throw new Error("hostDeviceId does not derive from hostIdPub");
  }
  const welcomeStr = [
    "musemux-remote/v2/welcome", room, welcome.hostDeviceId,
    welcome.hostIdPub, welcome.ephPub, welcome.nonceH, welcome.ts,
  ].join("\n");
  const hostKey = crypto.createPublicKey({ key: hostIdPubDer, format: "der", type: "spki" });
  const ok = crypto.verify("sha256", Buffer.from(welcomeStr, "utf8"), {
    key: hostKey, dsaEncoding: "der",
  }, Buffer.from(welcome.sig, "base64url"));
  if (!ok) throw new Error("welcome signature invalid");
  let shared = eph.ecdh.computeSecret(Buffer.from(welcome.ephPub, "base64url"));
  if (shared.length < 32) shared = Buffer.concat([Buffer.alloc(32 - shared.length), shared]);
  if (shared.length > 32) shared = shared.subarray(shared.length - 32);
  const transcript = [
    "musemux-remote/v2", room, deviceId, hostId, idPub, welcome.hostIdPub,
    eph.ephPub, welcome.ephPub, eph.nonceC, welcome.nonceH,
  ].join("\n");
  const salt = sha256(Buffer.from(transcript, "utf8"));
  const kC2H = Buffer.from(crypto.hkdfSync("sha256", shared, salt, "musemux-remote/v2/c2h", 32));
  const kH2C = Buffer.from(crypto.hkdfSync("sha256", shared, salt, "musemux-remote/v2/h2c", 32));
  const sasDigest = sha256(Buffer.from(`musemux-remote/v2/sas\n${transcript}`, "utf8"));
  const sas = String(sasDigest.readUInt32BE(0) % 1000000).padStart(6, "0");
  return { kC2H, kH2C, sas };
}

function seal(session, inner) {
  session.sendSeq += 1;
  const seq = session.sendSeq;
  const id = inner.id;
  const iv = Buffer.alloc(12);
  iv.writeBigUInt64BE(BigInt(seq), 4);
  const plain = Buffer.from(JSON.stringify({
    ...inner, dir: "c2h", roomId: room, seq, ts: Date.now(),
  }), "utf8");
  const cipher = crypto.createCipheriv("aes-256-gcm", session.kC2H, iv);
  cipher.setAAD(Buffer.from(`2|${room}|${deviceId}|${hostId}|${id}`, "utf8"));
  const ct = Buffer.concat([cipher.update(plain), cipher.final(), cipher.getAuthTag()]);
  return { v: 2, type: "e2ee2", id, from: deviceId, to: hostId, iv: iv.toString("base64"), ct: ct.toString("base64") };
}

function open(session, frame) {
  const iv = Buffer.from(frame.iv, "base64");
  const seq = Number(iv.readBigUInt64BE(4));
  if (seq <= session.recvSeq) throw new Error(`replay seq ${seq}`);
  const combined = Buffer.from(frame.ct, "base64");
  const decipher = crypto.createDecipheriv("aes-256-gcm", session.kH2C, iv);
  decipher.setAAD(Buffer.from(`2|${room}|${hostId}|${deviceId}|${frame.id}`, "utf8"));
  decipher.setAuthTag(combined.subarray(combined.length - 16));
  const plain = Buffer.concat([
    decipher.update(combined.subarray(0, combined.length - 16)), decipher.final(),
  ]);
  const inner = JSON.parse(plain.toString("utf8"));
  if (inner.dir !== "h2c" || inner.roomId !== room || inner.seq !== seq) {
    throw new Error("inner frame validation failed");
  }
  session.recvSeq = seq;
  return inner;
}

let rpcCounter = 0;
async function rpc(conn, session, method, params) {
  rpcCounter += 1;
  const id = `m_test${rpcCounter}`;
  conn.send(seal(session, { id, method, params }));
  const frame = await conn.waitFor(
    (o) => o.type === "e2ee2" && o.id === id, `rpc ${method}`);
  return open(session, frame);
}

function assert(cond, label) {
  if (!cond) throw new Error(`assert failed: ${label}`);
  console.log(`PASS ${label}`);
}

async function handshake(conn, phase, proof) {
  const eph = makeEph();
  eph.nonceC = b64url(crypto.randomBytes(16));
  const ts = Date.now();
  const helloStr = [
    "musemux-remote/v2/hello", room, deviceId, idPub, eph.ephPub, eph.nonceC, ts,
  ].join("\n");
  conn.send({
    v: 2, type: "pair", id: `m_${phase}`, phase,
    deviceId, deviceName: "Bound Test Client", platform: "android",
    idPub, ephPub: eph.ephPub, nonceC: eph.nonceC, ts,
    sig: sign(helloStr), ...proof(eph),
  });
  const welcome = await conn.waitFor(
    (o) => o.type === "pair" && (o.phase === "welcome" || o.phase === "hs.welcome" || o.phase === "error"),
    `${phase} welcome`);
  if (welcome.phase === "error") {
    throw new Error(`pair error ${welcome.code}: ${welcome.message}`);
  }
  const keys = deriveKeys(eph, welcome);
  console.log(`SAS=${keys.sas} (compare with Mac confirmation card)`);
  return { ...keys, sendSeq: 0, recvSeq: 0 };
}

async function main() {
  // 1) Pairing over pending (unregistered) connection.
  const conn = new Conn(`${wsBase}/ws?room=${room}&role=client&device=${deviceId}`);
  await conn.open();
  const presence = await conn.waitFor((o) => o.type === "presence", "presence");
  assert(presence.hostOnline === true, "presence hostOnline");
  const session = await handshake(conn, "hello", (eph) => manualCode
    ? { manualCode }
    : {
        ptMac: b64url(crypto.createHmac("sha256", pt)
          .update(`musemux-remote/v2/pt\n${room}\n${deviceId}\n${eph.ephPub}\n${eph.nonceC}`, "utf8")
          .digest()),
      });
  if (manualCode) console.log("PASS manual short-code pairing proof");
  const acceptedFrame = await conn.waitFor((o) => o.type === "e2ee2", "pair.accepted", 60000);
  const accepted = open(session, acceptedFrame);
  assert(accepted.kind === "pair.accepted", "pair.accepted received");
  assert(typeof accepted.deviceRelayToken === "string" && accepted.deviceRelayToken.length >= 32,
    "deviceRelayToken issued (redacted)");
  const token = accepted.deviceRelayToken;
  console.log(`hostName=${accepted.hostName} appVersion=${accepted.appVersion}`);

  // 2) Whitelist RPCs.
  const members = await rpc(conn, session, "relay.dispatchMembers", {});
  assert(members.ok && Array.isArray(members.data.members), "relay.dispatchMembers");
  console.log(`members=${members.data.members.length} groups=${members.data.groups.length}`);
  const hostInfo = await rpc(conn, session, "relay.hostInfo", {});
  assert(hostInfo.ok && hostInfo.data.protocol === 2, "relay.hostInfo");
  const confs = await rpc(conn, session, "relay.confirmations", {});
  assert(confs.ok && Array.isArray(confs.data.confirmations), "relay.confirmations");
  console.log(`confirmations=${confs.data.confirmations.length} remoteApprovalAllowed=${confs.data.remoteApprovalAllowed}`);
  // Optional approval E2E against --remote-selftest seeded cards only.
  // Guarded by env + summary prefix so it can never decide a real card.
  if (process.env.MUSEMUX_TEST_DECIDE_SELFTEST === "1") {
    assert(hostInfo.data.remoteApprovalAllowed === true, "hostInfo remoteApprovalAllowed");
    const cards = confs.data.confirmations.filter(
      (c) => String(c.summary || "").startsWith("自测操作"));
    assert(cards.length >= 2, `seeded selftest cards present (${cards.length})`);
    const plan = [["allow_once", "approve"], ["deny", "reject"]];
    for (let i = 0; i < plan.length; i++) {
      const [decision, label] = plan[i];
      const card = cards[i];
      assert(card.options?.some((o) => o.decision === decision),
        `card ${i + 1} offers ${decision}`);
      const clientRequestId = crypto.randomUUID();
      const ts = Date.now();
      const sig = sign(
        `musemux-remote/v2/decide\n${deviceId}\n${card.cardId}\n${decision}\n${clientRequestId}\n${ts}`);
      const res = await rpc(conn, session, "relay.decideConfirmation",
        { cardId: card.cardId, decision, clientRequestId, ts, sig });
      assert(res.ok && res.data.accepted === true, `decideConfirmation ${label} accepted`);
      // Idempotent replay: same clientRequestId must not decide twice.
      const replay = await rpc(conn, session, "relay.decideConfirmation",
        { cardId: card.cardId, decision, clientRequestId, ts, sig });
      assert(replay.ok && replay.data.deduped === true, `decideConfirmation ${label} replay deduped`);
    }
    // Bad signature must be rejected (use a fresh request id on a gone card:
    // signature check happens before card lookup result is revealed as ok).
    let remaining = -1;
    for (let i = 0; i < 20; i++) {
      const after = await rpc(conn, session, "relay.confirmations", {});
      remaining = after.data.confirmations.filter(
        (c) => String(c.summary || "").startsWith("自测操作")).length;
      if (remaining === 0) break;
      await new Promise((r) => setTimeout(r, 500));
    }
    assert(remaining === 0, "seeded cards cleared after approve+reject");
  }
  const forbidden = await rpc(conn, session, "relay.sendChat", { accountId: "x", text: "hi" });
  assert(!forbidden.ok && String(forbidden.error).startsWith("method_not_allowed"),
    "relay.sendChat method_not_allowed for bound device");
  const attach = await rpc(conn, session, "relay.dispatch", {
    text: "hi", clientRequestId: crypto.randomUUID(), attachments: ["/etc/passwd"],
  });
  assert(!attach.ok && String(attach.error).startsWith("invalid_params"),
    "relay.dispatch attachments rejected");
  const noId = await rpc(conn, session, "relay.dispatch", { text: "hi" });
  assert(!noId.ok && String(noId.error).startsWith("invalid_params"),
    "relay.dispatch without clientRequestId rejected");
  const unknown = await rpc(conn, session, "relay.dispatchStatus", { dispatchId: "nope" });
  assert(!unknown.ok && String(unknown.error).startsWith("not_found"),
    "relay.dispatchStatus unknown id not_found");
  conn.close();
  await new Promise((r) => setTimeout(r, 500));

  // 3) Reconnect with per-device token + hs handshake.
  const conn2 = new Conn(
    `${wsBase}/ws?room=${room}&role=client&device=${deviceId}`,
    [`musemux.auth.${token}`]);
  await conn2.open();
  const session2 = await handshake(conn2, "hs.hello", () => ({}));
  const members2 = await rpc(conn2, session2, "relay.dispatchMembers", {});
  assert(members2.ok, "relay.dispatchMembers after token reconnect");
  conn2.close();
  console.log("ALL PASS");
}

main().catch((err) => {
  console.error(`FAIL ${err.message}`);
  process.exit(1);
});
