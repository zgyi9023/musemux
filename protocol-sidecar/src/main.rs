// MuseMux protocol sidecar (PoC steps 2-4, integrated step 5).
//
// Interface (no cookie ever via argv/env/disk/log):
//   stdin : JSON envelope {"cookies":[{name,value,domain,path},...],
//           "prompt":"...","marker":"..."} — prompt/marker travel over
//           stdin too, never argv. A bare cookie JSON array is still
//           accepted for the PoC drivers (prompt then via --prompt).
//   argv  : ensure-session   --account-uuid <uuid> --title <title> [--proxy <url>]
//           send             --account-uuid <uuid> --title <title>
//                            [--attach <path>]... [--media-out-dir <dir>]
//           history-check    --account-uuid <uuid> --title <title>
//                            [--marker <text>] [--node-id <id>]
//           pending-approvals --account-uuid <uuid> --title <title>
//                            [--approval-id <id>]
//           approve-resume   --account-uuid <uuid> --session-id <sid>
//                            --approval-id <id> --decision <allow_once|deny|...>
//                            [--message-revision <n>] [--allow-always-scope <s>]
//                            [--media-out-dir <dir>]
//   stdout: one JSON line, kind in ok|needs_approval|needs_auth|fallback.
//   exit  : 0 ok, 10 needs_approval (suspended, not failed),
//           11 needs_auth, 12 fallback, 1 other failure, 2 usage,
//           3 stdin/cookie problem.
//   stderr: CHECKPOINT {"submitted":bool,"node_id":..,"session_id":..}
//           and PROGRESS <base64 partial reply> markers only; never
//           cookie names/values. Media URLs are never printed (they may
//           carry grant tokens); only kind/mime/size/sha256 and, with
//           --media-out-dir, the saved local path.
//   Approval: send passes auto_approve=None, so an approval suspends the
//   turn and returns kind=needs_approval with the full approval object.
//   Nothing is ever auto-approved here; approve-resume is the explicit,
//   caller-driven decision path.
mod extensions;
mod platform;
mod protocol_client;
mod protocol_muse;
mod providers;
mod proxy_bridge;
mod storage;

use base64::Engine as _;
use protocol_client::{
  fetch_media_bytes_with_limit, CheckpointEvent, DirectUploadAttachment, ProtocolOutcome,
  ProtocolReply, SubmissionCheckpoint,
};
use sha2::Digest as _;
use std::io::{Read, Write};
use std::sync::{Arc, Mutex};

#[derive(serde::Deserialize)]
struct CookieIn {
  name: String,
  value: String,
  domain: String,
  #[serde(default = "default_path")]
  path: String,
}
fn default_path() -> String {
  "/".to_string()
}

/// Build the Cookie header for https://muse.ai/ exactly like upstream
/// read_macos_cookies_for_url: domain must match host muse.ai (leading-dot
/// domains match subdomains), path must match "/", longest path first.
fn cookie_header_for_muse_ai(cookies: &[CookieIn]) -> Result<(String, usize), String> {
  let host = "muse.ai";
  let path = "/";
  let mut pairs: Vec<(usize, String)> = Vec::new();
  for c in cookies {
    let domain = c.domain.trim().to_ascii_lowercase();
    let domain_matches = match domain.strip_prefix('.') {
      Some(d) => host == d || host.strip_suffix(d).is_some_and(|p| p.ends_with('.')),
      None => host == domain,
    };
    let cookie_path = if c.path.is_empty() { "/" } else { c.path.as_str() };
    let path_matches = path == cookie_path
      || path
        .strip_prefix(cookie_path)
        .is_some_and(|suffix| cookie_path.ends_with('/') || suffix.starts_with('/'));
    if !domain_matches || !path_matches {
      continue;
    }
    let name = c.name.trim();
    if name.is_empty()
      || name.chars().any(|ch| ch == ';' || ch == '=' || ch.is_control() || ch == ' ')
      || c.value.chars().any(|ch| ch == ';' || ch.is_control())
    {
      return Err("stdin Cookie 含非法字符，已拒绝".to_string());
    }
    pairs.push((cookie_path.len(), format!("{name}={}", c.value)));
  }
  pairs.sort_by_key(|(len, _)| std::cmp::Reverse(*len));
  let count = pairs.len();
  Ok((pairs.into_iter().map(|(_, p)| p).collect::<Vec<_>>().join("; "), count))
}

