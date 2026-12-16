//! UI-agnostic presentation layer: `AppSnapshot` view model and `AppController` facade.
//!
//! Pattern: Facade + Observer (`tokio::sync::watch`)
//! Where: crates/bleconnect-core/src/presentation.rs
//! Why: Both the `ksni` system tray and the Material 3 `egui` window need a
//!      single entry point for actions and a reactive state snapshot without
//!      coupling to Bluetooth/OS adapters.
//! Rejected alternative: passing raw adapters into UI widgets (leaks BlueZ
//!      and filesystem errors into views and makes UI logic untestable).

use std::sync::Arc;
use tokio::sync::{watch, Mutex};

use crate::clipboard_service::ClipboardService;
use crate::ports::{
    AndroidSetupPort, AppSettings, AutostartPort, BatteryInfo, BluetoothDevice,
    CommandExecutionResult, CommandExecutorPort, ConnectionState, FileSource, NotificationPort,
    PairingPort, PeerInfo, PhoneNotification, PortError, RemoteCommand, RemoteCommandSummary,
    SettingsStore, TransferPhase, TransferProgress, TrustedDeviceStore,
};
use crate::session::Session;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AppSnapshot {
    pub connection_state: ConnectionState,
    pub peer: Option<PeerInfo>,
    pub peer_battery: Option<BatteryInfo>,
    pub settings: AppSettings,
    pub trusted_devices: Vec<PeerInfo>,
    pub discovered_devices: Vec<BluetoothDevice>,
    pub discovering: bool,
    pub active_transfer: Option<TransferProgress>,
    pub recent_transfers: Vec<TransferProgress>,
    pub last_error: Option<String>,
    pub last_status: Option<String>,
    pub dark_theme: bool,
    pub adb_setup_busy: bool,
}

impl Default for AppSnapshot {
    fn default() -> Self {
        Self {
            connection_state: ConnectionState::Stopped,
            peer: None,
            peer_battery: None,
            settings: AppSettings::default(),
            trusted_devices: Vec::new(),
            discovered_devices: Vec::new(),
            discovering: false,
            active_transfer: None,
            recent_transfers: Vec::new(),
            last_error: None,
            last_status: None,
            dark_theme: true,
            adb_setup_busy: false,
        }
    }
}

pub struct AppController {
    state_tx: watch::Sender<AppSnapshot>,
    state_rx: watch::Receiver<AppSnapshot>,
    session: Mutex<Option<Arc<Session>>>,
    clipboard: Arc<ClipboardService>,
    settings_store: Arc<dyn SettingsStore>,
    trusted_store: Arc<dyn TrustedDeviceStore>,
    autostart: Arc<dyn AutostartPort>,
    pairing: Option<Arc<dyn PairingPort>>,
    android_setup: Option<Arc<dyn AndroidSetupPort>>,
    command_executor: Option<Arc<dyn CommandExecutorPort>>,
    notification_port: Option<Arc<dyn NotificationPort>>,
    default_commands: Vec<RemoteCommand>,
}

impl AppController {
    pub fn new(
        clipboard: Arc<ClipboardService>,
        settings_store: Arc<dyn SettingsStore>,
        trusted_store: Arc<dyn TrustedDeviceStore>,
        autostart: Arc<dyn AutostartPort>,
    ) -> Arc<Self> {
        Self::with_adapters(clipboard, settings_store, trusted_store, autostart, None, None)
    }

    pub fn with_pairing(
        clipboard: Arc<ClipboardService>,
        settings_store: Arc<dyn SettingsStore>,
        trusted_store: Arc<dyn TrustedDeviceStore>,
        autostart: Arc<dyn AutostartPort>,
        pairing: Option<Arc<dyn PairingPort>>,
    ) -> Arc<Self> {
        Self::with_adapters(
            clipboard,
            settings_store,
            trusted_store,
            autostart,
            pairing,
            None,
        )
    }

