//! Windows login autostart adapter via HKCU `Run` registry key (`reg.exe`).

use async_trait::async_trait;
use bleconnect_core::ports::{AutostartPort, PortError};

const RUN_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
const VALUE_NAME: &str = "BLEConnect";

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
        #[cfg(target_os = "windows")]
        {
            let status = tokio::process::Command::new("reg")
                .args(["query", RUN_KEY, "/v", VALUE_NAME])
                .status()
                .await
                .map_err(PortError::Io)?;
            Ok(status.success())
        }
        #[cfg(not(target_os = "windows"))]
        {
            let _ = (RUN_KEY, VALUE_NAME, &self.exec_command);
            Ok(false)
        }
    }

    async fn set_enabled(&self, enabled: bool) -> Result<(), PortError> {
        #[cfg(target_os = "windows")]
        {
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
        #[cfg(not(target_os = "windows"))]
        {
            let _ = enabled;
            Err(PortError::Unavailable("windows_only".into()))
        }
    }
}
