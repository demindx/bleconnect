//! Hardware-free tests for unified RFCOMM v2 session, clipboard, file transfer, connection manager, and facade.

use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use bleconnect_core::clipboard_service::ClipboardService;
use bleconnect_core::connection_manager::ConnectionManager;
use bleconnect_core::messages::{
    clipboard_packet, control_packet, ERROR, HELLO, HELLO_ACK, PING,
};
use bleconnect_core::ports::{
    AppSettings, AutostartPort, ClipboardPort, ClipboardSnapshot, ConnectionState, FileSink,
    FileSinkFactory, FileSource, PacketLink, PeerInfo, PortError, RfcommAcceptor, SettingsStore,
    TrustedDeviceStore,
};
use bleconnect_core::presentation::AppController;
use bleconnect_core::protocol::Packet;
use bleconnect_core::session::{Session, SessionEvent, SESSION_PROTOCOL_VERSION};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::{mpsc, watch, Mutex};

struct MemoryLink {
    tx: mpsc::UnboundedSender<Packet>,
    rx: Mutex<mpsc::UnboundedReceiver<Packet>>,
}

impl MemoryLink {
    fn pair() -> (Box<dyn PacketLink>, Box<dyn PacketLink>) {
        let (a_tx, b_rx) = mpsc::unbounded_channel();
        let (b_tx, a_rx) = mpsc::unbounded_channel();
        (
            Box::new(Self {
                tx: a_tx,
                rx: Mutex::new(a_rx),
            }),
            Box::new(Self {
                tx: b_tx,
                rx: Mutex::new(b_rx),
            }),
        )
    }
}

#[async_trait]
impl PacketLink for MemoryLink {
    async fn send(&self, packet: Packet) -> Result<(), PortError> {
        self.tx
            .send(packet)
            .map_err(|_| PortError::Connection("peer closed".into()))
    }

    async fn receive(&self) -> Result<Packet, PortError> {
        self.rx
            .lock()
            .await
            .recv()
            .await
            .ok_or_else(|| PortError::Connection("peer closed".into()))
    }

    async fn close(&self) -> Result<(), PortError> {
        Ok(())
    }
}

struct FakeClipboard {
    written: Mutex<Vec<String>>,
}

impl FakeClipboard {
    fn new() -> Arc<Self> {
        Arc::new(Self {
            written: Mutex::new(Vec::new()),
        })
    }
}

#[async_trait]
impl ClipboardPort for FakeClipboard {
    async fn read_text(&self) -> Result<Option<ClipboardSnapshot>, PortError> {
        Ok(None)
    }
    async fn write_text(&self, text: &str) -> Result<(), PortError> {
        self.written.lock().await.push(text.to_string());
        Ok(())
    }
}

fn android_greeting(protocol: u64, name: &str) -> Map<String, Value> {
    let mut body = Map::new();
    body.insert("protocol".into(), Value::from(protocol));
    body.insert("app_version".into(), Value::String("0.2.0".into()));
    body.insert("device_name".into(), Value::String(name.into()));
    body.insert(
        "capabilities".into(),
        Value::Array(vec![
            Value::String("clipboard".into()),
            Value::String("file".into()),
        ]),
    );
    body
}

struct BytesSource {
    name: String,
    data: Vec<u8>,
}

#[async_trait]
impl FileSource for BytesSource {
    fn name(&self) -> &str {
        &self.name
    }
    fn size(&self) -> u64 {
        self.data.len() as u64
    }
    fn mime(&self) -> &str {
        "application/octet-stream"
    }
    async fn sha256(&self) -> Result<String, PortError> {
        Ok(hex::encode(Sha256::digest(&self.data)))
    }
    async fn read_chunk(&self, offset: u64, length: usize) -> Result<Vec<u8>, PortError> {
        let start = offset as usize;
        let end = (start + length).min(self.data.len());
        Ok(self.data[start..end].to_vec())
    }
}

struct MemorySink {
    name: String,
    buf: Arc<Mutex<Vec<u8>>>,
    aborted: Arc<Mutex<bool>>,
}

#[async_trait]
impl FileSink for MemorySink {
    async fn write(&self, data: &[u8]) -> Result<(), PortError> {
        self.buf.lock().await.extend_from_slice(data);
        Ok(())
    }
    async fn finish(&self, _sha256: &str) -> Result<String, PortError> {
        Ok(self.name.clone())
    }
    async fn abort(&self) -> Result<(), PortError> {
        *self.aborted.lock().await = true;
        self.buf.lock().await.clear();
        Ok(())
    }
}

