//! Composition root and CLI entry point for the pure-Rust RFCOMM BLEConnect
//! desktop companion (Linux + Windows).

mod settings_window;
mod single_instance;
mod theme;
mod tray;
#[cfg(target_os = "windows")]
mod tray_windows;

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use bleconnect_core::clipboard_service::ClipboardService;
use bleconnect_core::connection_manager::ConnectionManager;
use bleconnect_core::file_transfer_service::FileTransferService;
use bleconnect_core::pairing_service::PairingService;
use bleconnect_core::ports::{FileSink, FileSinkFactory, FileSource, PortError, TrustedDeviceStore};
use bleconnect_core::presentation::AppController;
use bleconnect_core::session::SessionEvent;
use bleconnect_platform::filesystem::{LocalFileSinkFactory, LocalFileSource};
use bleconnect_platform::settings::JsonSettingsStore;
use bleconnect_platform::trusted_devices::JsonTrustedDeviceStore;
use clap::{Parser, Subcommand};
use tokio::sync::{mpsc, watch};
use tracing::{info, warn};

use crate::tray::TrayCommand;

#[derive(Parser)]
#[command(
    name = "bleconnect",
    version,
    about = "Bluetooth RFCOMM sharing companion (pure Rust, Material 3 UI)"
)]
struct Cli {
    #[command(subcommand)]
    command: Option<Commands>,
}

#[derive(Subcommand)]
enum Commands {
    /// Discover Bluetooth devices
    Discover {
        #[arg(long, default_value_t = 8.0)]
        timeout: f64,
    },
    /// Pair and trust a Bluetooth device
    Pair {
        #[arg(long)]
        address: String,
    },
    /// Forget a trusted device
    Forget {
        #[arg(long)]
        address: String,
    },
    /// Accept one incoming RFCOMM file transfer (headless)
    RfcommServer {
        #[arg(long, default_value = "~/Downloads/bleconnect")]
        download_dir: String,
    },
    /// Send a file over RFCOMM to a trusted Android peer (waits for peer connection)
    SendFile {
        #[arg(long)]
        address: Option<String>,
        path: PathBuf,
    },
    /// Open only the Material 3 window without a system tray (quits when closed)
    Window,
    /// Start the system tray app and Material 3 egui window
    Tray {
        /// Open the Material 3 window immediately
        #[arg(long)]
        window: bool,
    },
    /// Grant READ_LOGS & Overlay permissions on Android via built-in Rust ADB
    GrantAndroidClipboard {
        /// Optional phone IP:PORT for ADB over TCP/Wi-Fi (omit for USB)
        #[arg(long)]
        tcp: Option<String>,
    },
}

fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("info")),
        )
        .init();

    let cli = Cli::parse();
    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .expect("failed to start tokio runtime");

    let command = cli.command.unwrap_or(Commands::Tray { window: true });
    match command {
        Commands::Tray { window } => run_tray_app(rt, window, true),
        Commands::Window => run_tray_app(rt, true, false),
        other => {
            if let Err(err) = rt.block_on(run_cli_command(other)) {
                eprintln!("error: {err}");
                std::process::exit(1);
            }
        }
    }
}

