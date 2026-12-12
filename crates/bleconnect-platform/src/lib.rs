//! Cross-platform OS adapters for BLEConnect (Linux + Windows).
//!
//! Pattern: Abstract Factory / Conditional Platform Selection
//! Where: crates/bleconnect-platform/src/lib.rs
//! Why: `bleconnect-desktop` should only depend on `bleconnect-core` ports and
//!      factory functions here, without knowing which OS backend (BlueZ vs Win32
//!      Winsock2, Wayland/X11 vs Win32 clipboard, XDG vs Registry autostart) is
//!      compiled in.
//! Rejected alternative: separate `bleconnect-linux` and `bleconnect-windows`
//!      crates (causes unnecessary cross-crate coupling for shared filesystem
//!      and JSON storage adapters and spreads `#[cfg(target_os)]` into `main.rs`).

pub mod android_setup;
pub mod commands;
pub mod filesystem;
pub mod notifications;
pub mod settings;
pub mod trusted_devices;
pub mod util;

#[cfg(target_os = "linux")]
pub mod linux;
#[cfg(target_os = "windows")]
pub mod windows;

use std::sync::Arc;

use bleconnect_core::ports::{
    AndroidSetupPort, AutostartPort, ClipboardPort, ClipboardSnapshot, ClipboardWatcher,
    CommandExecutorPort, NotificationPort, PairingPort, PortError, RemoteCommand, RfcommAcceptor,
};
use tracing::warn;

struct NullClipboard;

#[async_trait::async_trait]
impl ClipboardPort for NullClipboard {
    async fn read_text(&self) -> Result<Option<ClipboardSnapshot>, PortError> {
        Ok(None)
    }
    async fn write_text(&self, _text: &str) -> Result<(), PortError> {
        Err(PortError::Unavailable("clipboard_unavailable".into()))
    }
}

/// Returns the local machine hostname for RFCOMM `hello` / `hello_ack`.
pub fn hostname() -> String {
    #[cfg(target_os = "windows")]
    {
        std::env::var("COMPUTERNAME")
            .ok()
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "windows".to_string())
    }
    #[cfg(not(target_os = "windows"))]
    {
        std::fs::read_to_string("/etc/hostname")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .unwrap_or_else(|| "linux".to_string())
    }
}

/// Returns the platform Bluetooth Classic RFCOMM v2 server acceptor.
pub fn rfcomm_acceptor() -> Arc<dyn RfcommAcceptor> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(linux::rfcomm::BluezRfcommServer::new())
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(windows::rfcomm::WindowsRfcommServer::new())
    }
}

/// Returns the platform Bluetooth discovery/pairing adapter.
pub fn pairing() -> Arc<dyn PairingPort> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(linux::pairing::BluezPairingAdapter)
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(windows::pairing::WindowsPairingAdapter)
    }
}

/// Returns the platform login autostart adapter.
pub fn autostart() -> Arc<dyn AutostartPort> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(linux::autostart::XdgAutostart::default_entry())
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(windows::autostart::WindowsAutostart::default_entry())
    }
}

/// Returns the built-in pure-Rust ADB setup adapter (Linux + Windows).
pub fn android_setup() -> Arc<dyn AndroidSetupPort> {
    Arc::new(android_setup::RustAdbSetup)
}

/// Returns the local PC shell command executor (Linux `sh -c`, Windows `cmd /C`).
pub fn command_executor() -> Arc<dyn CommandExecutorPort> {
    Arc::new(commands::ShellCommandExecutor)
}

/// Returns the 4 OS-appropriate default remote commands.
pub fn default_commands() -> Vec<RemoteCommand> {
    commands::default_commands()
}

/// Returns the platform desktop notification adapter (Linux D-Bus / Windows Toast).
pub fn notifications() -> Arc<dyn NotificationPort> {
    Arc::new(notifications::DesktopNotificationAdapter::new())
}

/// Returns the platform clipboard reader/writer and optional change watcher.
pub fn clipboard() -> (Arc<dyn ClipboardPort>, Option<Arc<dyn ClipboardWatcher>>) {
    #[cfg(target_os = "linux")]
    {
        match linux::clipboard::LinuxClipboard::detect().map(Arc::new) {
            Some(c) => {
                let watcher: Arc<dyn ClipboardWatcher> =
                    Arc::new(linux::clipboard::LinuxClipboardWatcher::new(Arc::clone(&c)));
                (c, Some(watcher))
            }
            None => {
                warn!("no Wayland/X11 clipboard tool found; clipboard sync disabled");
                (Arc::new(NullClipboard), None)
            }
        }
    }
    #[cfg(target_os = "windows")]
    {
        match windows::clipboard::WindowsClipboard::new().map(Arc::new) {
            Ok(c) => {
                let watcher: Arc<dyn ClipboardWatcher> =
                    Arc::new(windows::clipboard::WindowsClipboardWatcher::new(Arc::clone(&c)));
                (c, Some(watcher))
            }
            Err(err) => {
                warn!("Windows clipboard unavailable ({err}); clipboard sync disabled");
                (Arc::new(NullClipboard), None)
            }
        }
    }
}
