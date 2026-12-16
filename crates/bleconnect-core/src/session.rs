//! Unified RFCOMM v2 session: handshake, heartbeat, clipboard, find-phone, and multiplexed file transfer.
//!
//! Pattern: Single-link multiplexed session
//! Where: crates/bleconnect-core/src/session.rs
//! Why: Running control, clipboard, and file transfers over one RFCOMM v2
//!      `PacketLink` eliminates dual-stack BLE/BR-EDR conflicts while keeping
//!      control messages (ping/pong, clipboard, cancel) responsive during file
//!      transfers.
//! Rejected alternative: opening a separate RFCOMM socket per file transfer
//!      (unnecessary SDP/connection churn and race conditions).

use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::{mpsc, watch, Mutex};
use tracing::{debug, warn};
use uuid::Uuid;

use crate::file_names::sanitize_file_name;
use crate::file_transfer_service::{CHUNK_SIZE, MAX_FILE_SIZE};
use crate::messages::{
    clipboard_packet, coerce_incoming_error_code, control_packet, file_packet, pong_body,
    BATTERY, CLIPBOARD, COMMANDS_SYNC, COMMAND_RESULT, COMMAND_RUN, ERROR, FILE_ACCEPT,
    FILE_CANCEL, FILE_CHUNK, FILE_COMPLETE, FILE_OFFER, FILE_REJECT, FILE_RESULT, FIND_PHONE,
    FIND_PHONE_STOP, HELLO, HELLO_ACK, NOTIFICATION, NOTIFICATION_REMOVED, PING, PONG,
};
use crate::ports::{
    BatteryInfo, CommandExecutionResult, FileSink, FileSinkFactory, FileSource, PacketLink,
    PhoneNotification, PortError, RemoteCommandSummary, TransferDirection, TransferPhase,
    TransferProgress,
};
use crate::protocol::Packet;

pub const SESSION_PROTOCOL_VERSION: u64 = 1;
pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const HEARTBEAT_INTERVAL: Duration = Duration::from_secs(30);
pub const HEARTBEAT_TIMEOUT: Duration = Duration::from_secs(90);

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionEvent {
    Ready {
        peer_name: String,
    },
    ClipboardReceived(String),
    CommandRunRequested {
        command_id: String,
    },
    BatteryUpdated(BatteryInfo),
    NotificationReceived(PhoneNotification),
    NotificationRemoved {
        id: String,
    },
    TransferProgress(TransferProgress),
    FileReceived {
        name: String,
        saved_path: String,
    },
    ErrorReceived {
        code: String,
        message: Option<String>,
    },
    Disconnected,
}

struct ActiveReceive {
    transfer_id: String,
    name: String,
    size: u64,
    expected_sha: Option<String>,
    received: u64,
    hasher: Sha256,
    sink: Box<dyn FileSink>,
}

/// Active RFCOMM v2 session owning one `PacketLink`.
pub struct Session {
    link: Arc<dyn PacketLink>,
    device_name: String,
    sink_factory: Option<Arc<dyn FileSinkFactory>>,
    peer_name: Mutex<Option<String>>,
    ready: Mutex<bool>,
    ended_tx: watch::Sender<bool>,
    ended_rx: watch::Receiver<bool>,
    events_tx: mpsc::UnboundedSender<SessionEvent>,
    active_receive: Mutex<Option<ActiveReceive>>,
    outgoing_replies_tx: Mutex<Option<mpsc::UnboundedSender<Packet>>>,
    active_send_id: Mutex<Option<String>>,
    cancel_send_tx: Mutex<Option<watch::Sender<bool>>>,
}

impl Session {
    pub fn new(
        link: Box<dyn PacketLink>,
        device_name: impl Into<String>,
        sink_factory: Option<Arc<dyn FileSinkFactory>>,
    ) -> (Arc<Self>, mpsc::UnboundedReceiver<SessionEvent>) {
        let (ended_tx, ended_rx) = watch::channel(false);
        let (events_tx, events_rx) = mpsc::unbounded_channel();
        let session = Arc::new(Self {
            link: Arc::from(link),
            device_name: device_name.into(),
            sink_factory,
            peer_name: Mutex::new(None),
            ready: Mutex::new(false),
            ended_tx,
            ended_rx,
            events_tx,
            active_receive: Mutex::new(None),
            outgoing_replies_tx: Mutex::new(None),
            active_send_id: Mutex::new(None),
            cancel_send_tx: Mutex::new(None),
        });
        (session, events_rx)
    }