    pub fn with_adapters(
        clipboard: Arc<ClipboardService>,
        settings_store: Arc<dyn SettingsStore>,
        trusted_store: Arc<dyn TrustedDeviceStore>,
        autostart: Arc<dyn AutostartPort>,
        pairing: Option<Arc<dyn PairingPort>>,
        android_setup: Option<Arc<dyn AndroidSetupPort>>,
    ) -> Arc<Self> {
        Self::with_full_adapters(
            clipboard,
            settings_store,
            trusted_store,
            autostart,
            pairing,
            android_setup,
            None,
            None,
            Vec::new(),
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub fn with_full_adapters(
        clipboard: Arc<ClipboardService>,
        settings_store: Arc<dyn SettingsStore>,
        trusted_store: Arc<dyn TrustedDeviceStore>,
        autostart: Arc<dyn AutostartPort>,
        pairing: Option<Arc<dyn PairingPort>>,
        android_setup: Option<Arc<dyn AndroidSetupPort>>,
        command_executor: Option<Arc<dyn CommandExecutorPort>>,
        notification_port: Option<Arc<dyn NotificationPort>>,
        default_commands: Vec<RemoteCommand>,
    ) -> Arc<Self> {
        let (state_tx, state_rx) = watch::channel(AppSnapshot::default());
        Arc::new(Self {
            state_tx,
            state_rx,
            session: Mutex::new(None),
            clipboard,
            settings_store,
            trusted_store,
            autostart,
            pairing,
            android_setup,
            command_executor,
            notification_port,
            default_commands,
        })
    }

    pub fn subscribe(&self) -> watch::Receiver<AppSnapshot> {
        self.state_rx.clone()
    }

    pub fn snapshot(&self) -> AppSnapshot {
        self.state_rx.borrow().clone()
    }

    pub async fn initialize(&self) {
        let settings = self.settings_store.load().await.unwrap_or_default();
        let autostart = self
            .autostart
            .is_enabled()
            .await
            .unwrap_or(settings.autostart);
        let mut merged = settings;
        merged.autostart = autostart;
        if !merged.commands_customized && merged.commands.is_empty() && !self.default_commands.is_empty() {
            merged.commands = self.default_commands.clone();
            let _ = self.settings_store.save(&merged).await;
        }
        self.clipboard.set_enabled(merged.clipboard_enabled).await;
        let trusted = self.trusted_store.list().await.unwrap_or_default();
        self.update(|s| {
            s.settings = merged;
            s.trusted_devices = trusted;
        });
    }

    pub async fn attach_session(&self, session: Arc<Session>) {
        *self.session.lock().await = Some(session);
    }

    pub async fn detach_session(&self) {
        *self.session.lock().await = None;
        self.update(|s| {
            s.peer_battery = None;
            s.active_transfer = None;
        });
    }

    /// Detach the active session only if it is still `expected` (prevents a
    /// stale session task from clearing a newly attached session on rapid reconnect).
    pub async fn detach_session_if(&self, expected: &Arc<Session>) {
        let mut guard = self.session.lock().await;
        if guard
            .as_ref()
            .map(|cur| Arc::ptr_eq(cur, expected))
            .unwrap_or(false)
        {
            *guard = None;
            drop(guard);
            self.update(|s| {
                s.peer_battery = None;
                s.active_transfer = None;
            });
        }
    }

    pub fn set_peer_battery(&self, battery: Option<BatteryInfo>) {
        self.update(|s| {
            s.peer_battery = battery;
        });
    }

    pub fn set_connection_state(&self, state: ConnectionState, peer: Option<PeerInfo>) {
        self.update(|s| {
            s.connection_state = state;
            s.peer = peer;
            if state == ConnectionState::Connected {
                s.last_error = None;
            } else {
                s.peer_battery = None;
            }
        });
    }

    pub fn record_transfer_progress(&self, progress: TransferProgress) {
        let terminal = matches!(
            progress.phase,
            TransferPhase::Completed | TransferPhase::Failed | TransferPhase::Cancelled
        );
        self.update(|s| {
            if terminal {
                s.active_transfer = None;
                s.recent_transfers.insert(0, progress);
                s.recent_transfers.truncate(20);
            } else {
                s.active_transfer = Some(progress);
            }
        });
    }

    pub fn set_error(&self, message: Option<String>) {
        self.update(|s| s.last_error = message);
    }

    pub fn set_status(&self, message: Option<String>) {
        self.update(|s| s.last_status = message);
    }

    pub fn toggle_theme(&self) {
        self.update(|s| s.dark_theme = !s.dark_theme);
    }

    pub async fn toggle_clipboard(&self, enabled: bool) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.clipboard_enabled = enabled;
        self.settings_store.save(&settings).await?;
        self.clipboard.set_enabled(enabled).await;
        self.update(|s| s.settings = settings);
        Ok(())
    }

    pub async fn toggle_notifications(&self, enabled: bool) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.notifications_enabled = enabled;
        self.settings_store.save(&settings).await?;
        self.update(|s| s.settings = settings);
        Ok(())
    }

