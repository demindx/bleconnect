//! Built-in pure-Rust ADB setup adapter for granting seamless Android clipboard
//! permissions (`READ_LOGS` + `SYSTEM_ALERT_WINDOW`) without external `adb`.
//!
//! Pattern: Adapter (`adb_client` direct USB + TCP/Wi-Fi)
//! Where: crates/bleconnect-platform/src/android_setup.rs
//! Why: Users shouldn't have to install `android-tools` or run terminal commands
//!      to enable background Phone -> PC clipboard sync. `adb_client` speaks the
//!      ADB protocol directly over USB or TCP in Rust on both Linux and Windows.
//! Rejected alternative: shelling out to system `adb` binary (breaks for users
//!      without Android SDK / platform-tools installed).

use std::net::{IpAddr, SocketAddr};

use adb_client::server::ADBServer;
use adb_client::tcp::ADBTcpDevice;
use adb_client::usb::ADBUSBDevice;
use adb_client::ADBDeviceExt;
use async_trait::async_trait;
use bleconnect_core::ports::{AndroidSetupPort, PortError};
use tracing::info;

pub const ANDROID_PACKAGE: &str = "org.bleconnect.app";
pub const CMD_GRANT_READ_LOGS: &str =
    "pm grant org.bleconnect.app android.permission.READ_LOGS";
pub const CMD_GRANT_OVERLAY: &str =
    "appops set org.bleconnect.app SYSTEM_ALERT_WINDOW allow";
pub const DEFAULT_ADB_TCP_PORT: u16 = 5555;

/// Parse a user-entered `IP:PORT` or bare `IP` (defaulting to port `5555`).
pub fn parse_tcp_address(input: &str) -> Result<SocketAddr, PortError> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err(PortError::Connection(
            "Enter your phone's IP:PORT (from Developer Options -> Wireless debugging)".into(),
        ));
    }
    if let Ok(addr) = trimmed.parse::<SocketAddr>() {
        return Ok(addr);
    }
    if let Ok(ip) = trimmed.parse::<IpAddr>() {
        return Ok(SocketAddr::new(ip, DEFAULT_ADB_TCP_PORT));
    }
    Err(PortError::Connection(format!(
        "Invalid IP:PORT address '{trimmed}' (example: 192.168.1.50:5555)"
    )))
}

fn run_grant_commands<D: ADBDeviceExt>(device: &D) -> Result<(), PortError> {
    for cmd in [CMD_GRANT_READ_LOGS, CMD_GRANT_OVERLAY] {
        let mut stdout = Vec::new();
        let mut stderr = Vec::new();
        let exit = device
            .shell_command(cmd, Some(&mut stdout), Some(&mut stderr))
            .map_err(|e| PortError::Connection(format!("ADB shell failed for `{cmd}`: {e}")))?;

        let out_str = String::from_utf8_lossy(&stdout).trim().to_string();
        let err_str = String::from_utf8_lossy(&stderr).trim().to_string();
        if let Some(code) = exit {
            if code != 0 {
                let detail = if !err_str.is_empty() { err_str } else { out_str };
                return Err(PortError::Connection(format!(
                    "Android rejected `{cmd}` (exit {code}): {detail}"
                )));
            }
        }
        if out_str.contains("SecurityException")
            || out_str.contains("Unknown package")
            || err_str.contains("SecurityException")
        {
            let detail = if !err_str.is_empty() { err_str } else { out_str };
            return Err(PortError::Connection(format!(
                "Permission grant failed: {detail}"
            )));
        }
        info!("ADB granted via `{cmd}`");
    }
    Ok(())
}

pub struct RustAdbSetup;

#[async_trait]
impl AndroidSetupPort for RustAdbSetup {
    async fn grant_seamless_clipboard_usb(&self) -> Result<String, PortError> {
        tokio::task::spawn_blocking(|| {
            // Try direct pure-Rust USB ADB first (no external `adb` daemon needed).
            match ADBUSBDevice::autodetect() {
                Ok(dev) => {
                    run_grant_commands(&dev)?;
                    Ok("Seamless clipboard permissions granted via USB! You can unplug the cable."
                        .to_string())
                }
                Err(usb_err) => {
                    // If a local ADB server is already holding the USB interface,
                    // talk to it over 127.0.0.1:5037 (still pure Rust, no CLI spawn).
                    let mut server = ADBServer::default();
                    match server.get_device() {
                        Ok(dev) => {
                            run_grant_commands(&dev)?;
                            Ok("Seamless clipboard permissions granted via USB! You can unplug the cable."
                                .to_string())
                        }
                        Err(_) => Err(PortError::Connection(format!(
                            "Could not connect to Android device over USB ({usb_err}). Enable USB debugging, connect the cable, and accept the RSA prompt on your phone."
                        ))),
                    }
                }
            }
        })
        .await
        .map_err(|e| PortError::Connection(e.to_string()))?
    }

    async fn grant_seamless_clipboard_tcp(&self, address: &str) -> Result<String, PortError> {
        let addr = parse_tcp_address(address)?;
        tokio::task::spawn_blocking(move || {
            let dev = ADBTcpDevice::new(addr).map_err(|e| {
                PortError::Connection(format!(
                    "Could not connect to {addr} over ADB TCP ({e}). Make sure Wireless debugging / ADB over TCP is enabled on the phone."
                ))
            })?;
            run_grant_commands(&dev)?;
            Ok(format!(
                "Seamless clipboard permissions granted via Wi-Fi ({addr})!"
            ))
        })
        .await
        .map_err(|e| PortError::Connection(e.to_string()))?
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_tcp_address_handles_ip_port_and_defaults() {
        assert_eq!(
            parse_tcp_address("192.168.1.50:37891").unwrap().to_string(),
            "192.168.1.50:37891"
        );
        assert_eq!(
            parse_tcp_address(" 192.168.1.50 ").unwrap().to_string(),
            "192.168.1.50:5555"
        );
        assert!(parse_tcp_address("").is_err());
        assert!(parse_tcp_address("not-an-ip").is_err());
    }
}