    pub async fn peer_name(&self) -> Option<String> {
        self.peer_name.lock().await.clone()
    }

    pub async fn is_ready(&self) -> bool {
        *self.ready.lock().await
    }

    fn greeting_body(&self) -> Map<String, Value> {
        let mut body = Map::new();
        body.insert("protocol".into(), Value::from(SESSION_PROTOCOL_VERSION));
        body.insert("app_version".into(), Value::String(APP_VERSION.to_string()));
        body.insert(
            "device_name".into(),
            Value::String(self.device_name.clone()),
        );
        body.insert(
            "capabilities".into(),
            Value::Array(vec![
                Value::String("clipboard".into()),
                Value::String("file".into()),
                Value::String("find_phone".into()),
            ]),
        );
        body
    }

    pub async fn send_hello(&self) -> Result<(), PortError> {
        self.link
            .send(control_packet(HELLO, self.greeting_body())?)
            .await
    }

    /// Run `hello`, receive, and heartbeat loops until the link drops or `close()` is called.
    pub async fn run(
        self: &Arc<Self>,
        heartbeat_interval: Duration,
        heartbeat_timeout: Duration,
    ) {
        if let Err(err) = self.send_hello().await {
            debug!("failed to send initial hello: {err}");
            let _ = self.close().await;
            return;
        }

        let last_activity = Arc::new(Mutex::new(tokio::time::Instant::now()));
        let mut hb_interval = tokio::time::interval(heartbeat_interval);
        hb_interval.tick().await;
        let mut ended_rx = self.ended_rx.clone();

        // Dedicated reader task ensures `PacketLink::receive()` is never
        // cancelled mid-frame when `hb_interval.tick()` or `ended_rx` fires
        // inside `tokio::select!`.
        let (pkt_tx, mut pkt_rx) = mpsc::channel::<Result<Packet, PortError>>(32);
        let reader_link = Arc::clone(&self.link);
        let reader_task = tokio::spawn(async move {
            loop {
                let res = reader_link.receive().await;
                let is_err = res.is_err();
                if pkt_tx.send(res).await.is_err() || is_err {
                    break;
                }
            }
        });

        loop {
            if *ended_rx.borrow() {
                break;
            }
            tokio::select! {
                _ = ended_rx.changed() => {
                    if *ended_rx.borrow() {
                        break;
                    }
                }
                recv = pkt_rx.recv() => {
                    match recv {
                        Some(Ok(packet)) => {
                            *last_activity.lock().await = tokio::time::Instant::now();
                            if self.handle_incoming(packet).await.is_err() {
                                break;
                            }
                        }
                        Some(Err(err)) => {
                            debug!("session link receive ended: {err}");
                            break;
                        }
                        None => break,
                    }
                }
                _ = hb_interval.tick() => {
                    let elapsed = last_activity.lock().await.elapsed();
                    if elapsed >= heartbeat_timeout {
                        warn!("session heartbeat timed out after {elapsed:?}");
                        break;
                    }
                    if let Err(err) = self.send_ping().await {
                        debug!("heartbeat ping failed: {err}");
                        break;
                    }
                }
            }
        }
        reader_task.abort();
        if let Some(rx) = self.active_receive.lock().await.take() {
            let _ = rx.sink.abort().await;
            self.emit_progress(TransferProgress {
                transfer_id: rx.transfer_id,
                name: rx.name,
                direction: TransferDirection::Receive,
                phase: TransferPhase::Failed,
                bytes_transferred: rx.received,
                total_bytes: rx.size,
                error: Some("disconnected".into()),
            });
        }
        let _ = self.close().await;
    }

