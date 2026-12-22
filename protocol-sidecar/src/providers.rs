// Minimal stub of upstream crate::providers::ProviderId (Apache-2.0 upstream).
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, PartialEq, Eq, Hash, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(transparent)]
pub struct ProviderId(String);

impl ProviderId {
  pub fn muse() -> Self {
    Self("muse".to_string())
  }
  pub fn as_str(&self) -> &str {
    &self.0
  }
  pub fn is_muse(&self) -> bool {
    self.0 == "muse"
  }
}
