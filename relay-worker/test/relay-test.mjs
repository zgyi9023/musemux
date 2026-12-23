// Relay verification: node test/relay-test.mjs https://musemux-relay.<sub>.workers.dev
import { createHash, randomBytes } from "node:crypto";

const base = (process.argv[2] || "").replace(/\/$/, "");
if (!base) { console.error("usage: relay-test.mjs <https://...>"); process.exit(2); }
const wsBase = base.replace(/^https:/, "wss:").replace(/^http:/, "ws:");
const room = randomBytes(16).toString("hex");
const room2 = randomBytes(16).toString("hex");
const hostToken = randomBytes(32).toString("hex");
const device = randomBytes(16).toString("base64url");
const deviceToken = randomBytes(32).toString("base64url");
let pass = 0, fail = 0;
const check = (name, ok, extra = "") => {
  console.log(`${ok ? "PASS" : "FAIL"} ${name}${extra ? " " + extra : ""}`);
  ok ? pass++ : fail++;
};
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function connect(path, protocols) {
  const ws = new WebSocket(wsBase + path, protocols);
  ws.inbox = [];
  ws.waiters = [];
  ws.addEventListener("message", (ev) => {
    let msg; try { msg = JSON.parse(ev.data); } catch { msg = { raw: ev.data }; }
    ws.inbox.push(msg);
    ws.waiters = ws.waiters.filter((w) => !w(msg));
  });
  ws.opened = new Promise((res, rej) => {
    ws.addEventListener("open", () => res(true), { once: true });
    ws.addEventListener("error", () => rej(new Error("ws error")), { once: true });
  });
  ws.waitFor = (pred, timeout = 5000) => new Promise((resolve) => {
    const hit = ws.inbox.find(pred);
    if (hit) return resolve(hit);
    const timer = setTimeout(() => resolve(null), timeout);
    ws.waiters.push((msg) => {
      if (pred(msg)) { clearTimeout(timer); resolve(msg); return true; }
      return false;
    });
  });
  return ws;
}

// 1. health
const health = await (await fetch(base + "/healthz")).json();
check("healthz", health.ok === true && health.service === "muse-switcher-relay", JSON.stringify(health));

// 2. host offline: client in empty room gets host_offline
const lonely = connect(`/ws?room=${room2}&role=client`);
await lonely.opened;
const pres = await lonely.waitFor((m) => m.type === "presence");
check("presence hostOnline=false", pres && pres.hostOnline === false);
lonely.send(JSON.stringify({ v: 1, type: "e2ee", id: "x1", iv: "AA==", ct: "AA==" }));
const off = await lonely.waitFor((m) => m.type === "error" && m.message === "host_offline");
check("host_offline error", !!off && off.id === "x1");
lonely.close();

// 3. host + legacy client same room forwarding both ways
const host = connect(`/ws?room=${room}&role=host`, [`muse-host.${hostToken}`]);
await host.opened;
const client = connect(`/ws?room=${room}&role=client`);
await client.opened;
const cp = await client.waitFor((m) => m.type === "presence");
check("presence hostOnline=true", cp && cp.hostOnline === true);
client.send(JSON.stringify({ v: 1, type: "e2ee", id: "c1", iv: "aXY=", ct: "Y3Q=" }));
const gotByHost = await host.waitFor((m) => m.id === "c1");
check("client->host forward", !!gotByHost && gotByHost.ct === "Y3Q=");
host.send(JSON.stringify({ v: 1, type: "e2ee", id: "c1", iv: "aXY=", ct: "cmVzcA==" }));
const gotByClient = await client.waitFor((m) => m.id === "c1" && m.ct === "cmVzcA==");
check("host->client broadcast (legacy)", !!gotByClient);

// 4. different room isolation
const other = connect(`/ws?room=${room2}&role=client`);
await other.opened;
await sleep(300);
check("room isolation", !other.inbox.some((m) => m.id === "c1"));
other.close();

// 5. pending device isolation: pair frames pass, e2ee rejected
const pending = connect(`/ws?room=${room}&role=client&device=${device}`);
await pending.opened;
pending.send(JSON.stringify({ v: 2, type: "pair", id: "p1", phase: "hello" }));
check("pending pair frame forwarded", !!(await host.waitFor((m) => m.id === "p1")));
pending.send(JSON.stringify({ v: 2, type: "e2ee2", id: "p2", iv: "AA==", ct: "AA==" }));
const rej = await pending.waitFor((m) => m.type === "error" && m.message === "unpaired_forbidden");
check("pending e2ee2 rejected", !!rej && rej.id === "p2");

// 6. host allow + promote, then directed unicast only to that device
const tokenHash = createHash("sha256").update(deviceToken).digest("hex");
host.send(JSON.stringify({ type: "relay-control", op: "allow", device, tokenHash, id: "ctl1" }));
check("relay-ack allow", !!(await host.waitFor((m) => m.type === "relay-ack" && m.id === "ctl1")));
host.send(JSON.stringify({ type: "relay-control", op: "promote", device, id: "ctl2" }));
await host.waitFor((m) => m.type === "relay-ack" && m.id === "ctl2");
pending.send(JSON.stringify({ v: 2, type: "e2ee2", id: "p3", iv: "AA==", ct: "AA==" }));
check("promoted device e2ee2 forwarded", !!(await host.waitFor((m) => m.id === "p3")));
host.send(JSON.stringify({ v: 2, type: "e2ee2", id: "p3", to: device, iv: "AA==", ct: "dW5p" }));
check("unicast to device", !!(await pending.waitFor((m) => m.id === "p3" && m.ct === "dW5p")));
await sleep(300);
check("unicast not broadcast to legacy client", !client.inbox.some((m) => m.ct === "dW5p"));

// 7. revoke kicks socket; reconnect with same token now 403 (no open)
host.send(JSON.stringify({ type: "relay-control", op: "revoke", device, id: "ctl3" }));
await host.waitFor((m) => m.type === "relay-ack" && m.id === "ctl3");
const kicked = await pending.waitFor((m) => m.type === "error" && m.message === "kicked", 3000);
check("revoke kicks device", !!kicked);
const retry = connect(`/ws?room=${room}&role=client&device=${device}`, [`musemux.auth.${deviceToken}`]);
let retryOpened = false;
try { await Promise.race([retry.opened, sleep(3000).then(() => { throw new Error("timeout"); })]); retryOpened = true; } catch {}
// After revoke the allow entry is gone, so the socket may open as *pending*
// (pairing-only). It must not be paired: e2ee2 must be rejected.
if (retryOpened) {
  retry.send(JSON.stringify({ v: 2, type: "e2ee2", id: "p4", iv: "AA==", ct: "AA==" }));
  const r = await retry.waitFor((m) => m.type === "error" && m.message === "unpaired_forbidden", 3000);
  check("revoked token no longer paired (pending isolation)", !!r);
  retry.close();
} else {
  check("revoked token rejected at upgrade", true);
}

// 8. wrong host token rejected
const badHost = connect(`/ws?room=${room}&role=host`, [`muse-host.${randomBytes(32).toString("hex")}`]);
let badOpened = false;
try { await Promise.race([badHost.opened, sleep(3000).then(() => { throw new Error("timeout"); })]); badOpened = true; } catch {}
check("wrong host token rejected", !badOpened);

for (const ws of [host, client, pending]) { try { ws.close(); } catch {} }
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