    async fn handle_incoming(&self, packet: Packet) -> Result<(), PortError> {
        match packet.packet_type.as_str() {
            HELLO => self.handle_greeting(&packet, true).await?,
            HELLO_ACK => self.handle_greeting(&packet, false).await?,
            PING => {
                let body = pong_body(&packet.body);
                self.link.send(control_packet(PONG, body)?).await?;
            }
            PONG => {}
            CLIPBOARD => {
                if let Some(text) = packet.body.get("text").and_then(Value::as_str) {
                    let _ = self
                        .events_tx
                        .send(SessionEvent::ClipboardReceived(text.to_string()));
                }
            }
            COMMAND_RUN => {
                if let Some(cmd_id) = packet
                    .body
                    .get("command_id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                {
                    let _ = self.events_tx.send(SessionEvent::CommandRunRequested {
                        command_id: cmd_id.to_string(),
                    });
                }
            }
            BATTERY => {
                if let Some(level) = packet.body.get("level").and_then(Value::as_u64) {
                    let level = level.min(100) as u8;
                    let charging = packet
                        .body
                        .get("charging")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let _ = self
                        .events_tx
                        .send(SessionEvent::BatteryUpdated(BatteryInfo { level, charging }));
                }
            }
            NOTIFICATION => {
                let id = packet
                    .body
                    .get("id")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let app_name = packet
                    .body
                    .get("app_name")
                    .and_then(Value::as_str)
                    .unwrap_or("Phone")
                    .to_string();
                let package = packet
                    .body
                    .get("package")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let title = packet
                    .body
                    .get("title")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                let text = packet
                    .body
                    .get("text")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_string();
                if !id.is_empty() && (!title.is_empty() || !text.is_empty()) {
                    let _ = self
                        .events_tx
                        .send(SessionEvent::NotificationReceived(PhoneNotification {
                            id,
                            app_name,
                            package,
                            title,
                            text,
                        }));
                }
            }
            NOTIFICATION_REMOVED => {
                if let Some(id) = packet
                    .body
                    .get("id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                {
                    let _ = self
                        .events_tx
                        .send(SessionEvent::NotificationRemoved { id: id.to_string() });
                }
            }
            FILE_OFFER => self.handle_file_offer(packet).await?,
            FILE_CHUNK => self.handle_file_chunk(packet).await?,
            FILE_COMPLETE => self.handle_file_complete(packet).await?,
            FILE_CANCEL => self.handle_file_cancel(packet).await?,
            FILE_ACCEPT | FILE_REJECT | FILE_RESULT => {
                let tid = packet.body.get("transfer_id").and_then(Value::as_str);
                let matches_send = self
                    .active_send_id
                    .lock()
                    .await
                    .as_deref()
                    .zip(tid)
                    .map(|(cur, got)| cur == got)
                    .unwrap_or(false);
                if matches_send {
                    if let Some(tx) = self.outgoing_replies_tx.lock().await.as_ref() {
                        let _ = tx.send(packet);
                    }
                }
            }
            ERROR => {
                let code = coerce_incoming_error_code(packet.body.get("code"));
                let message = packet
                    .body
                    .get("message")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                let fatal = code == "unsupported_version" || code == "protocol_error";
                let _ = self
                    .events_tx
                    .send(SessionEvent::ErrorReceived { code, message });
                if fatal {
                    return Err(PortError::Connection("fatal peer error".into()));
                }
            }
            _ => {}
        }
        Ok(())
    }