fn usage() -> ! {
  eprintln!(
    "usage: switcher-protocol-sidecar <ensure-session|send|history-check|pending-approvals|approve-resume> --account-uuid <uuid> --title <title> [--prompt <text>|--marker <text>] [--attach <path>]... [--media-out-dir <dir>] [--session-id <sid> --approval-id <id> --decision <d>] [--proxy <url>] < cookies.json\n       cookies JSON array on stdin only; never pass cookies via argv/env"
  );
  std::process::exit(2);
}

#[tokio::main(flavor = "multi_thread")]
async fn main() {
  let args: Vec<String> = std::env::args().skip(1).collect();
  let cmd = args.first().cloned().unwrap_or_default();
  if !matches!(
    cmd.as_str(),
    "ensure-session" | "send" | "history-check" | "pending-approvals" | "approve-resume"
  ) {
    usage();
  }
  let mut account_uuid = String::new();
  let mut title = String::new();
  let mut prompt = String::new();
  let mut marker = String::new();
  let mut attach_paths: Vec<String> = Vec::new();
  let mut media_out_dir = String::new();
  let mut session_id = String::new();
  let mut approval_id = String::new();
  let mut decision = String::new();
  let mut message_revision: Option<i64> = None;
  let mut allow_always_scope = String::new();
  let mut node_id = String::new();
  let mut proxy: Option<url::Url> = None;
  let mut i = 1;
  while i < args.len() {
    match args[i].as_str() {
      "--account-uuid" => {
        i += 1;
        account_uuid = args.get(i).cloned().unwrap_or_default();
      }
      "--title" => {
        i += 1;
        title = args.get(i).cloned().unwrap_or_default();
      }
      "--prompt" => {
        i += 1;
        prompt = args.get(i).cloned().unwrap_or_default();
      }
      "--marker" => {
        i += 1;
        marker = args.get(i).cloned().unwrap_or_default();
      }
      "--attach" => {
        i += 1;
        attach_paths.push(args.get(i).cloned().unwrap_or_default());
      }
      "--media-out-dir" => {
        i += 1;
        media_out_dir = args.get(i).cloned().unwrap_or_default();
      }
      "--session-id" => {
        i += 1;
        session_id = args.get(i).cloned().unwrap_or_default();
      }
      "--approval-id" => {
        i += 1;
        approval_id = args.get(i).cloned().unwrap_or_default();
      }
      "--decision" => {
        i += 1;
        decision = args.get(i).cloned().unwrap_or_default();
      }
      "--message-revision" => {
        i += 1;
        message_revision = args.get(i).and_then(|s| s.parse::<i64>().ok());
      }
      "--node-id" => {
        i += 1;
        node_id = args.get(i).cloned().unwrap_or_default();
      }
      "--allow-always-scope" => {
        i += 1;
        allow_always_scope = args.get(i).cloned().unwrap_or_default();
      }
      "--proxy" => {
        i += 1;
        match args.get(i).and_then(|s| url::Url::parse(s).ok()) {
          Some(u) => proxy = Some(u),
          None => {
            eprintln!("error: --proxy 不是有效 URL");
            std::process::exit(2);
          }
        }
      }
      _ => usage(),
    }
    i += 1;
  }
  if uuid::Uuid::parse_str(account_uuid.trim()).is_err()
    || (cmd != "approve-resume" && title.trim().is_empty())
  {
    eprintln!("error: --account-uuid 必须是 UUID 且 --title 非空");
    std::process::exit(2);
  }
  if cmd == "approve-resume"
    && (session_id.trim().is_empty()
      || approval_id.trim().is_empty()
      || decision.trim().is_empty())
  {
    eprintln!("error: approve-resume 需要 --session-id/--approval-id/--decision");
    std::process::exit(2);
  }

  let mut raw = String::new();
  if std::io::stdin().read_to_string(&mut raw).is_err() || raw.trim().is_empty() {
    eprintln!("error: stdin 无 Cookie JSON");
    std::process::exit(3);
  }
  // Envelope {"cookies":[...],"prompt":"...","marker":"..."} or a bare
  // cookie array (PoC drivers). Prompt/marker prefer stdin over argv.
  let (cookies, stdin_prompt, stdin_marker): (Vec<CookieIn>, Option<String>, Option<String>) =
    match serde_json::from_str::<serde_json::Value>(raw.trim()) {
      Ok(serde_json::Value::Array(_)) => {
        match serde_json::from_str::<Vec<CookieIn>>(raw.trim()) {
          Ok(c) => (c, None, None),
          Err(_) => {
            eprintln!("error: stdin 不是 Cookie JSON 数组");
            std::process::exit(3);
          }
        }
      }
      Ok(serde_json::Value::Object(mut obj)) => {
        let cookies_val = obj.remove("cookies").unwrap_or(serde_json::Value::Null);
        let cookies: Vec<CookieIn> = match serde_json::from_value(cookies_val) {
          Ok(c) => c,
          Err(_) => {
            eprintln!("error: stdin envelope.cookies 不是 Cookie JSON 数组");
            std::process::exit(3);
          }
        };
        let p = obj
          .remove("prompt")
          .and_then(|v| v.as_str().map(ToString::to_string));
        let m = obj
          .remove("marker")
          .and_then(|v| v.as_str().map(ToString::to_string));
        (cookies, p, m)
      }
      _ => {
        eprintln!("error: stdin 不是 Cookie JSON 数组或 envelope");
        std::process::exit(3);
      }
    };
  drop(raw);
  if prompt.trim().is_empty() {
    if let Some(p) = stdin_prompt {
      prompt = p;
    }
  }
  if marker.trim().is_empty() {
    if let Some(m) = stdin_marker {
      marker = m;
    }
  }
  if cmd == "send" && prompt.trim().is_empty() {
    eprintln!("error: send 需要 prompt（stdin envelope 或 --prompt）");
    std::process::exit(2);
  }
  if cmd == "history-check" && marker.trim().is_empty() && node_id.trim().is_empty() {
    eprintln!("error: history-check 需要 --marker 或 --node-id");
    std::process::exit(2);
  }
  let (cookie_header, cookie_count) = match cookie_header_for_muse_ai(&cookies) {
    Ok(v) => v,
    Err(e) => {
      eprintln!("error: {e}");
      std::process::exit(3);
    }
  };
  drop(cookies);
  if cookie_count == 0 {
    eprintln!("error: stdin 中没有适用于 muse.ai 的 Cookie");
    std::process::exit(3);
  }
  eprintln!("sidecar: cmd={cmd} cookies_for_muse_ai={cookie_count} title={title}");

  let started = std::time::Instant::now();
  match cmd.as_str() {
    "ensure-session" => {
      match protocol_muse::ensure_named_session_twice(
        account_uuid.trim(),
        title.trim(),
        proxy.as_ref(),
        &cookie_header,
      )
      .await
      {
        Ok((sid, sid_repeat)) => {
          println!(
            "{}",
            serde_json::json!({
              "ok": true,
              "session_id": sid,
              "session_id_repeat": sid_repeat,
              "same": sid == sid_repeat,
              "cookie_count": cookie_count,
              "title": title.trim(),
            })
          );
        }
        Err(e) => fail(&e),
      }
    }
    "history-check" => {
      match protocol_muse::poc_history_check(
        account_uuid.trim(),
        title.trim(),
        proxy.as_ref(),
        &cookie_header,
        marker.trim(),
        if node_id.trim().is_empty() {
          None
        } else {
          Some(node_id.trim())
        },
      )
      .await
      {
        Ok(r) => {
          println!(
            "{}",
            serde_json::json!({
              "ok": true,
              "session_id": r.session_id,
              "marker_user_count": r.marker_user_count,
              "node_user_count": r.node_user_count,
              "reply_text": r.reply_text,
              "reply_status": r.reply_status,
              "elapsed_ms": started.elapsed().as_millis() as u64,
            })
          );
        }
        Err(e) => fail(&e),
      }
    }
    "send" => {
      // Checkpoint events: true = about to submit frame (submitted-unconfirmed),
      // false = frame provably not sent. Printed to stderr for the driver;
      // also collected into the JSON result.
      let events: Arc<Mutex<Vec<serde_json::Value>>> = Arc::new(Mutex::new(Vec::new()));
      let events_cb = Arc::clone(&events);
      let checkpoint_fn = move |event: CheckpointEvent| {
        let events_cb = Arc::clone(&events_cb);
        Box::pin(async move {
          let obj = serde_json::json!({
            "submitted": event.submitted,
            "node_id": event.node_id,
            "session_id": event.session_id,
          });
          if let Ok(mut v) = events_cb.lock() {
            v.push(obj.clone());
          }
          eprintln!("CHECKPOINT {obj}");
          let _ = std::io::stderr().flush();
          Ok::<(), String>(())
        }) as futures_util::future::BoxFuture<'static, Result<(), String>>
      };
      let checkpoint: SubmissionCheckpoint<'_, CheckpointEvent> = &checkpoint_fn;

      let (progress_tx, progress_rx) =
        tokio::sync::mpsc::unbounded_channel::<String>();
      let progress_task = tokio::spawn(spawn_progress_emitter(progress_rx));

      let attachments = match build_attachments(&attach_paths) {
        Ok(v) => v,
        Err(e) => fail(&e),
      };
      let attach_meta: Vec<serde_json::Value> = attachments
        .iter()
        .map(|a| {
          serde_json::json!({"name": a.name, "mime_type": a.mime_type, "size": a.size})
        })
        .collect();
      // auto_approve=None: approvals suspend and surface as
      // kind=needs_approval; never auto-approved in this sidecar.
      let outcome = protocol_muse::send_side_chat_stream_reply(
        account_uuid.trim(),
        title.trim(),
        proxy.as_ref(),
        &cookie_header,
        prompt.trim(),
        &attachments,
        Some(progress_tx),
        None,
        Some(checkpoint),
      )
      .await;
      let (progress_events, progress_last_len) =
        progress_task.await.unwrap_or((0, 0));
      let checkpoint_events = events.lock().map(|v| v.clone()).unwrap_or_default();
      emit_outcome(
        outcome,
        checkpoint_events,
        progress_events,
        progress_last_len,
        attach_meta,
        &media_out_dir,
        proxy.as_ref(),
        &cookie_header,
        started,
      )
      .await;
    }
    "pending-approvals" => {
      let want = if approval_id.trim().is_empty() {
        None
      } else {
        Some(approval_id.trim())
      };
      match protocol_muse::poc_pending_approvals(
        account_uuid.trim(),
        title.trim(),
        proxy.as_ref(),
        &cookie_header,
        want,
      )
      .await
      {
        Ok(r) => {
          println!(
            "{}",
            serde_json::json!({
              "ok": true,
              "session_id": r.session_id,
              "pending_total": r.total,
              "pending_unscoped": r.unscoped,
              "approval_id_present": r.approval_id_present,
              "matching": r.matching,
              "elapsed_ms": started.elapsed().as_millis() as u64,
            })
          );
        }
        Err(e) => fail(&e),
      }
    }
    "approve-resume" => {
      // Explicit caller decision only. Decision strings come from the
      // approval object's options (allow_once / deny / ...); upstream
      // decide_muse_approval_reliable handles 409 revision refresh.
      let (progress_tx, progress_rx) =
        tokio::sync::mpsc::unbounded_channel::<String>();
      let progress_task = tokio::spawn(spawn_progress_emitter(progress_rx));
      let scope = if allow_always_scope.trim().is_empty() {
        None
      } else {
        Some(allow_always_scope.trim())
      };
      let outcome = protocol_muse::resolve_approval_and_resume_in_session(
        proxy.as_ref(),
        &cookie_header,
        Some(session_id.trim()),
        approval_id.trim(),
        decision.trim(),
        message_revision,
        scope,
        None,
        Some(progress_tx),
      )
      .await;
      let (progress_events, progress_last_len) =
        progress_task.await.unwrap_or((0, 0));
      emit_outcome(
        outcome,
        Vec::new(),
        progress_events,
        progress_last_len,
        Vec::new(),
        &media_out_dir,
        proxy.as_ref(),
        &cookie_header,
        started,
      )
      .await;
    }
    _ => unreachable!(),
  }
}

