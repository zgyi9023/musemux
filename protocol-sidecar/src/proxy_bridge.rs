// Minimal stub of upstream crate::proxy_bridge (ldjx7, Apache-2.0).
// Supports: no proxy (direct, or system/env proxy like upstream), and a
// plain http:// proxy via CONNECT. Upstream's local bridge for
// socks5/https/authenticated proxies is NOT implemented; such proxies
// return an explicit error instead of silently going direct.
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const CONNECT_TIMEOUT: Duration = Duration::from_secs(15);

pub fn is_dynamic_rotating_proxy(_proxy_url: &url::Url) -> bool {
  false
}

fn needs_local_bridge(proxy: &url::Url) -> bool {
  match proxy.scheme() {
    "http" => !proxy.username().is_empty() || proxy.password().is_some(),
    "https" | "socks" | "socks5" | "socks5h" => true,
    _ => false,
  }
}

pub fn resolve_local_http_proxy(upstream: &url::Url) -> Result<url::Url, String> {
  if needs_local_bridge(upstream) {
    return Err(format!(
      "PoC stub 不支持 {} 代理（上游本地桥未抽取），仅支持直连/系统代理/无认证 http 代理",
      upstream.scheme()
    ));
  }
  Ok(upstream.clone())
}

pub fn resolve_media_http_proxy(upstream: &url::Url) -> Result<url::Url, String> {
  resolve_local_http_proxy(upstream)
}

fn resolve_system_proxy_for_host(target_host: &str, target_port: u16) -> Option<url::Url> {
  let host = target_host.trim_matches(['[', ']']);
  if host.eq_ignore_ascii_case("localhost") || host.parse::<std::net::IpAddr>().is_ok_and(|ip| ip.is_loopback() || matches!(ip, std::net::IpAddr::V4(v4) if v4.is_private())) {
    return None;
  }
  let matcher = hyper_util::client::proxy::matcher::Matcher::from_system();
  let uri: http::Uri = format!("https://{host}:{target_port}/").parse().ok()?;
  if let Some(found) = matcher.intercept(&uri) {
    if let Ok(u) = url::Url::parse(&found.uri().to_string()) {
      return Some(u);
    }
  }
  for key in ["HTTPS_PROXY", "https_proxy", "ALL_PROXY", "all_proxy"] {
    if let Ok(v) = std::env::var(key) {
      if let Ok(u) = url::Url::parse(v.trim()) {
        return Some(u);
      }
    }
  }
  None
}

pub async fn connect_proxied_tcp(
  proxy_url: Option<&url::Url>,
  target_host: &str,
  target_port: u16,
) -> Result<TcpStream, String> {
  let clean_host = target_host.trim_matches(['[', ']']);
  let connect_target = if clean_host.contains(':') {
    format!("[{clean_host}]:{target_port}")
  } else {
    format!("{clean_host}:{target_port}")
  };
  let effective_upstream = proxy_url
    .cloned()
    .or_else(|| resolve_system_proxy_for_host(clean_host, target_port));
  let Some(ref upstream) = effective_upstream else {
    let stream = tokio::time::timeout(CONNECT_TIMEOUT, TcpStream::connect(&connect_target))
      .await
      .map_err(|_| "直连目标主机超时".to_string())?
      .map_err(|e| format!("直连目标主机失败: {e}"))?;
    let _ = stream.set_nodelay(true);
    return Ok(stream);
  };
  let effective = resolve_local_http_proxy(upstream)?;
  let proxy_host = effective.host_str().ok_or("代理地址缺少主机名")?;
  let proxy_port = effective.port_or_known_default().unwrap_or(80);
  let mut stream = tokio::time::timeout(
    CONNECT_TIMEOUT,
    TcpStream::connect((proxy_host, proxy_port)),
  )
  .await
  .map_err(|_| "连接代理超时".to_string())?
  .map_err(|e| format!("连接代理失败: {e}"))?;
  let connect_req = format!("CONNECT {connect_target} HTTP/1.1\r\nHost: {connect_target}\r\n\r\n");
  stream
    .write_all(connect_req.as_bytes())
    .await
    .map_err(|e| format!("发送代理 CONNECT 失败: {e}"))?;
  // Read response head.
  let mut buf = Vec::with_capacity(1024);
  let mut chunk = [0u8; 1024];
  let head_end = loop {
    if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
      break pos + 4;
    }
    if buf.len() > 16 * 1024 {
      return Err("代理 CONNECT 响应头过大".to_string());
    }
    let n = tokio::time::timeout(CONNECT_TIMEOUT, stream.read(&mut chunk))
      .await
      .map_err(|_| "读取代理 CONNECT 响应超时".to_string())?
      .map_err(|e| format!("读取代理 CONNECT 响应失败: {e}"))?;
    if n == 0 {
      return Err("代理 CONNECT 响应中断".to_string());
    }
    buf.extend_from_slice(&chunk[..n]);
  };
  let status_line = String::from_utf8_lossy(&buf[..head_end])
    .lines()
    .next()
    .unwrap_or_default()
    .to_string();
  let code: u16 = status_line
    .split_whitespace()
    .nth(1)
    .and_then(|s| s.parse().ok())
    .unwrap_or(0);
  if !(200..300).contains(&code) {
    return Err(format!("代理拒绝 WebSocket CONNECT: {status_line}"));
  }
  if buf.len() > head_end {
    // Bytes past the head would belong to the tunneled stream; a conforming
    // proxy sends none before the client speaks. Fail loudly rather than
    // silently dropping tunneled bytes.
    return Err("代理 CONNECT 响应后带有多余字节，PoC stub 不处理".to_string());
  }
  let _ = stream.set_nodelay(true);
  Ok(stream)
}