    async fn handle_file_offer(&self, offer: Packet) -> Result<(), PortError> {
        let Some(transfer_id) = offer
            .body
            .get("transfer_id")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
        else {
            return Ok(());
        };

        if self.active_receive.lock().await.is_some() {
            self.send_file_reject(&transfer_id, "busy").await?;
            return Ok(());
        }

        let Some(ref factory) = self.sink_factory else {
            self.send_file_reject(&transfer_id, "storage_error").await?;
            return Ok(());
        };

        let raw_name = offer.body.get("name").and_then(Value::as_str).unwrap_or("");
        let safe_name = match sanitize_file_name(raw_name) {
            Ok(n) => n,
            Err(_) => {
                self.send_file_reject(&transfer_id, "invalid_name").await?;
                return Ok(());
            }
        };

        let size = match offer.body.get("size").and_then(Value::as_u64) {
            Some(s) if s <= MAX_FILE_SIZE => s,
            Some(_) => {
                self.send_file_reject(&transfer_id, "file_too_large").await?;
                return Ok(());
            }
            None => {
                self.send_file_reject(&transfer_id, "invalid_size").await?;
                return Ok(());
            }
        };

        let expected_sha = offer
            .body
            .get("sha256")
            .and_then(Value::as_str)
            .map(|s| s.to_ascii_lowercase());

        let sink = match factory.open(&safe_name, size).await {
            Ok(s) => s,
            Err(_) => {
                self.send_file_reject(&transfer_id, "storage_error").await?;
                return Ok(());
            }
        };

        *self.active_receive.lock().await = Some(ActiveReceive {
            transfer_id: transfer_id.clone(),
            name: safe_name.clone(),
            size,
            expected_sha,
            received: 0,
            hasher: Sha256::new(),
            sink,
        });

        let mut accept_body = Map::new();
        accept_body.insert("transfer_id".into(), Value::String(transfer_id.clone()));
        accept_body.insert("offset".into(), Value::from(0u64));
        self.link
            .send(file_packet(FILE_ACCEPT, accept_body, Vec::new())?)
            .await?;

        self.emit_progress(TransferProgress {
            transfer_id,
            name: safe_name,
            direction: TransferDirection::Receive,
            phase: TransferPhase::Receiving,
            bytes_transferred: 0,
            total_bytes: size,
            error: None,
        });
        Ok(())
    }