struct MemorySinkFactory {
    buf: Arc<Mutex<Vec<u8>>>,
    aborted: Arc<Mutex<bool>>,
}

#[async_trait]
impl FileSinkFactory for MemorySinkFactory {
    async fn open(&self, name: &str, _size: u64) -> Result<Box<dyn FileSink>, PortError> {
        Ok(Box::new(MemorySink {
            name: name.to_string(),
            buf: self.buf.clone(),
            aborted: self.aborted.clone(),
        }))
    }
}

#[tokio::test]
async fn clipboard_service_filters_sensitive_limits_and_echo() {
    let port = FakeClipboard::new();
    let svc = ClipboardService::new(port.clone(), true);

    assert!(svc
        .prepare_outgoing(&ClipboardSnapshot {
            text: "secret".into(),
            sensitive: true,
        })
        .await
        .is_none());

    assert!(svc
        .prepare_outgoing(&ClipboardSnapshot {
            text: "a".repeat(65 * 1024),
            sensitive: false,
        })
        .await
        .is_none());

    let snap = ClipboardSnapshot {
        text: "hello".into(),
        sensitive: false,
    };
    assert_eq!(svc.prepare_outgoing(&snap).await.as_deref(), Some("hello"));
    assert!(svc.prepare_outgoing(&snap).await.is_none());
    assert!(!svc.apply_incoming("hello").await.unwrap());
    assert!(svc.apply_incoming("from-phone").await.unwrap());
    assert_eq!(port.written.lock().await.as_slice(), &["from-phone"]);
}

#[tokio::test]
async fn unified_session_multiplexes_handshake_clipboard_ping_and_file_transfer() {
    let (linux_link, phone_link) = MemoryLink::pair();
    let recv_buf = Arc::new(Mutex::new(Vec::new()));
    let recv_aborted = Arc::new(Mutex::new(false));
    let factory = Arc::new(MemorySinkFactory {
        buf: recv_buf.clone(),
        aborted: recv_aborted.clone(),
    });

    let (linux_session, mut linux_events) = Session::new(linux_link, "demindx", Some(factory.clone()));
    let (phone_session, mut phone_events) = Session::new(phone_link, "S24 FE", Some(factory));

    let l_run = Arc::clone(&linux_session);
    let p_run = Arc::clone(&phone_session);
    let lt = tokio::spawn(async move {
        l_run
            .run(Duration::from_secs(30), Duration::from_secs(90))
            .await;
    });
    let pt = tokio::spawn(async move {
        p_run
            .run(Duration::from_secs(30), Duration::from_secs(90))
            .await;
    });

    // Both complete bidirectional handshake.
    assert_eq!(
        linux_events.recv().await,
        Some(SessionEvent::Ready {
            peer_name: "S24 FE".into()
        })
    );
    assert_eq!(
        phone_events.recv().await,
        Some(SessionEvent::Ready {
            peer_name: "demindx".into()
        })
    );

    // Bidirectional clipboard over the same RFCOMM session.
    linux_session.send_clipboard("pc->phone").await.unwrap();
    assert_eq!(
        phone_events.recv().await,
        Some(SessionEvent::ClipboardReceived("pc->phone".into()))
    );
    phone_session.send_clipboard("phone->pc").await.unwrap();
    assert_eq!(
        linux_events.recv().await,
        Some(SessionEvent::ClipboardReceived("phone->pc".into()))
    );

    // File transfer over the exact same RFCOMM session!
    let payload: Vec<u8> = (0..130_000).map(|i| (i % 251) as u8).collect();
    let source = BytesSource {
        name: "photo.jpg".into(),
        data: payload.clone(),
    };
    let tx_id = phone_session.send_file(&source).await.unwrap();
    assert!(!tx_id.is_empty());
    assert_eq!(*recv_buf.lock().await, payload);
    assert!(!*recv_aborted.lock().await);

    let _ = linux_session.close().await;
    let _ = phone_session.close().await;
    lt.await.unwrap();
    pt.await.unwrap();
}

