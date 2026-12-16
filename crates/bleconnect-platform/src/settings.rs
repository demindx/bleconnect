//! XDG JSON repository for desktop application settings.

use std::path::PathBuf;

use async_trait::async_trait;
use bleconnect_core::ports::{AppSettings, PortError, SettingsStore};

pub struct JsonSettingsStore {
    path: PathBuf,
}

impl JsonSettingsStore {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }

    pub fn default_path() -> PathBuf {
        directories::ProjectDirs::from("org", "bleconnect", "bleconnect")
            .map(|d| d.config_dir().join("settings.json"))
            .unwrap_or_else(|| PathBuf::from(".config/bleconnect/settings.json"))
    }
}

#[async_trait]
impl SettingsStore for JsonSettingsStore {
    async fn load(&self) -> Result<AppSettings, PortError> {
        if !self.path.exists() {
            return Ok(AppSettings::default());
        }
        let text = tokio::fs::read_to_string(&self.path).await?;
        serde_json::from_str(&text)
            .map_err(|e| PortError::Storage(format!("corrupt settings.json: {e}")))
    }

    async fn save(&self, settings: &AppSettings) -> Result<(), PortError> {
        if let Some(parent) = self.path.parent() {
            tokio::fs::create_dir_all(parent).await?;
        }
        let json = serde_json::to_string_pretty(settings)
            .map_err(|e| PortError::Storage(e.to_string()))?;
        let tmp = self.path.with_extension("json.tmp");
        tokio::fs::write(&tmp, json).await?;
        tokio::fs::rename(&tmp, &self.path).await?;
        Ok(())
    }
}