    async fn handle_file_chunk(&self, packet: Packet) -> Result<(), PortError> {
        let Some(pkt_tid) = packet.body.get("transfer_id").and_then(Value::as_str) else {
            return Ok(());
        };
        let mut failed: Option<(ActiveReceive, &'static str)> = None;
        let mut progress: Option<TransferProgress> = None;

        {
            let mut guard = self.active_receive.lock().await;
            let Some(rx) = guard.as_mut() else {
                return Ok(());
            };
            if rx.transfer_id != pkt_tid {
                return Ok(());
            }
            let offset = packet.body.get("offset").and_then(Value::as_u64);
            if offset != Some(rx.received) {
                failed = Some((guard.take().unwrap(), "invalid_offset"));
            } else if packet.payload.is_empty() {
                failed = Some((guard.take().unwrap(), "empty_chunk"));
            } else if rx.received + (packet.payload.len() as u64) > rx.size {
                failed = Some((guard.take().unwrap(), "size_mismatch"));
            } else if rx.sink.write(&packet.payload).await.is_err() {
                failed = Some((guard.take().unwrap(), "storage_error"));
            } else {
                rx.hasher.update(&packet.payload);
                rx.received += packet.payload.len() as u64;
                progress = Some(TransferProgress {
                    transfer_id: rx.transfer_id.clone(),
                    name: rx.name.clone(),
                    direction: TransferDirection::Receive,
                    phase: TransferPhase::Receiving,
                    bytes_transferred: rx.received,
                    total_bytes: rx.size,
                    error: None,
                });
            }
        }

        if let Some((rx, err_code)) = failed {
            let _ = rx.sink.abort().await;
            self.send_file_result(&rx.transfer_id, false, Some(err_code))
                .await?;
            self.emit_progress(TransferProgress {
                transfer_id: rx.transfer_id,
                name: rx.name,
                direction: TransferDirection::Receive,
                phase: TransferPhase::Failed,
                bytes_transferred: rx.received,
                total_bytes: rx.size,
                error: Some(err_code.into()),
            });
            return Ok(());
        }
        if let Some(p) = progress {
            self.emit_progress(p);
        }
        Ok(())
    }

    async fn handle_file_complete(&self, packet: Packet) -> Result<(), PortError> {
        let Some(pkt_tid) = packet.body.get("transfer_id").and_then(Value::as_str) else {
            return Ok(());
        };
        let rx = {
            let mut guard = self.active_receive.lock().await;
            if guard.as_ref().map(|r| r.transfer_id.as_str()) != Some(pkt_tid) {
                return Ok(());
            }
            guard.take().unwrap()
        };
        if rx.received != rx.size {
            let _ = rx.sink.abort().await;
            self.send_file_result(&rx.transfer_id, false, Some("size_mismatch"))
                .await?;
            self.emit_progress(TransferProgress {
                transfer_id: rx.transfer_id,
                name: rx.name,
                direction: TransferDirection::Receive,
                phase: TransferPhase::Failed,
                bytes_transferred: rx.received,
                total_bytes: rx.size,
                error: Some("size_mismatch".into()),
            });
            return Ok(());
        }
        let actual_sha = hex::encode(rx.hasher.finalize());
        let expected = packet
            .body
            .get("sha256")
            .and_then(Value::as_str)
            .map(|s| s.to_ascii_lowercase())
            .or(rx.expected_sha);
        if let Some(exp) = expected {
            if exp != actual_sha {
                let _ = rx.sink.abort().await;
                self.send_file_result(&rx.transfer_id, false, Some("hash_mismatch"))
                    .await?;
                self.emit_progress(TransferProgress {
                    transfer_id: rx.transfer_id,
                    name: rx.name,
                    direction: TransferDirection::Receive,
                    phase: TransferPhase::Failed,
                    bytes_transferred: rx.received,
                    total_bytes: rx.size,
                    error: Some("hash_mismatch".into()),
                });
                return Ok(());
            }
        }
        match rx.sink.finish(&actual_sha).await {
            Ok(saved_path) => {
                self.send_file_result(&rx.transfer_id, true, None).await?;
                self.emit_progress(TransferProgress {
                    transfer_id: rx.transfer_id,
                    name: rx.name.clone(),
                    direction: TransferDirection::Receive,
                    phase: TransferPhase::Completed,
                    bytes_transferred: rx.size,
                    total_bytes: rx.size,
                    error: None,
                });
                let _ = self.events_tx.send(SessionEvent::FileReceived {
                    name: rx.name,
                    saved_path,
                });
            }
            Err(_) => {
                let _ = rx.sink.abort().await;
                self.send_file_result(&rx.transfer_id, false, Some("storage_error"))
                    .await?;
                self.emit_progress(TransferProgress {
                    transfer_id: rx.transfer_id,
                    name: rx.name,
                    direction: TransferDirection::Receive,
                    phase: TransferPhase::Failed,
                    bytes_transferred: rx.received,
                    total_bytes: rx.size,
                    error: Some("storage_error".into()),
                });
            }
        }
        Ok(())
    }

    async fn handle_file_cancel(&self, packet: Packet) -> Result<(), PortError> {
        let pkt_tid = packet.body.get("transfer_id").and_then(Value::as_str);
        let aborted = {
            let mut guard = self.active_receive.lock().await;
            let matches = match (guard.as_ref(), pkt_tid) {
                (Some(r), Some(tid)) => r.transfer_id == tid,
                (Some(_), None) => true,
                (None, _) => false,
            };
            if matches {
                guard.take()
            } else {
                None
            }
        };
        if let Some(rx) = aborted {
            let _ = rx.sink.abort().await;
            self.emit_progress(TransferProgress {
                transfer_id: rx.transfer_id,
                name: rx.name,
                direction: TransferDirection::Receive,
                phase: TransferPhase::Cancelled,
                bytes_transferred: rx.received,
                total_bytes: rx.size,
                error: Some("cancelled".into()),
            });
        }
        let matches_send = match (self.active_send_id.lock().await.as_deref(), pkt_tid) {
            (Some(cur), Some(tid)) => cur == tid,
            (Some(_), None) => true,
            (None, _) => false,
        };
        if matches_send {
            if let Some(tx) = self.outgoing_replies_tx.lock().await.as_ref() {
                let _ = tx.send(packet);
            }
        }
        Ok(())
    }

    /// Send a file over the active RFCOMM session, multiplexed with control/clipboard traffic.
    pub async fn send_file(&self, source: &dyn FileSource) -> Result<String, PortError> {
        let size = source.size();
        if size > MAX_FILE_SIZE {
            return Err(PortError::Storage("file exceeds 1 GiB limit".into()));
        }
        let transfer_id = Uuid::new_v4().to_string();
        let name = source.name().to_string();

        let (reply_tx, mut reply_rx) = mpsc::unbounded_channel();
        let (cancel_tx, cancel_rx) = watch::channel(false);
        {
            let mut active = self.active_send_id.lock().await;
            if active.is_some() {
                return Err(PortError::Connection(
                    "busy: another file transfer is already in progress".into(),
                ));
            }
            *active = Some(transfer_id.clone());
        }
        *self.outgoing_replies_tx.lock().await = Some(reply_tx);
        *self.cancel_send_tx.lock().await = Some(cancel_tx);

        let result = match source.sha256().await {
            Ok(sha256) => {
                self.run_send_file(
                    source,
                    &transfer_id,
                    &name,
                    size,
                    &sha256,
                    &mut reply_rx,
                    cancel_rx,
                )
                .await
            }
            Err(err) => Err(err),
        };

        *self.outgoing_replies_tx.lock().await = None;
        *self.active_send_id.lock().await = None;
        *self.cancel_send_tx.lock().await = None;
        result
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_send_file(
        &self,
        source: &dyn FileSource,
        transfer_id: &str,
        name: &str,
        size: u64,
        sha256: &str,
        reply_rx: &mut mpsc::UnboundedReceiver<Packet>,
        cancel_rx: watch::Receiver<bool>,
    ) -> Result<String, PortError> {
        self.emit_progress(TransferProgress {
            transfer_id: transfer_id.to_string(),
            name: name.to_string(),
            direction: TransferDirection::Send,
            phase: TransferPhase::Offering,
            bytes_transferred: 0,
            total_bytes: size,
            error: None,
        });

        let mut offer_body = Map::new();
        offer_body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
        offer_body.insert("name".into(), Value::String(name.to_string()));
        offer_body.insert("size".into(), Value::from(size));
        offer_body.insert("mime".into(), Value::String(source.mime().to_string()));
        offer_body.insert("sha256".into(), Value::String(sha256.to_string()));
        self.link
            .send(file_packet(FILE_OFFER, offer_body, Vec::new())?)
            .await?;

        let reply = match tokio::time::timeout(Duration::from_secs(30), reply_rx.recv()).await {
            Ok(Some(pkt)) => pkt,
            Ok(None) => {
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Failed,
                    bytes_transferred: 0,
                    total_bytes: size,
                    error: Some("session_closed".into()),
                });
                return Err(PortError::Connection("session closed".into()));
            }
            Err(_) => {
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Failed,
                    bytes_transferred: 0,
                    total_bytes: size,
                    error: Some("timeout".into()),
                });
                return Err(PortError::Connection("file_offer timed out".into()));
            }
        };

        let mut offset = match reply.packet_type.as_str() {
            FILE_ACCEPT => reply.body.get("offset").and_then(Value::as_u64).unwrap_or(0),
            FILE_REJECT => {
                let reason = reply
                    .body
                    .get("reason")
                    .and_then(Value::as_str)
                    .unwrap_or("rejected")
                    .to_string();
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Failed,
                    bytes_transferred: 0,
                    total_bytes: size,
                    error: Some(reason.clone()),
                });
                return Err(PortError::Connection(format!("offer rejected: {reason}")));
            }
            FILE_CANCEL => {
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Cancelled,
                    bytes_transferred: 0,
                    total_bytes: size,
                    error: Some("cancelled".into()),
                });
                return Err(PortError::Connection("cancelled".into()));
            }
            other => {
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Failed,
                    bytes_transferred: 0,
                    total_bytes: size,
                    error: Some("protocol_error".into()),
                });
                return Err(PortError::Connection(format!(
                    "unexpected response to file_offer: {other}"
                )));
            }
        };

        while offset < size {
            if *cancel_rx.borrow() {
                let mut body = Map::new();
                body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
                let _ = self
                    .link
                    .send(file_packet(FILE_CANCEL, body, Vec::new())?)
                    .await;
                self.emit_progress(TransferProgress {
                    transfer_id: transfer_id.to_string(),
                    name: name.to_string(),
                    direction: TransferDirection::Send,
                    phase: TransferPhase::Cancelled,
                    bytes_transferred: offset,
                    total_bytes: size,
                    error: Some("cancelled".into()),
                });
                return Err(PortError::Connection("cancelled".into()));
            }
            let chunk = source.read_chunk(offset, CHUNK_SIZE).await?;
            if chunk.is_empty() {
                return Err(PortError::Storage("unexpected EOF".into()));
            }
            let len = chunk.len() as u64;
            let mut body = Map::new();
            body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
            body.insert("offset".into(), Value::from(offset));
            self.link.send(file_packet(FILE_CHUNK, body, chunk)?).await?;
            offset += len;
            self.emit_progress(TransferProgress {
                transfer_id: transfer_id.to_string(),
                name: name.to_string(),
                direction: TransferDirection::Send,
                phase: TransferPhase::Sending,
                bytes_transferred: offset,
                total_bytes: size,
                error: None,
            });
        }

        let mut complete_body = Map::new();
        complete_body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
        complete_body.insert("sha256".into(), Value::String(sha256.to_string()));
        self.link
            .send(file_packet(FILE_COMPLETE, complete_body, Vec::new())?)
            .await?;

        let result = tokio::time::timeout(Duration::from_secs(30), reply_rx.recv())
            .await
            .map_err(|_| PortError::Connection("file_result timed out".into()))?
            .ok_or_else(|| PortError::Connection("session closed".into()))?;

        if result.packet_type == FILE_RESULT
            && result.body.get("ok").and_then(Value::as_bool) == Some(true)
        {
            self.emit_progress(TransferProgress {
                transfer_id: transfer_id.to_string(),
                name: name.to_string(),
                direction: TransferDirection::Send,
                phase: TransferPhase::Completed,
                bytes_transferred: size,
                total_bytes: size,
                error: None,
            });
            return Ok(transfer_id.to_string());
        }
        let reason = result
            .body
            .get("error")
            .and_then(Value::as_str)
            .unwrap_or("transfer_failed")
            .to_string();
        self.emit_progress(TransferProgress {
            transfer_id: transfer_id.to_string(),
            name: name.to_string(),
            direction: TransferDirection::Send,
            phase: TransferPhase::Failed,
            bytes_transferred: offset,
            total_bytes: size,
            error: Some(reason.clone()),
        });
        Err(PortError::Connection(format!("transfer failed: {reason}")))
    }

    pub async fn cancel_active_transfer(&self) {
        if let Some(tx) = self.cancel_send_tx.lock().await.as_ref() {
            let _ = tx.send(true);
        }
        if let Some(rx) = self.active_receive.lock().await.take() {
            let tid = rx.transfer_id.clone();
            let _ = rx.sink.abort().await;
            let mut body = Map::new();
            body.insert("transfer_id".into(), Value::String(tid));
            if let Ok(pkt) = file_packet(FILE_CANCEL, body, Vec::new()) {
                let _ = self.link.send(pkt).await;
            }
        }
    }

    async fn send_file_reject(&self, transfer_id: &str, reason: &str) -> Result<(), PortError> {
        let mut body = Map::new();
        body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
        body.insert("reason".into(), Value::String(reason.to_string()));
        self.link
            .send(file_packet(FILE_REJECT, body, Vec::new())?)
            .await
    }

    async fn send_file_result(
        &self,
        transfer_id: &str,
        ok: bool,
        error: Option<&str>,
    ) -> Result<(), PortError> {
        let mut body = Map::new();
        body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
        body.insert("ok".into(), Value::Bool(ok));
        if let Some(code) = error {
            body.insert("error".into(), Value::String(code.to_string()));
        }
        self.link
            .send(file_packet(FILE_RESULT, body, Vec::new())?)
            .await
    }

    fn emit_progress(&self, progress: TransferProgress) {
        let _ = self
            .events_tx
            .send(SessionEvent::TransferProgress(progress));
    }

    async fn handle_greeting(&self, packet: &Packet, send_ack: bool) -> Result<(), PortError> {
        if let Some(problem) = validate_greeting(packet) {
            let _ = self.send_error("protocol_error", Some(problem)).await;
            return Err(PortError::Connection(problem.to_string()));
        }
        let protocol = packet.body.get("protocol").and_then(Value::as_u64);
        if protocol != Some(SESSION_PROTOCOL_VERSION) {
            let _ = self
                .send_error("unsupported_version", Some("unsupported session protocol"))
                .await;
            return Err(PortError::Connection("unsupported_version".into()));
        }
        let name = packet
            .body
            .get("device_name")
            .and_then(Value::as_str)
            .unwrap_or("Android")
            .to_string();
        *self.peer_name.lock().await = Some(name.clone());

        if send_ack {
            self.link
                .send(control_packet(HELLO_ACK, self.greeting_body())?)
                .await?;
        } else {
            *self.ready.lock().await = true;
            let _ = self
                .events_tx
                .send(SessionEvent::Ready { peer_name: name });
        }
        Ok(())
    }

    pub async fn send_error(&self, code: &str, message: Option<&str>) -> Result<(), PortError> {
        let mut body = Map::new();
        body.insert("code".into(), Value::String(code.to_string()));
        if let Some(msg) = message {
            body.insert("message".into(), Value::String(msg.to_string()));
        }
        self.link.send(control_packet(ERROR, body)?).await
    }

    pub async fn send_ping(&self) -> Result<(), PortError> {
        let ts = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        let mut body = Map::new();
        body.insert("ts".into(), Value::from(ts));
        self.link.send(control_packet(PING, body)?).await
    }

    pub async fn send_clipboard(&self, text: &str) -> Result<(), PortError> {
        self.link.send(clipboard_packet(text)).await
    }

    pub async fn send_find_phone(&self, duration_s: u32, volume: f64) -> Result<(), PortError> {
        let mut body = Map::new();
        body.insert("duration_s".into(), Value::from(duration_s));
        body.insert("volume".into(), Value::from(volume));
        self.link.send(control_packet(FIND_PHONE, body)?).await
    }

    pub async fn send_find_phone_stop(&self) -> Result<(), PortError> {
        self.link
            .send(control_packet(FIND_PHONE_STOP, Map::new())?)
            .await
    }

    pub async fn send_commands_sync(
        &self,
        commands: &[RemoteCommandSummary],
    ) -> Result<(), PortError> {
        let arr: Vec<Value> = commands
            .iter()
            .map(|c| {
                let mut m = Map::new();
                m.insert("id".into(), Value::String(c.id.clone()));
                m.insert("name".into(), Value::String(c.name.clone()));
                Value::Object(m)
            })
            .collect();
        let mut body = Map::new();
        body.insert("commands".into(), Value::Array(arr));
        self.link.send(control_packet(COMMANDS_SYNC, body)?).await
    }

    pub async fn send_command_result(
        &self,
        command_id: &str,
        result: &CommandExecutionResult,
    ) -> Result<(), PortError> {
        let mut body = Map::new();
        body.insert("command_id".into(), Value::String(command_id.to_string()));
        body.insert("ok".into(), Value::Bool(result.ok));
        if let Some(code) = result.exit_code {
            body.insert("exit_code".into(), Value::from(code));
        }
        if !result.message.is_empty() {
            body.insert("message".into(), Value::String(result.message.clone()));
        }
        self.link.send(control_packet(COMMAND_RESULT, body)?).await
    }

    pub async fn wait_ended(&self) {
        let mut rx = self.ended_rx.clone();
        while !*rx.borrow() {
            if rx.changed().await.is_err() {
                break;
            }
        }
    }

    pub async fn close(&self) -> Result<(), PortError> {
        let already = *self.ended_tx.borrow();
        let _ = self.ended_tx.send(true);
        if !already {
            let _ = self.events_tx.send(SessionEvent::Disconnected);
        }
        self.link.close().await
    }
}

fn validate_greeting(packet: &Packet) -> Option<&'static str> {
    let body = &packet.body;
    match body.get("protocol") {
        Some(v) if !v.is_boolean() && (v.is_i64() || v.is_u64()) => {}
        _ => return Some("protocol must be an integer"),
    }
    if body.get("app_version").and_then(Value::as_str).is_none() {
        return Some("app_version must be a string");
    }
    if body.get("device_name").and_then(Value::as_str).is_none() {
        return Some("device_name must be a string");
    }
    let Some(caps) = body.get("capabilities").and_then(Value::as_array) else {
        return Some("capabilities must be an array");
    };
    if caps.iter().any(|c| c.as_str().is_none()) {
        return Some("capabilities must contain only strings");
    }
    None
}
