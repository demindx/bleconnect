//! Application ports and domain value types (no platform or UI dependencies).

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::sync::mpsc;

use crate::protocol::Packet;

#[derive(Debug, Error)]
pub enum PortError {
    #[error("{0}")]
    Connection(String),
    #[error("{0}")]
    Storage(String),
    #[error("{0}")]
    Unavailable(String),
    #[error("{0}")]
    Protocol(#[from] crate::protocol::ProtocolError),
    #[error("{0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PeerInfo {
    pub address: String,
    pub name: String,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct BatteryInfo {
    pub level: u8,
    pub charging: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PhoneNotification {
    pub id: String,
    pub app_name: String,
    pub package: String,
    pub title: String,
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct BluetoothDevice {
    pub address: String,
    pub name: String,
    pub paired: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClipboardSnapshot {
    pub text: String,
    pub sensitive: bool,
}

/// User-configured PC shell command (stored strictly on the PC allowlist).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RemoteCommand {
    pub id: String,
    pub name: String,
    pub command: String,
}

/// Wire-safe summary sent to the trusted Android phone (never includes shell text).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RemoteCommandSummary {
    pub id: String,
    pub name: String,
}

impl From<&RemoteCommand> for RemoteCommandSummary {
    fn from(c: &RemoteCommand) -> Self {
        Self {
            id: c.id.clone(),
            name: c.name.clone(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CommandExecutionResult {
    pub ok: bool,
    pub exit_code: Option<i32>,
    pub message: String,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AppSettings {
    pub clipboard_enabled: bool,
    #[serde(default = "default_true")]
    pub notifications_enabled: bool,
    #[serde(default = "default_true")]
    pub skip_running_app_notifications: bool,
    pub download_dir: String,
    pub autostart: bool,
    #[serde(default)]
    pub commands: Vec<RemoteCommand>,
    #[serde(default)]
    pub commands_customized: bool,
}

impl Default for AppSettings {
    fn default() -> Self {
        Self {
            clipboard_enabled: true,
            notifications_enabled: true,
            skip_running_app_notifications: true,
            download_dir: "~/Downloads/bleconnect".to_string(),
            autostart: false,
            commands: Vec::new(),
            commands_customized: false,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ConnectionState {
    Stopped,
    Listening,
    Connected,
    Backoff,
}

impl ConnectionState {
    pub fn label(self) -> &'static str {
        match self {
            Self::Stopped => "Stopped",
            Self::Listening => "Waiting for phone",
            Self::Connected => "Connected",
            Self::Backoff => "Reconnecting",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferDirection {
    Send,
    Receive,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TransferPhase {
    Idle,
    Offering,
    AwaitingAccept,
    Sending,
    Receiving,
    Verifying,
    Completed,
    Failed,
    Cancelled,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TransferProgress {
    pub transfer_id: String,
    pub name: String,
    pub direction: TransferDirection,
    pub phase: TransferPhase,
    pub bytes_transferred: u64,
    pub total_bytes: u64,
    pub error: Option<String>,
}

/// Transport-neutral packet link (BLE GATT or RFCOMM).
#[async_trait]
pub trait PacketLink: Send + Sync {
    async fn send(&self, packet: Packet) -> Result<(), PortError>;
    async fn receive(&self) -> Result<Packet, PortError>;
    async fn close(&self) -> Result<(), PortError>;
}

/// Platform clipboard read/write port.
#[async_trait]
pub trait ClipboardPort: Send + Sync {
    async fn read_text(&self) -> Result<Option<ClipboardSnapshot>, PortError>;
    async fn write_text(&self, text: &str) -> Result<(), PortError>;
}

/// Emits local clipboard snapshots on change.
#[async_trait]
pub trait ClipboardWatcher: Send + Sync {
    async fn watch(&self, tx: mpsc::Sender<ClipboardSnapshot>) -> Result<(), PortError>;
}

/// Readable local file source for outgoing transfers.
#[async_trait]
pub trait FileSource: Send + Sync {
    fn name(&self) -> &str;
    fn size(&self) -> u64;
    fn mime(&self) -> &str;
    async fn sha256(&self) -> Result<String, PortError>;
    async fn read_chunk(&self, offset: u64, length: usize) -> Result<Vec<u8>, PortError>;
}

/// Atomic local file sink for incoming transfers.
#[async_trait]
pub trait FileSink: Send + Sync {
    async fn write(&self, data: &[u8]) -> Result<(), PortError>;
    async fn finish(&self, sha256: &str) -> Result<String, PortError>;
    async fn abort(&self) -> Result<(), PortError>;
}

#[async_trait]
pub trait FileSinkFactory: Send + Sync {
    async fn open(&self, name: &str, size: u64) -> Result<Box<dyn FileSink>, PortError>;
}

#[async_trait]
pub trait TrustedDeviceStore: Send + Sync {
    async fn list(&self) -> Result<Vec<PeerInfo>, PortError>;
    async fn save(&self, peer: PeerInfo) -> Result<(), PortError>;
    async fn remove(&self, address: &str) -> Result<(), PortError>;
    async fn is_trusted(&self, address: &str) -> Result<bool, PortError> {
        let target = address.to_uppercase();
        Ok(self
            .list()
            .await?
            .into_iter()
            .any(|p| p.address.to_uppercase() == target))
    }
}

#[async_trait]
pub trait SettingsStore: Send + Sync {
    async fn load(&self) -> Result<AppSettings, PortError>;
    async fn save(&self, settings: &AppSettings) -> Result<(), PortError>;
}

#[async_trait]
pub trait AutostartPort: Send + Sync {
    async fn is_enabled(&self) -> Result<bool, PortError>;
    async fn set_enabled(&self, enabled: bool) -> Result<(), PortError>;
}

#[async_trait]
pub trait PairingPort: Send + Sync {
    async fn discover(&self, timeout_secs: f64) -> Result<Vec<BluetoothDevice>, PortError>;
    async fn pair(&self, address: &str) -> Result<BluetoothDevice, PortError>;
}

/// Accepts incoming Bluetooth Classic RFCOMM connections.
#[async_trait]
pub trait RfcommAcceptor: Send + Sync {
    async fn accept(&self) -> Result<(PeerInfo, Box<dyn PacketLink>), PortError>;
}

/// Grants optional Android permissions (`READ_LOGS`, `SYSTEM_ALERT_WINDOW`)
/// for seamless background Phone -> PC clipboard sync via built-in ADB.
#[async_trait]
pub trait AndroidSetupPort: Send + Sync {
    async fn grant_seamless_clipboard_usb(&self) -> Result<String, PortError>;
    async fn grant_seamless_clipboard_tcp(&self, address: &str) -> Result<String, PortError>;
}

/// Executes an allowlisted shell command on the local PC.
#[async_trait]
pub trait CommandExecutorPort: Send + Sync {
    async fn execute(&self, command: &str) -> CommandExecutionResult;
}

/// Displays and dismisses mirrored Android phone notifications on the desktop.
#[async_trait]
pub trait NotificationPort: Send + Sync {
    async fn show(&self, notification: &PhoneNotification) -> Result<(), PortError>;
    async fn dismiss(&self, id: &str) -> Result<(), PortError>;

    /// Returns true if a desktop equivalent of the Android app is currently
    /// running on this PC (used to suppress duplicate notifications).
    async fn is_app_running(&self, _package: &str, _app_name: &str) -> bool {
        false
    }
}