    pub async fn toggle_skip_running_app_notifications(
        &self,
        enabled: bool,
    ) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.skip_running_app_notifications = enabled;
        self.settings_store.save(&settings).await?;
        self.update(|s| s.settings = settings);
        Ok(())
    }

    pub async fn handle_phone_notification(&self, notification: PhoneNotification) {
        let settings = self.snapshot().settings;
        if !settings.notifications_enabled {
            return;
        }
        if let Some(ref port) = self.notification_port {
            if settings.skip_running_app_notifications
                && port
                    .is_app_running(&notification.package, &notification.app_name)
                    .await
            {
                return;
            }
            let _ = port.show(&notification).await;
        }
    }

    pub async fn handle_phone_notification_removed(&self, id: &str) {
        if let Some(ref port) = self.notification_port {
            let _ = port.dismiss(id).await;
        }
    }

    pub async fn set_download_dir(&self, path: String) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.download_dir = path;
        self.settings_store.save(&settings).await?;
        self.update(|s| s.settings = settings);
        Ok(())
    }

    pub async fn set_autostart(&self, enabled: bool) -> Result<(), PortError> {
        self.autostart.set_enabled(enabled).await?;
        let mut settings = self.snapshot().settings;
        settings.autostart = enabled;
        self.settings_store.save(&settings).await?;
        self.update(|s| s.settings = settings);
        Ok(())
    }

    pub async fn send_clipboard_text(&self, text: &str) -> Result<(), PortError> {
        let session = self.session.lock().await.clone();
        match session {
            Some(s) => s.send_clipboard(text).await,
            None => Err(PortError::Connection("not connected to phone".into())),
        }
    }

    pub async fn send_file(&self, source: &dyn FileSource) -> Result<String, PortError> {
        let session = self.session.lock().await.clone();
        match session {
            Some(s) => s.send_file(source).await,
            None => Err(PortError::Connection("not connected to phone".into())),
        }
    }

    pub async fn cancel_transfer(&self) {
        if let Some(session) = self.session.lock().await.clone() {
            session.cancel_active_transfer().await;
        }
    }

    pub async fn find_phone(&self) -> Result<(), PortError> {
        let session = self.session.lock().await.clone();
        match session {
            Some(s) => s.send_find_phone(30, 1.0).await,
            None => Err(PortError::Connection("not connected to phone".into())),
        }
    }

    pub async fn stop_find_phone(&self) -> Result<(), PortError> {
        let session = self.session.lock().await.clone();
        match session {
            Some(s) => s.send_find_phone_stop().await,
            None => Err(PortError::Connection("not connected to phone".into())),
        }
    }

    pub async fn discover_devices(&self, timeout_secs: f64) -> Result<(), PortError> {
        let Some(ref pairing) = self.pairing else {
            return Err(PortError::Unavailable("pairing adapter unavailable".into()));
        };
        self.update(|s| {
            s.discovering = true;
            s.last_error = None;
        });
        let result = pairing.discover(timeout_secs).await;
        match result {
            Ok(devices) => {
                self.update(|s| {
                    s.discovering = false;
                    s.discovered_devices = devices;
                });
                Ok(())
            }
            Err(err) => {
                self.update(|s| {
                    s.discovering = false;
                    s.last_error = Some(err.to_string());
                });
                Err(err)
            }
        }
    }

    pub async fn pair_device(&self, address: &str) -> Result<PeerInfo, PortError> {
        let Some(ref pairing) = self.pairing else {
            return Err(PortError::Unavailable("pairing adapter unavailable".into()));
        };
        let dev = pairing.pair(address).await?;
        let peer = PeerInfo {
            address: dev.address,
            name: dev.name,
        };
        self.trusted_store.save(peer.clone()).await?;
        let trusted = self.trusted_store.list().await?;
        self.update(|s| {
            s.trusted_devices = trusted;
            s.last_status = Some(format!("Trusted {}", peer.name));
        });
        Ok(peer)
    }

    pub async fn forget_device(&self, address: &str) -> Result<(), PortError> {
        self.trusted_store.remove(address).await?;
        let trusted = self.trusted_store.list().await?;
        self.update(|s| s.trusted_devices = trusted);
        Ok(())
    }

    pub async fn sync_commands_to_peer(&self) -> Result<(), PortError> {
        let session = self.session.lock().await.clone();
        let Some(s) = session else {
            return Ok(());
        };
        let summaries: Vec<RemoteCommandSummary> = self
            .snapshot()
            .settings
            .commands
            .iter()
            .map(RemoteCommandSummary::from)
            .collect();
        s.send_commands_sync(&summaries).await
    }

    pub async fn add_command(&self, name: String, command: String) -> Result<(), PortError> {
        let clean_name = name.trim().to_string();
        let clean_cmd = command.trim().to_string();
        if clean_name.is_empty() || clean_cmd.is_empty() {
            return Err(PortError::Storage(
                "Command name and shell command cannot be empty".into(),
            ));
        }
        let mut settings = self.snapshot().settings;
        let id = format!("cmd-{}", uuid::Uuid::new_v4().simple());
        settings.commands.push(RemoteCommand {
            id,
            name: clean_name.clone(),
            command: clean_cmd,
        });
        settings.commands_customized = true;
        self.settings_store.save(&settings).await?;
        self.update(|s| {
            s.settings = settings;
            s.last_status = Some(format!("Added command: {clean_name}"));
            s.last_error = None;
        });
        let _ = self.sync_commands_to_peer().await;
        Ok(())
    }

    pub async fn remove_command(&self, id: &str) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.commands.retain(|c| c.id != id);
        settings.commands_customized = true;
        self.settings_store.save(&settings).await?;
        self.update(|s| {
            s.settings = settings;
            s.last_status = Some("Command removed".into());
        });
        let _ = self.sync_commands_to_peer().await;
        Ok(())
    }

    pub async fn reset_default_commands(&self) -> Result<(), PortError> {
        let mut settings = self.snapshot().settings;
        settings.commands = self.default_commands.clone();
        settings.commands_customized = false;
        self.settings_store.save(&settings).await?;
        self.update(|s| {
            s.settings = settings;
            s.last_status = Some("Restored default commands".into());
            s.last_error = None;
        });
        let _ = self.sync_commands_to_peer().await;
        Ok(())
    }

    /// Execute a command strictly from the local PC allowlist by `command_id`.
    /// Sends `command_result` back to the peer if `notify_peer` is true.
    pub async fn run_command_by_id(
        &self,
        command_id: &str,
        notify_peer: bool,
    ) -> CommandExecutionResult {
        let found = self
            .snapshot()
            .settings
            .commands
            .into_iter()
            .find(|c| c.id == command_id);

        let result = match (found, &self.command_executor) {
            (Some(cmd), Some(exec)) => {
                self.set_status(Some(format!("Running command: {}", cmd.name)));
                exec.execute(&cmd.command).await
            }
            (None, _) => CommandExecutionResult {
                ok: false,
                exit_code: None,
                message: format!("unknown command id: {command_id}"),
            },
            (_, None) => CommandExecutionResult {
                ok: false,
                exit_code: None,
                message: "command executor unavailable".into(),
            },
        };

        if result.ok {
            let suffix = if result.message.is_empty() {
                String::new()
            } else {
                format!(": {}", result.message)
            };
            self.set_status(Some(format!("Command succeeded{suffix}")));
        } else {
            self.set_error(Some(format!("Command failed: {}", result.message)));
        }

        if notify_peer {
            if let Some(s) = self.session.lock().await.clone() {
                let _ = s.send_command_result(command_id, &result).await;
            }
        }
        result
    }

    pub async fn grant_seamless_clipboard_usb(&self) -> Result<String, PortError> {
        let Some(ref setup) = self.android_setup else {
            return Err(PortError::Unavailable(
                "Android ADB setup adapter unavailable".into(),
            ));
        };
        self.update(|s| {
            s.adb_setup_busy = true;
            s.last_error = None;
            s.last_status = Some("Connecting to Android device via USB ADB...".into());
        });
        let result = setup.grant_seamless_clipboard_usb().await;
        match result {
            Ok(msg) => {
                self.update(|s| {
                    s.adb_setup_busy = false;
                    s.last_status = Some(msg.clone());
                });
                Ok(msg)
            }
            Err(err) => {
                self.update(|s| {
                    s.adb_setup_busy = false;
                    s.last_error = Some(err.to_string());
                });
                Err(err)
            }
        }
    }

    pub async fn grant_seamless_clipboard_tcp(&self, address: &str) -> Result<String, PortError> {
        let Some(ref setup) = self.android_setup else {
            return Err(PortError::Unavailable(
                "Android ADB setup adapter unavailable".into(),
            ));
        };
        self.update(|s| {
            s.adb_setup_busy = true;
            s.last_error = None;
            s.last_status = Some(format!("Connecting to {address} via ADB TCP...") );
        });
        let result = setup.grant_seamless_clipboard_tcp(address).await;
        match result {
            Ok(msg) => {
                self.update(|s| {
                    s.adb_setup_busy = false;
                    s.last_status = Some(msg.clone());
                });
                Ok(msg)
            }
            Err(err) => {
                self.update(|s| {
                    s.adb_setup_busy = false;
                    s.last_error = Some(err.to_string());
                });
                Err(err)
            }
        }
    }

    fn update<F: FnOnce(&mut AppSnapshot)>(&self, f: F) {
        self.state_tx.send_modify(f);
    }
}
