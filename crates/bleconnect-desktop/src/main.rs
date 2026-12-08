//! Composition root and CLI entry point for the pure-Rust RFCOMM BLEConnect
//! desktop companion (Linux + Windows).

mod settings_window;
mod theme;
mod tray;
#[cfg(target_os = "windows")]
mod tray_windows;

use std::path::PathBuf;
use std::sync::Arc;

use bleconnect_core::clipboard_service::ClipboardService;
use bleconnect_core::connection_manager::ConnectionManager;
use bleconnect_core::file_transfer_service::FileTransferService;
use bleconnect_core::pairing_service::PairingService;
use bleconnect_core::ports::{
    AutostartPort, ClipboardPort, ClipboardSnapshot, ClipboardWatcher, FileSinkFactory,
    PairingPort, PortError, RfcommAcceptor, TrustedDeviceStore,
};
use bleconnect_core::presentation::AppController;
use bleconnect_core::session::SessionEvent;
use bleconnect_linux::filesystem::{LocalFileSinkFactory, LocalFileSource};
use bleconnect_linux::settings::JsonSettingsStore;
use bleconnect_linux::trusted_devices::JsonTrustedDeviceStore;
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
    /// Start the system tray app and Material 3 egui window
    Tray {
        /// Open the Material 3 window immediately
        #[arg(long)]
        window: bool,
    },
}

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

fn hostname() -> String {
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

fn make_pairing() -> Arc<dyn PairingPort> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(bleconnect_linux::bluez_pairing::BluezPairingAdapter)
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(bleconnect_windows::bluetooth_pairing::WindowsPairingAdapter)
    }
}

fn make_rfcomm_acceptor() -> Arc<dyn RfcommAcceptor> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(bleconnect_linux::rfcomm::BluezRfcommServer::new())
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(bleconnect_windows::rfcomm::WindowsRfcommServer::new())
    }
}

fn make_autostart() -> Arc<dyn AutostartPort> {
    #[cfg(target_os = "linux")]
    {
        Arc::new(bleconnect_linux::autostart::XdgAutostart::default_entry())
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(bleconnect_windows::autostart::WindowsAutostart::default_entry())
    }
}

fn make_clipboard() -> (Arc<dyn ClipboardPort>, Option<Arc<dyn ClipboardWatcher>>) {
    #[cfg(target_os = "linux")]
    {
        match bleconnect_linux::clipboard::LinuxClipboard::detect().map(Arc::new) {
            Some(c) => {
                let watcher: Arc<dyn ClipboardWatcher> = Arc::new(
                    bleconnect_linux::clipboard::LinuxClipboardWatcher::new(Arc::clone(&c)),
                );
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
        match bleconnect_windows::clipboard::WindowsClipboard::new().map(Arc::new) {
            Ok(c) => {
                let watcher: Arc<dyn ClipboardWatcher> = Arc::new(
                    bleconnect_windows::clipboard::WindowsClipboardWatcher::new(Arc::clone(&c)),
                );
                (c, Some(watcher))
            }
            Err(err) => {
                warn!("Windows clipboard unavailable ({err}); clipboard sync disabled");
                (Arc::new(NullClipboard), None)
            }
        }
    }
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
        Commands::Tray { window } => run_tray_app(rt, window),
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
    let pairing = PairingService::new(make_pairing(), Arc::clone(&trusted));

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
            let server = make_rfcomm_acceptor();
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
            let server = make_rfcomm_acceptor();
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
            let (session, _events) =
                bleconnect_core::session::Session::new(link, hostname(), None);
            let runner = Arc::clone(&session);
            let run_task = tokio::spawn(async move {
                runner
                    .run(
                        bleconnect_core::session::HEARTBEAT_INTERVAL,
                        bleconnect_core::session::HEARTBEAT_TIMEOUT,
                    )
                    .await;
            });
            let tx_id = session.send_file(&source).await?;
            let _ = session.close().await;
            let _ = run_task.await;
            println!("sent transfer_id={tx_id} to {}", peer.address);
        }
        Commands::Tray { .. } => unreachable!(),
    }
    Ok(())
}

fn run_tray_app(rt: tokio::runtime::Runtime, open_window_now: bool) {
    let handle = rt.handle().clone();

    let (clip_port, clip_watcher) = make_clipboard();
    let clipboard_svc = Arc::new(ClipboardService::new(clip_port, true));
    let settings_store = Arc::new(JsonSettingsStore::new(JsonSettingsStore::default_path()));
    let trusted_store: Arc<dyn TrustedDeviceStore> = Arc::new(JsonTrustedDeviceStore::new(
        JsonTrustedDeviceStore::default_path(),
    ));
    let autostart = make_autostart();
    let pairing = make_pairing();

    let controller = AppController::with_pairing(
        Arc::clone(&clipboard_svc),
        settings_store,
        Arc::clone(&trusted_store),
        autostart,
        Some(pairing),
    );
    rt.block_on(controller.initialize());

    let (stop_tx, stop_rx) = watch::channel(false);
    let (ui_tx, mut ui_rx) = mpsc::unbounded_channel();

    // Start platform system tray.
    #[cfg(target_os = "linux")]
    let linux_tray_handle = {
        let tray = crate::tray::BleConnectTray::new(
            Arc::clone(&controller),
            handle.clone(),
            ui_tx.clone(),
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
        tray_handle
    };

    #[cfg(target_os = "windows")]
    crate::tray_windows::spawn_windows_tray(
        Arc::clone(&controller),
        handle.clone(),
        ui_tx.clone(),
        stop_tx.clone(),
        stop_rx.clone(),
    );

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
        let download_dir =
            LocalFileSinkFactory::expand_tilde(&controller.snapshot().settings.download_dir);
        let sink_factory: Arc<dyn FileSinkFactory> =
            Arc::new(LocalFileSinkFactory::new(download_dir));
        let acceptor = make_rfcomm_acceptor();
        let manager = ConnectionManager::new(
            acceptor,
            Arc::clone(&trusted_store),
            Some(sink_factory),
            hostname(),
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
                            ctrl_inner.attach_session(session).await;
                            while let Some(ev) = events.recv().await {
                                match ev {
                                    SessionEvent::Ready { peer_name } => {
                                        info!("RFCOMM session ready with {peer_name}");
                                    }
                                    SessionEvent::ClipboardReceived(text) => {
                                        if let Err(err) = clip_inner.apply_incoming(&text).await {
                                            warn!("failed to apply incoming clipboard: {err}");
                                        }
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
                            ctrl_inner.detach_session().await;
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

    let window_open = Arc::new(std::sync::atomic::AtomicBool::new(false));
    while let Some(cmd) = rt.block_on(ui_rx.recv()) {
        match cmd {
            TrayCommand::OpenWindow => {
                settings_window::spawn_settings_window(
                    Arc::clone(&controller),
                    handle.clone(),
                    stop_rx.clone(),
                    Arc::clone(&window_open),
                );
            }
            TrayCommand::Quit => break,
        }
    }
    let _ = stop_tx.send(true);
    #[cfg(target_os = "linux")]
    linux_tray_handle.shutdown();
}
