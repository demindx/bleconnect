//! Clipboard synchronization service (docs/spec.md section 10).

use std::sync::Arc;
use tokio::sync::Mutex;

use crate::ports::{ClipboardPort, ClipboardSnapshot, PortError};
use crate::protocol::MAX_CLIPBOARD_BYTES;

struct EchoState {
    enabled: bool,
    last_sent: Option<String>,
    last_received: Option<String>,
}

/// Applies clipboard policy: 64 KiB limit, sensitivity filtering, echo suppression.
pub struct ClipboardService {
    clipboard: Arc<dyn ClipboardPort>,
    state: Mutex<EchoState>,
}

impl ClipboardService {
    pub fn new(clipboard: Arc<dyn ClipboardPort>, enabled: bool) -> Self {
        Self {
            clipboard,
            state: Mutex::new(EchoState {
                enabled,
                last_sent: None,
                last_received: None,
            }),
        }
    }

    pub async fn set_enabled(&self, enabled: bool) {
        self.state.lock().await.enabled = enabled;
    }

    pub async fn is_enabled(&self) -> bool {
        self.state.lock().await.enabled
    }

    /// Decide whether a local clipboard snapshot should be transmitted.
    pub async fn prepare_outgoing(&self, snapshot: &ClipboardSnapshot) -> Option<String> {
        let mut state = self.state.lock().await;
        if !state.enabled || snapshot.sensitive || snapshot.text.trim().is_empty() {
            return None;
        }
        if snapshot.text.len() > MAX_CLIPBOARD_BYTES {
            return None;
        }
        if state.last_received.as_deref() == Some(snapshot.text.as_str()) {
            return None;
        }
        if state.last_sent.as_deref() == Some(snapshot.text.as_str()) {
            return None;
        }
        state.last_sent = Some(snapshot.text.clone());
        state.last_received = None;
        Some(snapshot.text.clone())
    }

    /// Apply incoming clipboard text from the peer with echo suppression.
    pub async fn apply_incoming(&self, text: &str) -> Result<bool, PortError> {
        if text.trim().is_empty() || text.len() > MAX_CLIPBOARD_BYTES {
            return Ok(false);
        }
        {
            let state = self.state.lock().await;
            if !state.enabled {
                return Ok(false);
            }
            if state.last_sent.as_deref() == Some(text) {
                return Ok(false);
            }
            if state.last_received.as_deref() == Some(text) {
                return Ok(false);
            }
        }
        self.clipboard.write_text(text).await?;
        let mut state = self.state.lock().await;
        state.last_received = Some(text.to_string());
        state.last_sent = None;
        Ok(true)
    }
}
