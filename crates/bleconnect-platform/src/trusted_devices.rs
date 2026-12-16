//! XDG JSON repository for trusted Bluetooth devices.

use std::path::PathBuf;

use async_trait::async_trait;
use bleconnect_core::ports::{PeerInfo, PortError, TrustedDeviceStore};
use tokio::sync::Mutex;

pub struct JsonTrustedDeviceStore {
    path: PathBuf,
    write_lock: Mutex<()>,
}

impl JsonTrustedDeviceStore {
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            write_lock: Mutex::new(()),
        }
    }

    pub fn default_path() -> PathBuf {
        directories::ProjectDirs::from("org", "bleconnect", "bleconnect")
            .map(|d| d.config_dir().join("trusted_devices.json"))
            .unwrap_or_else(|| PathBuf::from(".config/bleconnect/trusted_devices.json"))
    }
}

#[async_trait]
impl TrustedDeviceStore for JsonTrustedDeviceStore {
    async fn list(&self) -> Result<Vec<PeerInfo>, PortError> {
        if !self.path.exists() {
            return Ok(Vec::new());
        }
        let text = tokio::fs::read_to_string(&self.path).await?;
        serde_json::from_str(&text)
            .map_err(|e| PortError::Storage(format!("corrupt trusted_devices.json: {e}")))
    }

    async fn save(&self, peer: PeerInfo) -> Result<(), PortError> {
        let _guard = self.write_lock.lock().await;
        let mut items = self.list().await?;
        let addr = peer.address.to_uppercase();
        items.retain(|p| p.address.to_uppercase() != addr);
        items.push(PeerInfo {
            address: addr,
            name: peer.name,
        });
        if let Some(parent) = self.path.parent() {
            tokio::fs::create_dir_all(parent).await?;
        }
        let json = serde_json::to_string_pretty(&items)
            .map_err(|e| PortError::Storage(e.to_string()))?;
        let tmp = self.path.with_extension("json.tmp");
        tokio::fs::write(&tmp, json).await?;
        tokio::fs::rename(&tmp, &self.path).await?;
        Ok(())
    }

    async fn remove(&self, address: &str) -> Result<(), PortError> {
        let _guard = self.write_lock.lock().await;
        let mut items = self.list().await?;
        let addr = address.to_uppercase();
        items.retain(|p| p.address.to_uppercase() != addr);
        if let Some(parent) = self.path.parent() {
            tokio::fs::create_dir_all(parent).await?;
        }
        let json = serde_json::to_string_pretty(&items)
            .map_err(|e| PortError::Storage(e.to_string()))?;
        let tmp = self.path.with_extension("json.tmp");
        tokio::fs::write(&tmp, json).await?;
        tokio::fs::rename(&tmp, &self.path).await?;
        Ok(())
    }
}