fn mime_for_path(path: &str) -> &'static str {
  let low = path.to_ascii_lowercase();
  if low.ends_with(".png") {
    "image/png"
  } else if low.ends_with(".jpg") || low.ends_with(".jpeg") {
    "image/jpeg"
  } else if low.ends_with(".gif") {
    "image/gif"
  } else if low.ends_with(".webp") {
    "image/webp"
  } else if low.ends_with(".mp4") {
    "video/mp4"
  } else if low.ends_with(".mov") {
    "video/quicktime"
  } else if low.ends_with(".webm") {
    "video/webm"
  } else if low.ends_with(".mkv") {
    "video/x-matroska"
  } else if low.ends_with(".mp3") {
    "audio/mpeg"
  } else if low.ends_with(".wav") {
    "audio/wav"
  } else if low.ends_with(".zip") {
    "application/zip"
  } else if low.ends_with(".json") {
    "application/json"
  } else if low.ends_with(".txt") || low.ends_with(".md") {
    "text/plain"
  } else if low.ends_with(".pdf") {
    "application/pdf"
  } else {
    "application/octet-stream"
  }
}

fn build_attachments(paths: &[String]) -> Result<Vec<DirectUploadAttachment>, String> {
  let mut out = Vec::new();
  for path in paths {
    let meta = std::fs::metadata(path).map_err(|e| format!("读取附件 {path} 失败: {e}"))?;
    if !meta.is_file() {
      return Err(format!("附件 {path} 不是普通文件"));
    }
    let size = meta.len() as usize;
    // 1.13.10: no local size cap on attachments (LAN remote and
    // phone-local are size-unlimited; relay caps are enforced
    // before upload). If the official platform rejects a file,
    // its error propagates to the user as-is.
    let name = std::path::Path::new(path)
      .file_name()
      .map(|s| s.to_string_lossy().to_string())
      .filter(|s| !s.is_empty())
      .unwrap_or_else(|| "attachment".to_string());
    let mime = mime_for_path(path).to_string();
    // P1: >2MB or non-image attachments stream from the local path in
    // fs/write chunks (upload_muse_local_file); only small images are
    // inlined as base64.
    if size > 2 * 1024 * 1024 || !mime.starts_with("image/") {
      out.push(DirectUploadAttachment {
        name,
        mime_type: mime,
        data_base64: String::new(),
        size,
        local_path: Some(path.clone()),
        extracted_text: None,
      });
      continue;
    }
    let bytes = std::fs::read(path).map_err(|e| format!("读取附件 {path} 失败: {e}"))?;
    out.push(DirectUploadAttachment {
      name,
      mime_type: mime,
      data_base64: base64::engine::general_purpose::STANDARD.encode(&bytes),
      size: bytes.len(),
      local_path: None,
      extracted_text: None,
    });
  }
  Ok(out)
}

