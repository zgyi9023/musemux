# switcher-protocol-sidecar

Group-dispatch protocol channel for Muse Switcher. Bundled into
`Muse Switcher.app/Contents/MacOS/switcher-protocol-sidecar` by
`scripts/build-app.sh` (arm64; see below) and driven by
`macos/Sources/ProtocolChannel.swift`.

## Provenance & license

`src/protocol_muse.rs` and `src/protocol_client.rs` are extracted from
ldjx7/multi-agent-account-manager （叠号） v0.9.10
(commit `cf6084e55084d2885492de0055edfc05bf579550`), Apache-2.0.
`src/storage.rs` holds field-for-field copies of four upstream data
structures; `providers/extensions/platform/proxy_bridge` are minimal
stubs. Integration modifications are marked in place. See the repo
root `NOTICE` and `LICENSE-APACHE-2.0`. The rest of Muse Switcher is
MIT (repo root `LICENSE`).

## Interface

Cookies and the prompt travel over **stdin only** (JSON envelope
`{"cookies":[...],"prompt":"...","marker":"..."}`; a bare cookie array
is accepted for the old PoC drivers). Nothing credential-bearing goes
through argv/env/disk/log. stdout is one JSON line with
`kind` in `ok|needs_approval|needs_auth|fallback`; exit codes are
0/10/11/12 respectively (1 other failure, 2 usage, 3 stdin/cookie).
stderr carries `CHECKPOINT {"submitted":...,"node_id":...}` and
`PROGRESS <base64 partial reply>` markers. Media URLs are never
printed; with `--media-out-dir`, reply media is saved to disk and only
kind/mime/size/sha256/path are reported.

Subcommands: `send` (repeatable `--attach`, `--media-out-dir`),
`pending-approvals`, `approve-resume`, `history-check`
(`--marker` and/or `--node-id`), `ensure-session`.

Approvals are never auto-approved here: `send` passes
`auto_approve=None`, a confirmation card suspends the turn as
`needs_approval` with the full approval object, and only an explicit
`approve-resume --decision <from approval.options>` resumes it.

## Build

`cargo build --release` (in `scripts/build-app.sh`). Currently built
for the host arch only (arm64 on Apple Silicon); a universal binary
needs the `x86_64-apple-darwin` rust target plus `lipo`, not yet wired.

## Known limits

- Proxy stub: direct, system/env proxy, and unauthenticated http
  CONNECT only; socks5/https/authenticated proxies (upstream local
  bridge) are not extracted and error out pre-submit (caller falls
  back to DOM).
- Attachments: images ≤2MB inline are verified; larger/non-image
  chunked `file_ref` upload is present upstream but untested here —
  the app keeps >2MB attachments on the DOM channel.
- Video media retrieval is untested (caps: image 12MB / other 25MB
  upstream, 25MB save cap here).

## Android

The same binary is cross-compiled for `aarch64-linux-android`
(API 26, NDK r27+, 16 KB page-size alignment) by
`scripts/build-android-sidecar.sh` and staged as
`android/app/src/main/jniLibs/arm64-v8a/libswitcher_protocol.so`.
It is an executable, not a JNI library: with
`packaging.jniLibs.useLegacyPackaging=true` it is extracted to
`nativeLibraryDir`, the one location Android's W^X policy
(targetSdk >= 29) still allows `exec()` from. Kotlin
`ProtocolChannel` drives it via `ProcessBuilder` with the identical
stdin/stdout/stderr contract; cookies come from the account's WebView
Profile `CookieManager` in memory only. Licenses ship in the APK
under `assets/licenses/` (generated from the repo root at build time).
