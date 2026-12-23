/**
 * MuseMux E2EE WebSocket Relay (Cloudflare Worker + Durable Objects)
 *
 * Open source, ships with MuseMux (relay-worker/). The relay only forwards
 * opaque end-to-end-encrypted frames between the desktop host and mobile
 * clients inside the same `roomId` Durable Object. It never sees plaintext,
 * conversation content, account info, or cookies. Spec: docs/remote-relay.md
 *
 * v2 (existing, unchanged wire behaviour):
 *   - GET /health -> { ok, service:"muse-switcher-relay", version, authHeader }
 *   - WS  /ws?room=<id>&role=host|client
 *   - Host auth: Authorization: Bearer <hostToken> (or Sec-WebSocket-Protocol:
 *     muse-host.<token>, or legacy ?token=). First host claim binds the
 *     SHA-256 hash of its token to the room (TOFU); later hosts must match.
 *   - Frames: { v:1, type:"e2ee", id, iv, ct } forwarded opaquely;
 *     { type:"ping" } -> { type:"pong", hostOnline, clients, ts };
 *     presence broadcasts; host_offline errors; 512 KiB frame cap; rate limit.
 *
 * v3 additions (all backward compatible; legacy PWA clients that connect
 * without `device` behave exactly as before):
 *   - GET /healthz alias of /health.
 *   - Optional &device=<deviceId> on client connections (bound devices).
 *     A device registered by the host (relay-control allow) must present its
 *     per-device relay token (Authorization: Bearer, or Sec-WebSocket-Protocol:
 *     musemux.auth.<token>) or the upgrade is rejected 403.
 *   - Unregistered ("pending") device connections are isolated: they may only
 *     send { type:"pair" } handshake frames to the host, max 2 per room,
 *     180 s lifetime. Their e2ee/e2ee2 frames are rejected unpaired_forbidden.
 *   - Directed routing: a host frame with "to":"<deviceId>" is delivered only
 *     to that device's socket; without `to` it broadcasts as before.
 *   - Host-only control frames { type:"relay-control", op, device, tokenHash? }
 *     with op = allow | revoke | promote | kick. Never forwarded to clients.
 */

const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization",
};

const MAX_FRAME_BYTES = 512 * 1024;
const MAX_CLIENTS_PER_ROOM = 16;
const MAX_PENDING_PER_ROOM = 2;
const PENDING_TTL_MS = 180_000;
const RATE_WINDOW_MS = 10_000;
const RATE_MAX_FRAMES = 180;
const DEVICE_RE = /^[A-Za-z0-9_-]{16,64}$/;
const TOKEN_RE = /^[A-Za-z0-9_-]{32,128}$/;
const HASH_RE = /^[0-9a-f]{64}$/;

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...CORS_HEADERS },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }
    if (url.pathname === "/health" || url.pathname === "/healthz" || url.pathname === "/") {
      return json({
        ok: true,
        service: "muse-switcher-relay",
        version: 3,
        authHeader: true,
        deviceBinding: true,
      });
    }
    if (url.pathname === "/ws") {
      const room = (url.searchParams.get("room") || "").trim();
      const role = (url.searchParams.get("role") || "client").trim();
      const device = (url.searchParams.get("device") || "").trim();
      if (!/^[a-zA-Z0-9_-]{12,64}$/.test(room)) {
        return new Response("Invalid room id", { status: 400, headers: CORS_HEADERS });
      }
      if (role !== "host" && role !== "client") {
        return new Response("Invalid role", { status: 400, headers: CORS_HEADERS });
      }
      if (device && !DEVICE_RE.test(device)) {
        return new Response("Invalid device id", { status: 400, headers: CORS_HEADERS });
      }
      if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
        return new Response("Expected WebSocket upgrade", { status: 426, headers: CORS_HEADERS });
      }
      const id = env.RELAY_ROOM.idFromName(room);
      const stub = env.RELAY_ROOM.get(id);
      return stub.fetch(request);
    }
    return new Response("Not Found", { status: 404, headers: CORS_HEADERS });
  },
};

function constantTimeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

async function sha256Hex(str) {
  const bytes = new TextEncoder().encode(str);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
}

/** Bearer token from Authorization header or a Sec-WebSocket-Protocol entry. */
function extractToken(request, protoPrefixes) {
  const authHeader = (request.headers.get("Authorization") || "").trim();
  if (authHeader.toLowerCase().startsWith("bearer ")) {
    return { token: authHeader.slice(7).trim(), selectedProto: null };
  }
  const protoHeader = (request.headers.get("Sec-WebSocket-Protocol") || "").trim();
  if (protoHeader) {
    const parts = protoHeader.split(",").map((s) => s.trim());
    for (const prefix of protoPrefixes) {
      const hit = parts.find((p) => p.startsWith(prefix));
      if (hit) return { token: hit.slice(prefix.length), selectedProto: hit };
    }
  }
  return { token: "", selectedProto: null };
}