/// Save reply media to `dir` when requested. Protocol layer normally
/// resolves media to data: URLs (daemon /fs/read or first-party HTTP
/// fetch); plain http(s) URLs are fetched via the upstream guarded
/// fetcher (first-party cookie rule, public-IP/SSRF checks). The raw
/// URL is never emitted: it may carry a media grant token.
async fn save_media(
  reply: &ProtocolReply,
  dir: &str,
  proxy: Option<&url::Url>,
  cookie_header: &str,
) -> Vec<serde_json::Value> {
  let mut out = Vec::new();
  for (idx, m) in reply.media.iter().enumerate() {
    let url_kind = if m.url.starts_with("data:") {
      "data"
    } else if m.url.starts_with("http://") || m.url.starts_with("https://") {
      "http"
    } else {
      "other"
    };
    let mut meta = serde_json::json!({
      "kind": m.kind,
      "mime_type": m.mime_type,
      "name": m.name,
      "size_bytes_reported": m.size_bytes,
      "url_kind": url_kind,
      "url_len": m.url.len(),
      "saved_path": serde_json::Value::Null,
      "saved_size": serde_json::Value::Null,
      "sha256": serde_json::Value::Null,
      "save_error": serde_json::Value::Null,
    });
    if dir.trim().is_empty() {
      out.push(meta);
      continue;
    }
    let fetched: Result<(Vec<u8>, String), String> = if url_kind == "data" {
      (|| {
        let (head, b64) = m
          .url
          .split_once(',')
          .ok_or_else(|| "data URL 无逗号分隔".to_string())?;
        let mime = head
          .strip_prefix("data:")
          .unwrap_or("")
          .split(';')
          .next()
          .unwrap_or("")
          .trim()
          .to_string();
        let bytes = base64::engine::general_purpose::STANDARD
          .decode(b64.trim())
          .map_err(|e| format!("data URL base64 解码失败: {e}"))?;
        Ok((bytes, mime))
      })()
    } else if url_kind == "http" {
      let fallback = m.mime_type.as_deref().unwrap_or("application/octet-stream");
      match fetch_media_bytes_with_limit(
        proxy,
        &providers::ProviderId::muse(),
        cookie_header,
        &m.url,
        fallback,
        64 * 1024 * 1024,
        60,
      )
      .await
      {
        Some((bytes, mime)) => Ok((bytes, mime)),
        None => Err("http media fetch 失败（guarded fetcher 返回 None）".to_string()),
      }
    } else {
      Err(format!("不支持的 media url_kind={url_kind}"))
    };
    match fetched {
      Ok((bytes, mime)) => {
        let ext = match mime.as_str() {
          "image/png" => "png",
          "image/jpeg" => "jpg",
          "image/gif" => "gif",
          "image/webp" => "webp",
          "video/mp4" => "mp4",
          "video/quicktime" => "mov",
          "video/webm" => "webm",
          "video/x-matroska" => "mkv",
          _ => m
            .name
            .as_deref()
            .and_then(|n| n.rsplit('.').next())
            .filter(|e| !e.is_empty() && e.len() <= 8 && e.chars().all(|c| c.is_ascii_alphanumeric()))
            .unwrap_or("bin"),
        };
        let sha = format!("{:x}", sha2::Sha256::digest(&bytes));
        let path = std::path::Path::new(dir.trim()).join(format!("media-{idx}.{ext}"));
        let write_res = std::fs::create_dir_all(dir.trim())
          .and_then(|_| std::fs::write(&path, &bytes));
        match write_res {
          Ok(()) => {
            meta["saved_path"] = serde_json::json!(path.to_string_lossy());
            meta["saved_size"] = serde_json::json!(bytes.len());
            meta["sha256"] = serde_json::json!(sha);
            if meta["mime_type"].is_null() && !mime.is_empty() {
              meta["mime_type"] = serde_json::json!(mime);
            }
          }
          Err(e) => meta["save_error"] = serde_json::json!(format!("落盘失败: {e}")),
        }
      }
      Err(e) => meta["save_error"] = serde_json::json!(e),
    }
    out.push(meta);
  }
  out
}