async fn run_cli_command(cmd: Commands) -> Result<(), PortError> {
    let trusted: Arc<dyn TrustedDeviceStore> = Arc::new(JsonTrustedDeviceStore::new(
        JsonTrustedDeviceStore::default_path(),
    ));
    let pairing = PairingService::new(bleconnect_platform::pairing(), Arc::clone(&trusted));

    match cmd {
        Commands::Discover { timeout } => {
            for dev in pairing.discover(timeout).await? {
                println!("{} {} (paired={})", dev.address, dev.name, dev.paired);
            }
        }
        Commands::Pair { address } => {
            let peer = pairing.pair_and_trust(&address).await?;
            println!("paired and trusted: {} {}", peer.address, peer.name);
        }
        Commands::Forget { address } => {
            pairing.forget(&address).await?;
            println!("forgot {address}");
        }
        Commands::RfcommServer { download_dir } => {
            let dir = LocalFileSinkFactory::expand_tilde(&download_dir);
            let factory = LocalFileSinkFactory::new(dir);
            let server = bleconnect_platform::rfcomm_acceptor();
            info!("waiting for incoming RFCOMM file transfer...");
            let (peer, link) = server.accept().await?;
            if !trusted.is_trusted(&peer.address).await? {
                let _ = link.close().await;
                return Err(PortError::Connection(format!(
                    "rejected untrusted RFCOMM peer: {}",
                    peer.address
                )));
            }
            info!("accepted RFCOMM connection from trusted peer {}", peer.address);
            let saved = FileTransferService::receive_file(link.as_ref(), &factory, None).await?;
            println!("saved: {saved}");
        }
        Commands::SendFile { address, path } => {
            if let Some(ref addr) = address {
                if !trusted.is_trusted(addr).await? {
                    return Err(PortError::Connection(format!(
                        "device {addr} is not trusted; run `bleconnect pair --address {addr}` first"
                    )));
                }
            }
            let source = LocalFileSource::open(path).await?;
            let server = bleconnect_platform::rfcomm_acceptor();
            info!("waiting for trusted Android peer to connect over RFCOMM...");
            let (peer, link) = server.accept().await?;
            if !trusted.is_trusted(&peer.address).await? {
                let _ = link.close().await;
                return Err(PortError::Connection(format!(
                    "rejected untrusted RFCOMM peer: {}",
                    peer.address
                )));
            }
            if let Some(ref want) = address {
                if !peer.address.eq_ignore_ascii_case(want) {
                    let _ = link.close().await;
                    return Err(PortError::Connection(format!(
                        "connected peer {} does not match --address {want}",
                        peer.address
                    )));
                }
            }
            let (session, mut events) = bleconnect_core::session::Session::new(
                link,
                bleconnect_platform::hostname(),
                None,
            );
            let runner = Arc::clone(&session);
            let run_task = tokio::spawn(async move {
                runner
                    .run(
                        bleconnect_core::session::HEARTBEAT_INTERVAL,
                        bleconnect_core::session::HEARTBEAT_TIMEOUT,
                    )
                    .await;
            });
            // Wait for the RFCOMM v2 handshake to complete before sending `file_offer`.
            loop {
                match events.recv().await {
                    Some(SessionEvent::Ready { .. }) => break,
                    Some(SessionEvent::Disconnected) | None => {
                        let _ = run_task.await;
                        return Err(PortError::Connection(
                            "session disconnected before handshake completed".into(),
                        ));
                    }
                    Some(SessionEvent::ErrorReceived { code, message }) => {
                        if code == "unsupported_version" || code == "protocol_error" {
                            let _ = session.close().await;
                            let _ = run_task.await;
                            return Err(PortError::Connection(format!(
                                "handshake rejected ({code}{})",
                                message.map(|m| format!(": {m}")).unwrap_or_default()
                            )));
                        }
                    }
                    Some(_) => {}
                }
            }
            let tx_id = session.send_file(&source).await?;
            let _ = session.close().await;
            let _ = run_task.await;
            println!("sent transfer_id={tx_id} to {}", peer.address);
        }
        Commands::GrantAndroidClipboard { tcp } => {
            let setup = bleconnect_platform::android_setup();
            let msg = match tcp {
                Some(addr) => setup.grant_seamless_clipboard_tcp(&addr).await?,
                None => setup.grant_seamless_clipboard_usb().await?,
            };
            println!("{msg}");
        }
        Commands::Tray { .. } | Commands::Window => unreachable!(),
    }
    Ok(())
}

