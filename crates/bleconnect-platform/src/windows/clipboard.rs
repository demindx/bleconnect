//! Windows clipboard adapter and polling watcher backed by `arboard`.

use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use bleconnect_core::ports::{ClipboardPort, ClipboardSnapshot, ClipboardWatcher, PortError};
use tokio::sync::mpsc;

pub struct WindowsClipboard {
    inner: Mutex<arboard::Clipboard>,
}

impl WindowsClipboard {
    pub fn new() -> Result<Self, PortError> {
        let cb = arboard::Clipboard::new().map_err(|e| PortError::Unavailable(e.to_string()))?;
        Ok(Self {
            inner: Mutex::new(cb),
        })
    }
}

#[async_trait]
impl ClipboardPort for WindowsClipboard {
    async fn read_text(&self) -> Result<Option<ClipboardSnapshot>, PortError> {
        let mut guard = self
            .inner
            .lock()
            .map_err(|_| PortError::Unavailable("clipboard lock poisoned".into()))?;
        match guard.get_text() {
            Ok(text) if !text.is_empty() => Ok(Some(ClipboardSnapshot {
                text,
                sensitive: false,
            })),
            Ok(_) => Ok(None),
            Err(arboard::Error::ContentNotAvailable) => Ok(None),
            Err(err) => Err(PortError::Unavailable(err.to_string())),
        }
    }

    async fn write_text(&self, text: &str) -> Result<(), PortError> {
        let mut guard = self
            .inner
            .lock()
            .map_err(|_| PortError::Unavailable("clipboard lock poisoned".into()))?;
        guard
            .set_text(text.to_string())
            .map_err(|e| PortError::Unavailable(e.to_string()))
    }
}

pub struct WindowsClipboardWatcher {
    clipboard: Arc<WindowsClipboard>,
    poll_interval: Duration,
}

impl WindowsClipboardWatcher {
    pub fn new(clipboard: Arc<WindowsClipboard>) -> Self {
        Self {
            clipboard,
            poll_interval: Duration::from_millis(500),
        }
    }
}

#[async_trait]
impl ClipboardWatcher for WindowsClipboardWatcher {
    async fn watch(&self, tx: mpsc::Sender<ClipboardSnapshot>) -> Result<(), PortError> {
        let mut last: Option<String> = self
            .clipboard
            .read_text()
            .await
            .ok()
            .flatten()
            .map(|s| s.text);
        loop {
            tokio::time::sleep(self.poll_interval).await;
            if let Ok(Some(snap)) = self.clipboard.read_text().await {
                if last.as_deref() != Some(snap.text.as_str()) {
                    last = Some(snap.text.clone());
                    if tx.send(snap).await.is_err() {
                        break;
                    }
                }
            }
        }
        Ok(())
    }
}