export class RelayRoom {
  constructor(state) {
    this.state = state;
    this.rateCounters = new WeakMap();
  }

  attachment(ws) {
    try {
      return ws.deserializeAttachment() || {};
    } catch (_) {
      return {};
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    const role = url.searchParams.get("role") === "host" ? "host" : "client";
    const device = (url.searchParams.get("device") || "").trim();
    let selectedProto = null;
    let paired = role === "host"; // host / legacy client: no pending isolation

    if (role === "host") {
      // Authenticate desktop host registration (persisting SHA-256 hash of
      // host token in DO storage). Accepts Authorization: Bearer <token>,
      // Sec-WebSocket-Protocol: muse-host.<token>, or legacy ?token=
      const got = extractToken(request, ["muse-host."]);
      let token = got.token;
      selectedProto = got.selectedProto;
      if (!token) token = (url.searchParams.get("token") || "").trim();
      if (token.length < 16 || token.length > 128 || !/^[a-zA-Z0-9_-]+$/.test(token)) {
        return new Response("Forbidden: host token required", { status: 403, headers: CORS_HEADERS });
      }
      const tokenHash = await sha256Hex(token);
      const storedHash = await this.state.storage.get("hostTokenHash");
      if (storedHash) {
        if (!constantTimeEqual(tokenHash, storedHash)) {
          return new Response("Forbidden: invalid host token", { status: 403, headers: CORS_HEADERS });
        }
      } else {
        await this.state.storage.put("hostTokenHash", tokenHash);
      }
    } else {
      const existingClients = this.state.getWebSockets("client");
      if (existingClients.length >= MAX_CLIENTS_PER_ROOM) {
        return new Response("Too many client connections in room", { status: 429, headers: CORS_HEADERS });
      }
      if (device) {
        const allowHash = await this.state.storage.get(`allow:${device}`);
        if (allowHash) {
          const got = extractToken(request, ["musemux.auth."]);
          selectedProto = got.selectedProto;
          if (!TOKEN_RE.test(got.token) ||
              !constantTimeEqual(await sha256Hex(got.token), allowHash)) {
            return new Response("Forbidden: invalid device token", { status: 403, headers: CORS_HEADERS });
          }
          paired = true;
        } else {
          paired = false; // pending pairing connection, isolated below
          const pending = existingClients.filter((ws) => {
            const a = this.attachment(ws);
            return a.device && !a.paired && a.device !== device;
          });
          if (pending.length >= MAX_PENDING_PER_ROOM) {
            return new Response("Too many pending pairing connections", { status: 429, headers: CORS_HEADERS });
          }
        }
      }
    }

    const pair = new WebSocketPair();
    const [clientSide, serverSide] = Object.values(pair);

    // Replace stale sockets: authenticated host reconnect, or same device.
    if (role === "host") {
      for (const oldHost of this.state.getWebSockets("host")) {
        try { oldHost.close(1000, "replaced_by_new_host"); } catch (_) {}
      }
    } else if (device) {
      for (const old of this.state.getWebSockets("client")) {
        if (this.attachment(old).device === device) {
          try { old.close(4001, "replaced"); } catch (_) {}
        }
      }
    }

    this.state.acceptWebSocket(serverSide, [role]);
    serverSide.serializeAttachment({
      role,
      device: device || null,
      paired,
      connectedAt: Date.now(),
    });

    const hosts = this.state.getWebSockets("host");
    const clients = this.state.getWebSockets("client");

    this.safeSend(serverSide, {
      type: "presence",
      hostOnline: hosts.length > 0,
      clients: clients.length,
    });
    if (role === "host") {
      for (const c of clients) {
        this.safeSend(c, { type: "presence", hostOnline: true, clients: clients.length });
      }
    } else {
      for (const h of hosts) {
        this.safeSend(h, { type: "presence", hostOnline: true, clients: clients.length });
      }
    }

    const upgradeHeaders = selectedProto ? { "Sec-WebSocket-Protocol": selectedProto } : undefined;
    return new Response(null, { status: 101, webSocket: clientSide, headers: upgradeHeaders });
  }

  async webSocketMessage(ws, message) {
    const byteLen =
      typeof message === "string"
        ? message.length * 2
        : message && typeof message.byteLength === "number"
          ? message.byteLength
          : 0;
    if (byteLen > MAX_FRAME_BYTES * 2) {
      this.safeSend(ws, { type: "error", message: "frame_too_large" });
      return;
    }
    const raw = typeof message === "string" ? message : new TextDecoder().decode(message);
    if (raw.length > MAX_FRAME_BYTES) {
      this.safeSend(ws, { type: "error", message: "frame_too_large" });
      return;
    }

    const now = Date.now();
    let bucket = this.rateCounters.get(ws);
    if (!bucket || now - bucket.start > RATE_WINDOW_MS) {
      bucket = { start: now, count: 0 };
      this.rateCounters.set(ws, bucket);
    }
    bucket.count += 1;
    if (bucket.count > RATE_MAX_FRAMES) {
      this.safeSend(ws, { type: "error", message: "rate_limited" });
      return;
    }

    let parsed = null;
    try {
      parsed = JSON.parse(raw);
    } catch (_) {
      return;
    }

    const tags = this.state.getTags(ws);
    const role = tags.includes("host") ? "host" : "client";
    const att = this.attachment(ws);
    const hosts = this.state.getWebSockets("host");
    const clients = this.state.getWebSockets("client");

    if (parsed && parsed.type === "ping") {
      this.safeSend(ws, {
        type: "pong",
        hostOnline: hosts.length > 0,
        clients: clients.length,
        ts: Date.now(),
      });
      return;
    }

    // Host-only device-binding control; never forwarded.
    if (parsed && parsed.type === "relay-control") {
      if (role !== "host") {
        this.safeSend(ws, { type: "error", id: parsed.id || null, message: "forbidden" });
        return;
      }
      await this.handleControl(ws, parsed);
      return;
    }

    // Pending (unregistered device) isolation: pairing handshake only.
    if (role === "client" && att.device && !att.paired) {
      if (now - (att.connectedAt || now) > PENDING_TTL_MS) {
        this.safeSend(ws, { type: "error", id: parsed?.id || null, message: "pairing_timeout" });
        try { ws.close(4008, "pairing_timeout"); } catch (_) {}
        return;
      }
      if (!parsed || parsed.type !== "pair") {
        this.safeSend(ws, { type: "error", id: parsed?.id || null, message: "unpaired_forbidden" });
        return;
      }
    }

    // Forward opaque E2EE envelopes between desktop host and mobile clients.
    if (role === "client") {
      if (hosts.length === 0) {
        this.safeSend(ws, {
          type: "error",
          id: parsed && parsed.id ? parsed.id : null,
          message: "host_offline",
        });
        return;
      }
      for (const h of hosts) {
        try { h.send(raw); } catch (_) {}
      }
    } else {
      // Directed delivery when the host addresses one bound device.
      const to = parsed && typeof parsed.to === "string" ? parsed.to : "";
      const targets = to
        ? clients.filter((c) => this.attachment(c).device === to)
        : clients;
      if (to && targets.length === 0) {
        this.safeSend(ws, { type: "error", id: parsed.id || null, message: "peer_offline" });
        return;
      }
      for (const c of targets) {
        try { c.send(raw); } catch (_) {}
      }
    }
  }

  async handleControl(ws, frame) {
    const device = typeof frame.device === "string" ? frame.device : "";
    if (!DEVICE_RE.test(device)) {
      this.safeSend(ws, { type: "error", id: frame.id || null, message: "bad_frame" });
      return;
    }
    if (frame.op === "allow") {
      if (typeof frame.tokenHash !== "string" || !HASH_RE.test(frame.tokenHash)) {
        this.safeSend(ws, { type: "error", id: frame.id || null, message: "bad_frame" });
        return;
      }
      await this.state.storage.put(`allow:${device}`, frame.tokenHash);
    } else if (frame.op === "revoke" || frame.op === "kick") {
      if (frame.op === "revoke") await this.state.storage.delete(`allow:${device}`);
      for (const c of this.state.getWebSockets("client")) {
        if (this.attachment(c).device === device) {
          this.safeSend(c, { type: "error", message: "kicked" });
          try { c.close(4003, "kicked"); } catch (_) {}
        }
      }
    } else if (frame.op === "promote") {
      // Pairing finished on this live socket: lift pending isolation.
      for (const c of this.state.getWebSockets("client")) {
        const a = this.attachment(c);
        if (a.device === device) c.serializeAttachment({ ...a, paired: true });
      }
    } else {
      this.safeSend(ws, { type: "error", id: frame.id || null, message: "bad_frame" });
      return;
    }
    this.safeSend(ws, { type: "relay-ack", id: frame.id || null, op: frame.op, device });
  }

  async webSocketClose(ws) {
    this.broadcastPresence(ws);
  }

  async webSocketError(ws) {
    this.broadcastPresence(ws);
  }

  broadcastPresence(closingWs) {
    const hosts = this.state.getWebSockets("host").filter((s) => s !== closingWs);
    const clients = this.state.getWebSockets("client").filter((s) => s !== closingWs);
    const payload = { type: "presence", hostOnline: hosts.length > 0, clients: clients.length };
    for (const h of hosts) this.safeSend(h, payload);
    for (const c of clients) this.safeSend(c, payload);
  }

  safeSend(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
    } catch (_) {}
  }
}