#[tokio::test]
async fn session_rejects_unsupported_protocol_version() {
    let (linux_link, phone_link) = MemoryLink::pair();
    let (session, _events) = Session::new(linux_link, "demindx", None);

    let runner = Arc::clone(&session);
    let task = tokio::spawn(async move {
        runner
            .run(Duration::from_secs(30), Duration::from_secs(90))
            .await;
    });

    let _ = phone_link.receive().await.unwrap(); // initial hello
    phone_link
        .send(control_packet(HELLO, android_greeting(99, "Old")).unwrap())
        .await
        .unwrap();

    let err = phone_link.receive().await.unwrap();
    assert_eq!(err.packet_type, ERROR);
    assert_eq!(
        err.body.get("code").and_then(Value::as_str),
        Some("unsupported_version")
    );
    task.await.unwrap();
}

#[tokio::test]
async fn session_keeps_link_alive_on_unknown_error_and_answers_ping() {
    let (linux_link, phone_link) = MemoryLink::pair();
    let (session, mut events) = Session::new(linux_link, "demindx", None);

    let runner = Arc::clone(&session);
    let task = tokio::spawn(async move {
        runner
            .run(Duration::from_secs(30), Duration::from_secs(90))
            .await;
    });

    let _ = phone_link.receive().await.unwrap();
    phone_link
        .send(
            control_packet(
                HELLO_ACK,
                android_greeting(SESSION_PROTOCOL_VERSION, "Phone"),
            )
            .unwrap(),
        )
        .await
        .unwrap();
    assert!(matches!(events.recv().await, Some(SessionEvent::Ready { .. })));

    let mut err_body = Map::new();
    err_body.insert("code".into(), Value::String("future_code".into()));
    phone_link
        .send(control_packet(ERROR, err_body).unwrap())
        .await
        .unwrap();
    assert_eq!(
        events.recv().await,
        Some(SessionEvent::ErrorReceived {
            code: "transfer_failed".into(),
            message: None
        })
    );

    let mut ping = Map::new();
    ping.insert("ts".into(), Value::from(123u64));
    phone_link
        .send(control_packet(PING, ping).unwrap())
        .await
        .unwrap();
    let pong = phone_link.receive().await.unwrap();
    assert_eq!(pong.packet_type, "pong");
    assert_eq!(pong.body.get("ts").and_then(Value::as_u64), Some(123));

    phone_link.send(clipboard_packet("hi")).await.unwrap();
    assert_eq!(
        events.recv().await,
        Some(SessionEvent::ClipboardReceived("hi".into()))
    );

    let _ = session.close().await;
    task.await.unwrap();
}

struct FailingAcceptor;
#[async_trait]
impl RfcommAcceptor for FailingAcceptor {
    async fn accept(&self) -> Result<(PeerInfo, Box<dyn PacketLink>), PortError> {
        Err(PortError::Connection("adapter busy".into()))
    }
}

struct FakeTrustedStore(Mutex<Vec<PeerInfo>>);
#[async_trait]
impl TrustedDeviceStore for FakeTrustedStore {
    async fn list(&self) -> Result<Vec<PeerInfo>, PortError> {
        Ok(self.0.lock().await.clone())
    }
    async fn save(&self, peer: PeerInfo) -> Result<(), PortError> {
        self.0.lock().await.push(peer);
        Ok(())
    }
    async fn remove(&self, address: &str) -> Result<(), PortError> {
        self.0
            .lock()
            .await
            .retain(|p| !p.address.eq_ignore_ascii_case(address));
        Ok(())
    }
}

#[tokio::test]
async fn connection_manager_enters_backoff_on_accept_error_and_stops() {
    let trusted = Arc::new(FakeTrustedStore(Mutex::new(Vec::new())));
    let mgr = ConnectionManager::new(Arc::new(FailingAcceptor), trusted, None, "linux")
        .with_timings(
            vec![Duration::from_millis(20)],
            Duration::from_secs(30),
            Duration::from_secs(90),
        );
    let (stop_tx, stop_rx) = watch::channel(false);
    let states = Arc::new(Mutex::new(Vec::new()));
    let states_clone = states.clone();

    let task = tokio::spawn(async move {
        mgr.run(
            stop_rx,
            move |st, _| {
                if let Ok(mut guard) = states_clone.try_lock() {
                    guard.push(st);
                }
            },
            |_, _| {},
        )
        .await;
    });

    tokio::time::sleep(Duration::from_millis(60)).await;
    let _ = stop_tx.send(true);
    task.await.unwrap();

    let recorded = states.lock().await.clone();
    assert!(recorded.contains(&ConnectionState::Listening));
    assert!(recorded.contains(&ConnectionState::Backoff));
    assert_eq!(recorded.last(), Some(&ConnectionState::Stopped));
}

