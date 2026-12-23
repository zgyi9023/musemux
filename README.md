<div align="center">

# MuseMux

> **Unofficial**: MuseMux is an unofficial third-party tool, not affiliated with or endorsed by Meta / Muse.
> Forked from [lucaisgrowing/muse-switcher](https://github.com/lucaisgrowing/muse-switcher) (MIT);
> the native-protocol layer derives from [multi-agent-account-manager](https://github.com/ldjx7/multi-agent-account-manager) (Apache-2.0). See LICENSE / LICENSE-APACHE-2.0 / NOTICE.
>
> **Risk**: multi-account use and the native protocol channel are unofficial and may trigger platform risk controls (rate limits, verification, or bans). Use at your own risk. Confirmation cards are never auto-approved.
>
> **Install (macOS)**: ad-hoc signed, not notarized — first launch via right-click → Open, or allow in System Settings. macOS build is arm64 (Apple Silicon), macOS 14+.


**Ultra-Light Native macOS & Windows Workstation for Meta Muse ([muse.ai](https://muse.ai)) & Muse Code**

macOS 14+ Native (~4 MB · Swift 6 + WebKit) · Windows 10/11 Native (~4.5 MB · Rust + Tauri v2) · Android Native (~5 MB · Kotlin + Compose) · Zero Electron

<p>
  <a href="https://github.com/zgyi9023/musemux/releases/latest"><img src="https://img.shields.io/github/v/release/zgyi9023/musemux?style=flat-square&color=0058d6&label=Release" alt="Latest Release" /></a>
  <a href="https://github.com/zgyi9023/musemux/stargazers"><img src="https://img.shields.io/github/stars/zgyi9023/musemux?style=flat-square&color=f59e0b" alt="GitHub Stars" /></a>
  <a href="https://github.com/zgyi9023/musemux/releases"><img src="https://img.shields.io/github/downloads/zgyi9023/musemux/total?style=flat-square&color=10b981&label=Downloads" alt="Downloads" /></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-64748b?style=flat-square" alt="MIT License" /></a>
</p>

<p>
  <strong>English</strong> ·
  <a href="./README.zh-CN.md">简体中文</a> ·
  <a href="./docs/remote-relay.md">Remote Relay Docs</a> ·
  <a href="https://github.com/zgyi9023/musemux/releases/latest">Download</a> ·
  <a href="https://github.com/zgyi9023/musemux/issues">Issues</a>
</p>


</div>

---

## Features

- **Multi-account isolation**: each account has its own WebKit data store; one-click switching, no cross-talk.
- **Quota dashboard**: weekly usage / reset / extra quota for all accounts on one screen; accounts at >=90% (configurable) are flagged and actually avoided when dispatching.
- **Group dispatch over native protocol**: parallel dispatch to @members/@all with commander/review roles; each group maps to a named dedicated session per account, no cross-talk, no duplicate sends (history reconciliation before any retry); DOM fallback with protocol/DOM badge.
- **Confirmation cards suspend, never auto-approve**; quota-aware member swap with labels; versioned team brief; incremental context delivery.
- **Attachments & artifacts**: chunked upload for >2MB files; generated images/videos/files return to the group with size/hash verification.
- **Single chat + external members**: API/CLI members alongside Muse accounts, streaming, synced history, model selector (Muse accounts show disabled "default model" — protocol cannot pick a model).
- **Per-account memory backup**: scheduled encrypted snapshots (10 versions), restore to a new account with merge/overwrite and spot-check questions; no credentials in snapshots.
- **Mac + Android encrypted WebDAV sync** (bring your own NAS): metadata/groups/messages/settings; cookies never sync; conflict copies retained. Auto-sync off by default.
- **Search/export/archive** and a **localhost dispatch API** (127.0.0.1, token auth) for automation.
- Risky features (local proxy, Relay, Shared Vault, plugins, cookie import/export) are retained but **off by default**.

> Verification status: protocol dispatch, attachment/artifact return and the memory-backup loop are verified with real accounts. v1.12.0 remote-host UI + relay pairing were verified on a real phone; v1.12.1 fixes （协作模式/@all/LAN scan) are unit- and emulator-verified, real-device retest pending. Real NAS WebDAV sync is still being verified.

## Feature Overview

| Area | Highlights |
| :--- | :--- |
| **OS-Level Account Isolation** | Dedicated per-account UUID containers (`WKWebsiteDataStore` on macOS / `WebView2 Profile` on Windows), instant `⌘1–9` / `Ctrl+1–9` switching, idle hibernation |
| **Per-Account Auth Proxies** | Dedicated HTTP / SOCKS5 proxies & custom timezones; built-in Windows loopback auth relay (`user:pass` + optional `?front=host:port` chain) with masked UI display |
| **Muse Code Hot-Switch Proxy** | Safe `~/.config/muse/settings.json` manager with 7 built-in presets + local loopback proxy (no plaintext API keys on disk, zero terminal restarts) |
| **Usage & Token Analytics** | Per-account Muse quota deltas / turns / estimated tokens + exact external BYOK token tracking, 14-day trend chart & CSV / JSON export |
| **Mobile Remote (`Muse Relay`, v1.12)** | Android app mirrors the original Switcher shell with live Mac data (accounts/quota/chats/groups) over a self-hosted Cloudflare Workers E2EE relay or LAN/Tailscale direct; bound-device pairing, phone approvals + notifications, keep-alive guide |
| **Shared Vault & Auto-Relay (`v1.9.1`)** | Daily per-account workspace backup (`tasks` / `agents` / `skills` / `soul.md`) to Google Drive / iCloud / OneDrive or WebDAV, cross-account read rules, and emergency quota handoff relay chain |
| **Native Android App (`v1.9.1`)** | Kotlin + Jetpack Compose multi-profile WebView container switcher with `.musebackup` & WebDAV cross-device sync and auto-approval |
| **Multi-Account Group Chat (`v1.9.0`)** | Commander dispatch + 4 scenario templates, image upload & Mermaid SVG diagrams, 1-click 2x shareable long-image PNG, multi-round auto-discussion, stop & quote-reply |
| **Skills, Plugins & Sync** | `SKILL.md` library, safe auto-approval (incl. full tool/network permissions), cross-platform `.musebackup` / WebDAV encrypted sync |

---

## Key Capabilities

### 1. Multi-Account Isolation, Authenticated Proxies & Handoff
- **True Container Isolation**: Cookies, `localStorage`, and `IndexedDB` stay strictly separated per account; supports JSON / Netscape `cookies.txt` / HTTP `Cookie:` import, tags, and pinning.
- **Per-Account Proxies (incl. Windows Loopback Auth Relay)**: Supports `http://`, `socks5://`, and authenticated `socks5://user:pass@host:port` proxies with built-in latency testing and masked credentials.
- **Live Quota Sync & Context Handoff**: Tracks base plan usage, reset dates, and extra quota. Jump to **⚡ Best Quota** in one click, or click **↪ Continue** to carry recent conversation context into a fresh account.

### 2. Muse Code Provider Switcher & Loopback Proxy (`v1.8.0`)
- **Safe Config Management**: Edits `~/.config/muse/settings.json` safely with automatic `.muse-switcher.bak` backup, preserving existing keys like `mcp_servers` and offering 1-click restore to Meta defaults.
- **7 Built-in Presets**: **Local Magpie** (`http://127.0.0.1:3425/v1`, `auth: none`), **OpenRouter**, **Gemini (OpenAI-Compat)**, **OpenAI / GPT**, **Claude (Compat Gateway)**, **DeepSeek**, and **Custom Relay / Local**.
- **Local Loopback Hot-Switch Proxy (`127.0.0.1:18421/v1`)**: Keeps plaintext API keys off disk, switches active providers live without re-exporting `META_API_KEY`, streams responses with zero added buffering, and records exact token usage.

### 3. Usage & Token Analytics Dashboard (`v1.8.0`)
- Filter by **Today / 7 Days / 30 Days / All Time** with a 14-day trend chart and 1-click **CSV / JSON** export.
- **Per-Account Muse Usage**: Logs measured official quota `%` deltas (`+X%`), conversation turns, and text-based estimated tokens (`≈`).
- **External BYOK Usage**: Aggregates requests and input / output / total tokens per provider & model across both **Muse Code** and **Group Chat** APIs.

### 4. Mobile Companion (`Muse Relay`)
Pair your iPhone or Android in 3 seconds via offline QR code and add it to your Home Screen for a full-screen native-like experience:

| Mode | Best For | Setup & Security |
| :--- | :--- | :--- |
| **LAN / Tailscale Direct** | Home / office Wi-Fi or Tailscale | Zero config — scan offline QR · Local direct + random Bearer token |
| **4G/5G E2EE Relay** | Commuting & remote mobile access | 1-min free self-hosted [`relay-worker/`](./relay-worker/README.md) · 256-bit `AES-256-GCM` E2EE, zero server storage |

- Syncs real desktop `muse.ai` chat history and images, includes a one-thumb bottom-sheet account switcher, remote group chat & tool approvals, plus a 3-step live relay health check and deployment error troubleshooter.
- Android native app can instead bind as a dispatch-only device (one-time pairing code + SAS check + Mac confirmation, per-device revocable, P-256 ECDH session keys): remote dispatch/status/nudge only, confirmation cards are view-only on the phone. Spec: [`docs/remote-relay.md`](./docs/remote-relay.md). The legacy PWA QR is equivalent to a password — do not share screenshots of it.

### 5. Multi-Account Group Chat Studio (`v1.9.0`), `SKILL.md` & Encrypted Sync
- **Commander Mode & 4 Scenario Templates**: Combine isolated Muse accounts, OpenAI-compatible APIs (1-click sync from Muse Code providers), and local CLIs (Claude Code / Codex CLI) in **Commander Dispatch** (Plan → Parallel Execute → Final Synthesis), Parallel, Review Pipeline, or A2A Relay modes, with 4 ready-to-use templates (Code Review, Product Brainstorm, Research Debate, Copywriting Studio) and exact check-order Commander selection.
- **Rich Media, Mermaid & One-Click Shareable Long Image**: Paste, drag, or upload up to 4 images per message (with Lightbox preview & PNG save), render Markdown + pure-SVG **Mermaid** diagrams (`flowchart` / `sequenceDiagram` / `stateDiagram` / `pie`), and export crisp **2x Retina PNG long images** (Light/Dark themes + automatic email/API-key redaction).
- **Protocol Channel with DOM Fallback (macOS)**: Group dispatch prefers a bundled Rust protocol sidecar (`protocol-sidecar/`, extracted from ldjx7/multi-agent-account-manager, Apache-2.0 — see `NOTICE`) that sends into a named per-group session (`Switcher群聊·<group>`); cookies and prompts travel over stdin only. Pre-submit failures retry once then fall back to the WebView DOM channel, submitted-but-unconfirmed turns reconcile via history instead of resending, and confirmation cards suspend in the group UI for your decision (never auto-approved). Toggle globally in Settings or per account.
- **Precision Chat Controls**: Instant **Stop Generation** (aborting WebView streams, API calls, and local CLI subprocesses), **2–5 round autonomous multi-round discussion**, and **quote-reply** with targeted `@` follow-ups.
- **`SKILL.md`, Plugins & Cross-Platform Encrypted Sync**: Import/export standard `SKILL.md` files, `/slash` completion, configurable auto-approval (with Prefer Always Allow & Allow All Tool/Network Permissions toggles), plus lossless macOS ↔ Windows sync via `.musebackup` (`PBKDF2-SHA256` + `AES-256-GCM`) or WebDAV.

---

## Download & Build

Download installers from **[GitHub Releases](https://github.com/zgyi9023/musemux/releases/latest)**:

- **macOS 14+ (Apple Silicon)**: `MuseMux-1.12.1-macos-arm64.zip` (+ `.sha256` checksum file; verify before unzipping)
  > Ad-hoc signed, not notarized: first launch via right-click → Open, or allow in System Settings. If Gatekeeper still flags it, run `xattr -cr "/Applications/MuseMux.app"` in Terminal.
- **Android 8.0+ (APK)**: `MuseMux-1.12.1.apk`
  > Same signing key / applicationId as previous releases — install over the old version to keep pairing and data. Remote mode needs your Mac paired (self-hosted relay or LAN direct, see above); local login mode works standalone.
- **Windows**: no prebuilt installer in this release — build from source below.

<details>
<summary>Build from source & run tests</summary>

```bash
# macOS (macOS 14+, Swift 6, Node.js 20+, Rust stable for the protocol sidecar)
npm install
npm run build:app   # Outputs dist/MuseMux.app
npm start           # Build and launch

# Windows (Rust stable, Node.js 20+)
npm install
npm run build:win   # Outputs NSIS setup installer

# Typecheck & unit tests
npm run typecheck
npm test
```

</details>

---

## Community

- **Repository & docs**: [github.com/zgyi9023/musemux](https://github.com/zgyi9023/musemux) · [remote relay spec](./docs/remote-relay.md)
- **Issues & Feature Requests**: [GitHub Issues](https://github.com/zgyi9023/musemux/issues)

---

## License & Star History

MIT License, except `protocol-sidecar/` which is Apache-2.0 (see `NOTICE` and `LICENSE-APACHE-2.0`).

<a href="https://star-history.com/#zgyi9023/musemux&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date" />
 </picture>
</a>

## Support

If MuseMux helps you, consider supporting development via WeChat (optional, no features are gated):

<img src="./assets/wechat-donate.png" alt="WeChat support QR" width="220" />