fn run_tray_app(rt: tokio::runtime::Runtime, open_window_now: bool, with_tray: bool) {
    let activation_cmd = if open_window_now {
        single_instance::ActivationCommand::Show
    } else {
        single_instance::ActivationCommand::Ping
    };
    let single_instance = match single_instance::SingleInstance::acquire(activation_cmd) {
        Ok(single_instance::AcquireOutcome::ForwardedToExisting) => {
            info!("BLEConnect is already running; activated existing instance");
            return;
        }
        Ok(single_instance::AcquireOutcome::Primary(guard)) => Some(guard),
        Err(err) => {
            warn!("single-instance lock unavailable ({err}); continuing anyway");
            None
        }
    };

    let handle = rt.handle().clone();

    let (clip_port, clip_watcher) = bleconnect_platform::clipboard();
    let clipboard_svc = Arc::new(ClipboardService::new(clip_port, true));
    let settings_store = Arc::new(JsonSettingsStore::new(JsonSettingsStore::default_path()));
    let trusted_store: Arc<dyn TrustedDeviceStore> = Arc::new(JsonTrustedDeviceStore::new(
        JsonTrustedDeviceStore::default_path(),
    ));

    let controller = AppController::with_full_adapters(
        Arc::clone(&clipboard_svc),
        settings_store,
        Arc::clone(&trusted_store),
        bleconnect_platform::autostart(),
        Some(bleconnect_platform::pairing()),
        Some(bleconnect_platform::android_setup()),
        Some(bleconnect_platform::command_executor()),
        Some(bleconnect_platform::notifications()),
        bleconnect_platform::default_commands(),
    );
    rt.block_on(controller.initialize());

    let (stop_tx, stop_rx) = watch::channel(false);
    let (ui_tx, mut ui_rx) = mpsc::unbounded_channel();
    let (focus_tx, focus_rx) = watch::channel(0u64);
    let window_open = Arc::new(AtomicBool::new(false));

    let _instance_handle = single_instance.map(|guard| {
        let ui_tx_ipc = ui_tx.clone();
        let focus_tx_ipc = focus_tx.clone();
        let window_open_ipc = Arc::clone(&window_open);
        guard.spawn_listener(move |cmd| {
            if matches!(cmd, single_instance::ActivationCommand::Show) {
                focus_tx_ipc.send_modify(|n| *n = n.wrapping_add(1));
                if !window_open_ipc.load(Ordering::SeqCst) {
                    let _ = ui_tx_ipc.send(TrayCommand::OpenWindow);
                }
            }
        })
    });

    // Start platform system tray.
    #[cfg(target_os = "linux")]
    let linux_tray_handle = if with_tray {
        let tray = crate::tray::BleConnectTray::new(
            Arc::clone(&controller),
            handle.clone(),
            ui_tx.clone(),
            focus_tx.clone(),
            stop_tx.clone(),
        );
        let tray_service = ksni::TrayService::new(tray);
        let tray_handle = tray_service.handle();
        tray_service.spawn();

        let mut sub = controller.subscribe();
        let tray_handle_sub = tray_handle.clone();
        rt.spawn(async move {
            while sub.changed().await.is_ok() {
                tray_handle_sub.update(|_| {});
            }
        });
        Some(tray_handle)
    } else {
        None
    };

    #[cfg(target_os = "windows")]
    let windows_tray_handle = if with_tray {
        crate::tray_windows::spawn_windows_tray(
            Arc::clone(&controller),
            handle.clone(),
            ui_tx.clone(),
            focus_tx.clone(),
            stop_tx.clone(),
            stop_rx.clone(),
        )
    } else {
        None
    };

    // Start local clipboard watcher -> send to active RFCOMM session.
    if let Some(watcher) = clip_watcher {
        let clip_svc = Arc::clone(&clipboard_svc);
        let ctrl = Arc::clone(&controller);
        let (tx, mut rx) = mpsc::channel(16);
        rt.spawn(async move {
            let _ = watcher.watch(tx).await;
        });
        rt.spawn(async move {
            while let Some(snap) = rx.recv().await {
                if let Some(text) = clip_svc.prepare_outgoing(&snap).await {
                    if let Err(err) = ctrl.send_clipboard_text(&text).await {
                        warn!("clipboard send skipped: {err}");
                    }
                }
            }
        });
    }

    // Start persistent RFCOMM server manager loop.
    {
        let sink_factory: Arc<dyn FileSinkFactory> = Arc::new(DynamicFileSinkFactory {
            controller: Arc::clone(&controller),
        });
        let manager = ConnectionManager::new(
            bleconnect_platform::rfcomm_acceptor(),
            Arc::clone(&trusted_store),
            Some(sink_factory),
            bleconnect_platform::hostname(),
        );
        let ctrl = Arc::clone(&controller);
        let clip_svc = Arc::clone(&clipboard_svc);
        let stop_rx_conn = stop_rx.clone();

        rt.spawn(async move {
            manager
                .run(
                    stop_rx_conn,
                    |state, peer| {
                        info!(
                            "status: {} — {:?}",
                            state.label(),
                            peer.as_ref().map(|p| &p.name)
                        );
                        ctrl.set_connection_state(state, peer);
                    },
                    |session, mut events| {
                        let ctrl_inner = Arc::clone(&ctrl);
                        let clip_inner = Arc::clone(&clip_svc);
                        tokio::spawn(async move {
                            let session_ref = Arc::clone(&session);
                            ctrl_inner.attach_session(session).await;
                            while let Some(ev) = events.recv().await {
                                match ev {
                                    SessionEvent::Ready { peer_name } => {
                                        info!("RFCOMM session ready with {peer_name}");
                                        let _ = ctrl_inner.sync_commands_to_peer().await;
                                    }
                                    SessionEvent::ClipboardReceived(text) => {
                                        if let Err(err) = clip_inner.apply_incoming(&text).await {
                                            warn!("failed to apply incoming clipboard: {err}");
                                        }
                                    }
                                    SessionEvent::CommandRunRequested { command_id } => {
                                        let ctrl_cmd = Arc::clone(&ctrl_inner);
                                        tokio::spawn(async move {
                                            ctrl_cmd.run_command_by_id(&command_id, true).await;
                                        });
                                    }
                                    SessionEvent::BatteryUpdated(battery) => {
                                        ctrl_inner.set_peer_battery(Some(battery));
                                    }
                                    SessionEvent::NotificationReceived(notification) => {
                                        let ctrl_notif = Arc::clone(&ctrl_inner);
                                        tokio::spawn(async move {
                                            ctrl_notif.handle_phone_notification(notification).await;
                                        });
                                    }
                                    SessionEvent::NotificationRemoved { id } => {
                                        let ctrl_notif = Arc::clone(&ctrl_inner);
                                        tokio::spawn(async move {
                                            ctrl_notif.handle_phone_notification_removed(&id).await;
                                        });
                                    }
                                    SessionEvent::TransferProgress(p) => {
                                        ctrl_inner.record_transfer_progress(p);
                                    }
                                    SessionEvent::FileReceived { name, saved_path } => {
                                        info!("received file {name} -> {saved_path}");
                                        ctrl_inner
                                            .set_status(Some(format!("Saved {name} to Downloads")));
                                    }
                                    SessionEvent::ErrorReceived { code, message } => {
                                        ctrl_inner.set_error(Some(format!(
                                            "{code}{}",
                                            message
                                                .map(|m| format!(": {m}"))
                                                .unwrap_or_default()
                                        )));
                                    }
                                    SessionEvent::Disconnected => break,
                                }
                            }
                            ctrl_inner.detach_session_if(&session_ref).await;
                        });
                    },
                )
                .await;
        });
    }

    if open_window_now {
        let _ = ui_tx.send(TrayCommand::OpenWindow);
    }

    let stop_tx_sig = stop_tx.clone();
    let ui_tx_sig = ui_tx.clone();
    rt.spawn(async move {
        if tokio::signal::ctrl_c().await.is_ok() {
            let _ = stop_tx_sig.send(true);
            let _ = ui_tx_sig.send(TrayCommand::Quit);
        }
    });

    let desktop_fs: Arc<dyn settings_window::DesktopFileHelper> = Arc::new(DesktopFsAdapter);

    'ui_loop: while let Some(cmd) = rt.block_on(ui_rx.recv()) {
        match cmd {
            TrayCommand::OpenWindow => {
                window_open.store(true, Ordering::SeqCst);
                let win_res = settings_window::run_settings_window(
                    Arc::clone(&controller),
                    handle.clone(),
                    stop_rx.clone(),
                    focus_rx.clone(),
                    Arc::clone(&desktop_fs),
                );
                window_open.store(false, Ordering::SeqCst);
                if let Err(err) = win_res {
                    tracing::error!("window error: {err}");
                }
                // In window-only mode closing the window quits the app.
                if !with_tray {
                    break;
                }
                // Drain duplicate OpenWindow clicks queued while the window was open.
                while let Ok(pending) = ui_rx.try_recv() {
                    if matches!(pending, TrayCommand::Quit) {
                        break 'ui_loop;
                    }
                }
            }
            TrayCommand::Quit => break,
        }
    }
    let _ = stop_tx.send(true);
    #[cfg(target_os = "linux")]
    if let Some(handle) = &linux_tray_handle {
        handle.shutdown();
    }
    #[cfg(target_os = "windows")]
    if let Some(join) = windows_tray_handle {
        let _ = join.join();
    }
}

/// Resolves the current `download_dir` from `AppController` on every incoming
/// file so Settings changes take effect immediately without restarting.
struct DynamicFileSinkFactory {
    controller: Arc<AppController>,
}

#[async_trait::async_trait]
impl FileSinkFactory for DynamicFileSinkFactory {
    async fn open(&self, name: &str, size: u64) -> Result<Box<dyn FileSink>, PortError> {
        let dir =
            LocalFileSinkFactory::expand_tilde(&self.controller.snapshot().settings.download_dir);
        LocalFileSinkFactory::new(dir).open(name, size).await
    }
}

struct DesktopFsAdapter;

#[async_trait::async_trait]
impl settings_window::DesktopFileHelper for DesktopFsAdapter {
    async fn open_file_source(&self, path: PathBuf) -> Result<Box<dyn FileSource>, PortError> {
        Ok(Box::new(LocalFileSource::open(path).await?))
    }

    fn expand_download_dir(&self, raw: &str) -> PathBuf {
        LocalFileSinkFactory::expand_tilde(raw)
    }
}
