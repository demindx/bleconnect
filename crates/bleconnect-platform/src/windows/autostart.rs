//! Windows login autostart adapter via HKCU `Run` registry key (`reg.exe`).

use std::os::windows::process::CommandExt;

use async_trait::async_trait;
use bleconnect_core::ports::{AutostartPort, PortError};

const RUN_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
const VALUE_NAME: &str = "BLEConnect";
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

pub struct WindowsAutostart {
    exec_command: String,
}

impl WindowsAutostart {
    pub fn default_entry() -> Self {
        let exe = std::env::current_exe()
            .ok()
            .and_then(|p| p.to_str().map(String::from))
            .unwrap_or_else(|| "bleconnect.exe".to_string());
        Self {
            exec_command: format!("\"{exe}\" tray"),
        }
    }
}

#[async_trait]
impl AutostartPort for WindowsAutostart {
    async fn is_enabled(&self) -> Result<bool, PortError> {
        let status = tokio::process::Command::new("reg")
            .args(["query", RUN_KEY, "/v", VALUE_NAME])
            .creation_flags(CREATE_NO_WINDOW)
            .status()
            .await
            .map_err(PortError::Io)?;
        Ok(status.success())
    }

    async fn set_enabled(&self, enabled: bool) -> Result<(), PortError> {
        let args: Vec<&str> = if enabled {
            vec![
                "add",
                RUN_KEY,
                "/v",
                VALUE_NAME,
                "/t",
                "REG_SZ",
                "/d",
                &self.exec_command,
                "/f",
            ]
        } else {
            vec!["delete", RUN_KEY, "/v", VALUE_NAME, "/f"]
        };
        let output = tokio::process::Command::new("reg")
            .args(&args)
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .await
            .map_err(PortError::Io)?;
        if enabled && !output.status.success() {
            return Err(PortError::Storage(
                String::from_utf8_lossy(&output.stderr).trim().to_string(),
            ));
        }
        Ok(())
    }
}