struct FakeSettingsStore(Mutex<AppSettings>);
#[async_trait]
impl SettingsStore for FakeSettingsStore {
    async fn load(&self) -> Result<AppSettings, PortError> {
        Ok(self.0.lock().await.clone())
    }
    async fn save(&self, settings: &AppSettings) -> Result<(), PortError> {
        *self.0.lock().await = settings.clone();
        Ok(())
    }
}

struct FakeAutostart(Mutex<bool>);
#[async_trait]
impl AutostartPort for FakeAutostart {
    async fn is_enabled(&self) -> Result<bool, PortError> {
        Ok(*self.0.lock().await)
    }
    async fn set_enabled(&self, enabled: bool) -> Result<(), PortError> {
        *self.0.lock().await = enabled;
        Ok(())
    }
}

#[tokio::test]
async fn app_controller_persists_settings_and_toggles_theme() {
    let clipboard = Arc::new(ClipboardService::new(FakeClipboard::new(), true));
    let settings = Arc::new(FakeSettingsStore(Mutex::new(AppSettings::default())));
    let trusted = Arc::new(FakeTrustedStore(Mutex::new(vec![PeerInfo {
        address: "AA:BB:CC:DD:EE:FF".into(),
        name: "Phone".into(),
    }])));
    let autostart = Arc::new(FakeAutostart(Mutex::new(false)));

    let ctrl = AppController::new(clipboard, settings, trusted, autostart);
    ctrl.initialize().await;
    assert_eq!(ctrl.snapshot().trusted_devices.len(), 1);
    assert!(ctrl.snapshot().dark_theme);
    ctrl.toggle_theme();
    assert!(!ctrl.snapshot().dark_theme);

    ctrl.toggle_clipboard(false).await.unwrap();
    assert!(!ctrl.snapshot().settings.clipboard_enabled);

    ctrl.forget_device("aa:bb:cc:dd:ee:ff").await.unwrap();
    assert!(ctrl.snapshot().trusted_devices.is_empty());
}

struct FakeCommandExecutor(Mutex<Vec<String>>);

#[async_trait]
impl bleconnect_core::ports::CommandExecutorPort for FakeCommandExecutor {
    async fn execute(&self, command: &str) -> bleconnect_core::ports::CommandExecutionResult {
        self.0.lock().await.push(command.to_string());
        bleconnect_core::ports::CommandExecutionResult {
            ok: true,
            exit_code: Some(0),
            message: format!("ran {command}"),
        }
    }
}

#[tokio::test]
async fn app_controller_enforces_command_allowlist_and_seeds_defaults() {
    let clipboard = Arc::new(ClipboardService::new(FakeClipboard::new(), true));
    let settings = Arc::new(FakeSettingsStore(Mutex::new(AppSettings::default())));
    let trusted = Arc::new(FakeTrustedStore(Mutex::new(Vec::new())));
    let autostart = Arc::new(FakeAutostart(Mutex::new(false)));
    let exec = Arc::new(FakeCommandExecutor(Mutex::new(Vec::new())));
    let defaults = vec![bleconnect_core::ports::RemoteCommand {
        id: "shutdown".into(),
        name: "Shutdown PC".into(),
        command: "systemctl poweroff".into(),
    }];

    let ctrl = AppController::with_full_adapters(
        clipboard,
        settings,
        trusted,
        autostart,
        None,
        None,
        Some(exec.clone()),
        None,
        defaults,
    );
    ctrl.initialize().await;
    assert_eq!(ctrl.snapshot().settings.commands.len(), 1);

    // Allowed command executes via port.
    let ok_res = ctrl.run_command_by_id("shutdown", false).await;
    assert!(ok_res.ok);
    assert_eq!(exec.0.lock().await.as_slice(), &["systemctl poweroff"]);

    // Unknown command ID is strictly rejected.
    let denied = ctrl.run_command_by_id("rm -rf /", false).await;
    assert!(!denied.ok);
    assert_eq!(exec.0.lock().await.len(), 1);

    // Custom command add + remove.
    ctrl.add_command("Ping".into(), "echo hi".into())
        .await
        .unwrap();
    assert_eq!(ctrl.snapshot().settings.commands.len(), 2);
    let added_id = ctrl.snapshot().settings.commands[1].id.clone();
    ctrl.remove_command(&added_id).await.unwrap();
    assert_eq!(ctrl.snapshot().settings.commands.len(), 1);

    // Battery state updates and clears on disconnect.
    ctrl.set_connection_state(
        ConnectionState::Connected,
        Some(PeerInfo {
            address: "AA:BB:CC:DD:EE:FF".into(),
            name: "Phone".into(),
        }),
    );
    ctrl.set_peer_battery(Some(bleconnect_core::ports::BatteryInfo {
        level: 78,
        charging: true,
    }));
    assert_eq!(
        ctrl.snapshot().peer_battery,
        Some(bleconnect_core::ports::BatteryInfo {
            level: 78,
            charging: true,
        })
    );
    ctrl.set_connection_state(ConnectionState::Listening, None);
    assert_eq!(ctrl.snapshot().peer_battery, None);
}

