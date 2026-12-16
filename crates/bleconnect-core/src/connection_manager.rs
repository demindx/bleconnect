//! RFCOMM server connection lifecycle: listen -> verify trusted -> hold session -> relisten/backoff.
//!
//! Pattern: State machine with Backoff strategy
//! Where: crates/bleconnect-core/src/connection_manager.rs
//! Why: Linux acts as the RFCOMM SDP server; `ConnectionManager` keeps the
//!      listen -> trusted-check -> connected -> backoff lifecycle isolated and
//!      fully testable with a fake `RfcommAcceptor`.
//! Rejected alternative: handling accept loops inside UI/tray code (mixes
//!      connection lifecycle with rendering).

use std::sync::Arc;
use std::time::Duration;

use tokio::sync::watch;
use tracing::{info, warn};

use crate::ports::{
    ConnectionState, FileSinkFactory, PeerInfo, RfcommAcceptor, TrustedDeviceStore,
};
use crate::session::{Session, SessionEvent, HEARTBEAT_INTERVAL, HEARTBEAT_TIMEOUT};

pub const BACKOFF_DELAYS_SECS: &[u64] = &[1, 2, 5, 10, 30];

pub struct ConnectionManager {
    acceptor: Arc<dyn RfcommAcceptor>,
    trusted: Arc<dyn TrustedDeviceStore>,
    sink_factory: Option<Arc<dyn FileSinkFactory>>,
    device_name: String,
    backoff_delays: Vec<Duration>,
    heartbeat_interval: Duration,
    heartbeat_timeout: Duration,
}

impl ConnectionManager {
    pub fn new(
        acceptor: Arc<dyn RfcommAcceptor>,
        trusted: Arc<dyn TrustedDeviceStore>,
        sink_factory: Option<Arc<dyn FileSinkFactory>>,
        device_name: impl Into<String>,
    ) -> Self {
        Self {
            acceptor,
            trusted,
            sink_factory,
            device_name: device_name.into(),
            backoff_delays: BACKOFF_DELAYS_SECS
                .iter()
                .map(|&s| Duration::from_secs(s))
                .collect(),
            heartbeat_interval: HEARTBEAT_INTERVAL,
            heartbeat_timeout: HEARTBEAT_TIMEOUT,
        }
    }

    pub fn with_timings(
        mut self,
        backoff_delays: Vec<Duration>,
        heartbeat_interval: Duration,
        heartbeat_timeout: Duration,
    ) -> Self {
        self.backoff_delays = backoff_delays;
        self.heartbeat_interval = heartbeat_interval;
        self.heartbeat_timeout = heartbeat_timeout;
        self
    }

    /// Accept trusted RFCOMM connections until `stop_rx` becomes `true`.
    pub async fn run<F, G>(
        &self,
        mut stop_rx: watch::Receiver<bool>,
        mut on_state: F,
        mut on_session: G,
    ) where
        F: FnMut(ConnectionState, Option<PeerInfo>),
        G: FnMut(Arc<Session>, tokio::sync::mpsc::UnboundedReceiver<SessionEvent>),
    {
        let mut backoff_idx = 0usize;

        while !*stop_rx.borrow() {
            on_state(ConnectionState::Listening, None);
            let accepted = tokio::select! {
                _ = wait_stop(&mut stop_rx) => break,
                res = self.acceptor.accept() => res,
            };

            match accepted {
                Ok((peer, link)) => {
                    let is_trusted = self
                        .trusted
                        .is_trusted(&peer.address)
                        .await
                        .unwrap_or(false);
                    if !is_trusted {
                        warn!("rejected untrusted RFCOMM peer {}", peer.address);
                        let _ = link.close().await;
                        continue;
                    }
                    backoff_idx = 0;
                    info!("accepted trusted RFCOMM peer {} ({})", peer.name, peer.address);
                    let (session, events) = Session::new(
                        link,
                        self.device_name.clone(),
                        self.sink_factory.clone(),
                    );
                    on_session(Arc::clone(&session), events);
                    on_state(ConnectionState::Connected, Some(peer));
                    tokio::select! {
                        _ = wait_stop(&mut stop_rx) => {
                            let _ = session.close().await;
                            break;
                        }
                        _ = session.run(self.heartbeat_interval, self.heartbeat_timeout) => {}
                    }
                }
                Err(err) => {
                    warn!("RFCOMM accept error: {err}");
                    if *stop_rx.borrow() {
                        break;
                    }
                    on_state(ConnectionState::Backoff, None);
                    let delay = self
                        .backoff_delays
                        .get(backoff_idx)
                        .copied()
                        .unwrap_or(Duration::from_secs(1));
                    tokio::select! {
                        _ = wait_stop(&mut stop_rx) => break,
                        _ = tokio::time::sleep(delay) => {}
                    }
                    backoff_idx =
                        (backoff_idx + 1).min(self.backoff_delays.len().saturating_sub(1));
                }
            }
        }

        on_state(ConnectionState::Stopped, None);
    }
}

async fn wait_stop(stop_rx: &mut watch::Receiver<bool>) {
    while !*stop_rx.borrow() {
        if stop_rx.changed().await.is_err() {
            break;
        }
    }
}
