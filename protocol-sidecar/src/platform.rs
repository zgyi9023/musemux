// Minimal stub of upstream crate::platform reqwest builder: same rustls
// ring provider + webpki roots + native certs + ALPN selection as upstream
// new_reqwest_client_builder_with_alpn (ldjx7, Apache-2.0).
use std::sync::{Arc, OnceLock};

pub fn new_reqwest_client_builder_with_alpn(alpn_http1_only: bool) -> reqwest::ClientBuilder {
  static TLS_CFG_H1: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
  static TLS_CFG_H2: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
  let build_cfg = |http1_only: bool| -> Arc<rustls::ClientConfig> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let mut root_store = rustls::RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    for cert in rustls_native_certs::load_native_certs().certs {
      let _ = root_store.add(cert);
    }
    let mut tls = rustls::ClientConfig::builder_with_provider(Arc::new(
      rustls::crypto::ring::default_provider(),
    ))
    .with_safe_default_protocol_versions()
    .expect("valid default TLS versions")
    .with_root_certificates(root_store)
    .with_no_client_auth();
    tls.alpn_protocols = if http1_only {
      vec![b"http/1.1".to_vec()]
    } else {
      vec![b"h2".to_vec(), b"http/1.1".to_vec()]
    };
    Arc::new(tls)
  };
  let cfg = if alpn_http1_only {
    TLS_CFG_H1.get_or_init(|| build_cfg(true))
  } else {
    TLS_CFG_H2.get_or_init(|| build_cfg(false))
  };
  reqwest::Client::builder().tls_backend_preconfigured((**cfg).clone())
}

pub fn new_reqwest_client_builder() -> reqwest::ClientBuilder {
  new_reqwest_client_builder_with_alpn(false)
}