#[tokio::test]
async fn app_controller_forwards_and_dismisses_phone_notifications() {
    #[derive(Default)]
    struct FakeNotificationPort {
        shown: Mutex<Vec<bleconnect_core::ports::PhoneNotification>>,
        dismissed: Mutex<Vec<String>>,
        running_packages: Mutex<Vec<String>>,
    }

    #[async_trait]
    impl bleconnect_core::ports::NotificationPort for FakeNotificationPort {
        async fn show(
            &self,
            notification: &bleconnect_core::ports::PhoneNotification,
        ) -> Result<(), PortError> {
            self.shown.lock().await.push(notification.clone());
            Ok(())
        }

        async fn dismiss(&self, id: &str) -> Result<(), PortError> {
            self.dismissed.lock().await.push(id.to_string());
            Ok(())
        }

        async fn is_app_running(&self, package: &str, _app_name: &str) -> bool {
            self.running_packages
                .lock()
                .await
                .iter()
                .any(|p| p == package)
        }
    }

    let clipboard = Arc::new(ClipboardService::new(FakeClipboard::new(), true));
    let settings = Arc::new(FakeSettingsStore(Mutex::new(AppSettings::default())));
    let trusted = Arc::new(FakeTrustedStore(Mutex::new(Vec::new())));
    let autostart = Arc::new(FakeAutostart(Mutex::new(false)));
    let notif_port = Arc::new(FakeNotificationPort::default());

    let ctrl = AppController::with_full_adapters(
        clipboard,
        settings,
        trusted,
        autostart,
        None,
        None,
        None,
        Some(notif_port.clone()),
        Vec::new(),
    );
    ctrl.initialize().await;
    assert!(ctrl.snapshot().settings.notifications_enabled);
    assert!(ctrl.snapshot().settings.skip_running_app_notifications);

    let sample = bleconnect_core::ports::PhoneNotification {
        id: "0|org.telegram.messenger|1|null|10200".into(),
        app_name: "Telegram".into(),
        package: "org.telegram.messenger".into(),
        title: "Alex".into(),
        text: "Hello from phone".into(),
    };
    ctrl.handle_phone_notification(sample.clone()).await;
    assert_eq!(notif_port.shown.lock().await.len(), 1);

    // When Telegram is running on PC and skip_running_app_notifications is true, suppress it.
    notif_port
        .running_packages
        .lock()
        .await
        .push("org.telegram.messenger".into());
    ctrl.handle_phone_notification(sample.clone()).await;
    assert_eq!(notif_port.shown.lock().await.len(), 1);

    // Disabling skip_running_app_notifications allows it through again.
    ctrl.toggle_skip_running_app_notifications(false)
        .await
        .unwrap();
    ctrl.handle_phone_notification(sample.clone()).await;
    assert_eq!(notif_port.shown.lock().await.len(), 2);

    ctrl.handle_phone_notification_removed(&sample.id).await;
    assert_eq!(
        notif_port.dismissed.lock().await.as_slice(),
        &[sample.id.as_str()]
    );

    // When disabled in settings, incoming notifications are suppressed.
    ctrl.toggle_notifications(false).await.unwrap();
    assert!(!ctrl.snapshot().settings.notifications_enabled);
    ctrl.handle_phone_notification(sample).await;
    assert_eq!(notif_port.shown.lock().await.len(), 2);
}
