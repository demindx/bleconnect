//! XDG autostart `.desktop` entry manager.

use std::path::PathBuf;

use async_trait::async_trait;
use bleconnect_core::ports::{AutostartPort, PortError};

pub struct XdgAutostart {
    path: PathBuf,
    exec: String,
}

impl XdgAutostart {
    pub fn new(path: PathBuf, exec: impl Into<String>) -> Self {
        Self {
            path,
            exec: exec.into(),
        }
    }

    pub fn default_entry() -> Self {
        let path = directories::BaseDirs::new()
            .map(|b| b.config_dir().join("autostart/bleconnect.desktop"))
            .unwrap_or_else(|| PathBuf::from(".config/autostart/bleconnect.desktop"));
        let exec = std::env::current_exe()
            .map(|p| format!("{} tray", p.display()))
            .unwrap_or_else(|_| "bleconnect tray".to_string());
        Self { path, exec }
    }
}

#[async_trait]
impl AutostartPort for XdgAutostart {
    async fn is_enabled(&self) -> Result<bool, PortError> {
        Ok(self.path.exists())
    }

    async fn set_enabled(&self, enabled: bool) -> Result<(), PortError> {
        if enabled {
            if let Some(parent) = self.path.parent() {
                tokio::fs::create_dir_all(parent).await?;
            }
            let content = format!(
                "[Desktop Entry]\nType=Application\nName=BLEConnect\nExec={}\nX-GNOME-Autostart-enabled=true\n",
                self.exec
            );
            tokio::fs::write(&self.path, content).await?;
        } else if self.path.exists() {
            tokio::fs::remove_file(&self.path).await?;
        }
        Ok(())
    }
}