/// Forward partial reply text to stderr as PROGRESS <base64>, throttled.
/// The caller consumes it in-memory for streaming UI; it is never logged
/// or persisted by the sidecar.
async fn spawn_progress_emitter(
  mut progress_rx: tokio::sync::mpsc::UnboundedReceiver<String>,
) -> (usize, usize) {
  let mut n = 0usize;
  let mut last_len = 0usize;
  let mut last_emit = std::time::Instant::now()
    .checked_sub(std::time::Duration::from_secs(1))
    .unwrap_or_else(std::time::Instant::now);
  let mut last_emit_len = 0usize;
  while let Some(s) = progress_rx.recv().await {
    n += 1;
    last_len = s.chars().count();
    let due = last_len >= last_emit_len + 24
      || last_emit.elapsed() >= std::time::Duration::from_millis(400);
    if due && !s.is_empty() {
      eprintln!(
        "PROGRESS {}",
        base64::engine::general_purpose::STANDARD.encode(s.as_bytes())
      );
      let _ = std::io::stderr().flush();
      last_emit = std::time::Instant::now();
      last_emit_len = last_len;
    }
  }
  (n, last_len)
}

#[allow(clippy::too_many_arguments)]
async fn emit_outcome(
  outcome: ProtocolOutcome<ProtocolReply>,
  checkpoint_events: Vec<serde_json::Value>,
  progress_events: usize,
  progress_last_len: usize,
  attachments: Vec<serde_json::Value>,
  media_out_dir: &str,
  proxy: Option<&url::Url>,
  cookie_header: &str,
  started: std::time::Instant,
) {
  let elapsed_ms = started.elapsed().as_millis() as u64;
  match outcome {
    ProtocolOutcome::Ok(reply) => {
      let media = save_media(&reply, media_out_dir, proxy, cookie_header).await;
      println!(
        "{}",
        serde_json::json!({
          "ok": true,
          "kind": "ok",
          "reply_text": reply.text,
          "reply_len": reply.text.chars().count(),
          "media_count": reply.media.len(),
          "media": media,
          "attachments": attachments,
          "thread_url": reply.thread_url,
          "checkpoint_events": checkpoint_events,
          "progress_events": progress_events,
          "progress_last_len": progress_last_len,
          "elapsed_ms": started.elapsed().as_millis() as u64,
        })
      );
    }
    ProtocolOutcome::NeedsAuth(m) => {
      println!(
        "{}",
        serde_json::json!({"ok": false, "kind": "needs_auth", "error": trunc(&m),
          "checkpoint_events": checkpoint_events, "elapsed_ms": elapsed_ms})
      );
      std::process::exit(11);
    }
    ProtocolOutcome::NeedsApproval {
      partial_text,
      thread_url,
      approval,
    } => {
      let partial_len = partial_text.chars().count();
      // Suspended, not failed: approval object is the resume handle.
      // Caller must persist it and decide explicitly via approve-resume.
      println!(
        "{}",
        serde_json::json!({"ok": false, "kind": "needs_approval",
          "partial_text": partial_text,
          "partial_len": partial_len,
          "thread_url": thread_url,
          "approval": approval,
          "attachments": attachments,
          "checkpoint_events": checkpoint_events, "elapsed_ms": elapsed_ms})
      );
      // Suspended, not failed: distinct exit code for callers.
      std::process::exit(10);
    }
    ProtocolOutcome::FallbackWebView(m) => {
      println!(
        "{}",
        serde_json::json!({"ok": false, "kind": "fallback", "error": trunc(&m),
          "checkpoint_events": checkpoint_events, "elapsed_ms": elapsed_ms})
      );
      std::process::exit(12);
    }
  }
}

fn trunc(s: &str) -> String {
  s.chars().take(500).collect()
}

fn fail(e: &str) -> ! {
  let msg = trunc(e);
  eprintln!("error: {msg}");
  println!("{}", serde_json::json!({"ok": false, "error": msg}));
  std::process::exit(1);
}
