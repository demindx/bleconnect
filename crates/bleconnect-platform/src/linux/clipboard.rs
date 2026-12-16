//! Linux clipboard adapter (Wayland `wl-clipboard` primary, X11 `xclip` fallback).

use std::process::Stdio;
use std::sync::Arc;
use std::time::Duration;

use async_trait::async_trait;
use bleconnect_core::ports::{ClipboardPort, ClipboardSnapshot, ClipboardWatcher, PortError};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::Command;
use tokio::sync::mpsc;

const SENSITIVE_MIME: &str = "x-kde-passwordManagerHint";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ClipboardBackend {
    Wayland,
    Xclip,
}

pub struct LinuxClipboard {
    backend: ClipboardBackend,
}

impl LinuxClipboard {
    pub fn detect() -> Option<Self> {
        if std::env::var_os("WAYLAND_DISPLAY").is_some()
            && which_exists("wl-copy")
            && which_exists("wl-paste")
        {
            return Some(Self {
                backend: ClipboardBackend::Wayland,
            });
        }
        if std::env::var_os("DISPLAY").is_some() && which_exists("xclip") {
            return Some(Self {
                backend: ClipboardBackend::Xclip,
            });
        }
        None
    }

    pub fn backend(&self) -> ClipboardBackend {
        self.backend
    }

    async fn is_sensitive(&self) -> bool {
        let output = match self.backend {
            ClipboardBackend::Wayland => Command::new("wl-paste").arg("--list-types").output().await,
            ClipboardBackend::Xclip => {
                Command::new("xclip")
                    .args(["-selection", "clipboard", "-o", "-target", "TARGETS"])
                    .output()
                    .await
            }
        };
        match output {
            Ok(out) if out.status.success() => {
                let text = String::from_utf8_lossy(&out.stdout);
                text.lines().any(|line| line.trim() == SENSITIVE_MIME)
            }
            _ => false,
        }
    }
}

#[async_trait]
impl ClipboardPort for LinuxClipboard {
    async fn read_text(&self) -> Result<Option<ClipboardSnapshot>, PortError> {
        let sensitive = self.is_sensitive().await;
        if sensitive {
            return Ok(Some(ClipboardSnapshot {
                text: String::new(),
                sensitive: true,
            }));
        }
        let output = match self.backend {
            ClipboardBackend::Wayland => {
                Command::new("wl-paste")
                    .args(["--no-newline", "--type", "text/plain"])
                    .output()
                    .await
            }
            ClipboardBackend::Xclip => {
                Command::new("xclip")
                    .args(["-selection", "clipboard", "-o", "-target", "UTF8_STRING"])
                    .output()
                    .await
            }
        }
        .map_err(|e| PortError::Unavailable(format!("clipboard read failed: {e}")))?;

        if !output.status.success() {
            return Ok(None);
        }
        let text = String::from_utf8_lossy(&output.stdout).into_owned();
        if text.is_empty() {
            return Ok(None);
        }
        Ok(Some(ClipboardSnapshot {
            text,
            sensitive: false,
        }))
    }

    async fn write_text(&self, text: &str) -> Result<(), PortError> {
        match self.backend {
            ClipboardBackend::Wayland => {
                let mut child = Command::new("wl-copy")
                    .args(["--type", "text/plain;charset=utf-8"])
                    .stdin(Stdio::piped())
                    .stdout(Stdio::null())
                    .stderr(Stdio::piped())
                    .kill_on_drop(true)
                    .spawn()
                    .map_err(|e| {
                        PortError::Unavailable(format!("clipboard write spawn failed: {e}"))
                    })?;
                if let Some(mut stdin) = child.stdin.take() {
                    stdin.write_all(text.as_bytes()).await?;
                }
                let out = tokio::time::timeout(Duration::from_secs(3), child.wait_with_output())
                    .await
                    .map_err(|_| PortError::Unavailable("wl-copy timed out".into()))??;
                if !out.status.success() {
                    let err = String::from_utf8_lossy(&out.stderr);
                    return Err(PortError::Unavailable(format!(
                        "clipboard write failed: {}",
                        err.trim()
                    )));
                }
                Ok(())
            }
            ClipboardBackend::Xclip => {
                // `xclip -i` forks a background selection owner that inherits stderr;
                // piping stderr and calling `wait_with_output()` would hang forever.
                let mut child = Command::new("xclip")
                    .args(["-selection", "clipboard", "-i", "-target", "UTF8_STRING"])
                    .stdin(Stdio::piped())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .kill_on_drop(true)
                    .spawn()
                    .map_err(|e| {
                        PortError::Unavailable(format!("clipboard write spawn failed: {e}"))
                    })?;
                if let Some(mut stdin) = child.stdin.take() {
                    stdin.write_all(text.as_bytes()).await?;
                }
                let status = tokio::time::timeout(Duration::from_secs(3), child.wait())
                    .await
                    .map_err(|_| PortError::Unavailable("xclip timed out".into()))??;
                if !status.success() {
                    return Err(PortError::Unavailable(format!(
                        "xclip exited with status {status}"
                    )));
                }
                Ok(())
            }
        }
    }
}

pub struct LinuxClipboardWatcher {
    clipboard: Arc<LinuxClipboard>,
}

impl LinuxClipboardWatcher {
    pub fn new(clipboard: Arc<LinuxClipboard>) -> Self {
        Self { clipboard }
    }
}

#[async_trait]
impl ClipboardWatcher for LinuxClipboardWatcher {
    async fn watch(&self, tx: mpsc::Sender<ClipboardSnapshot>) -> Result<(), PortError> {
        if self.clipboard.backend() == ClipboardBackend::Wayland {
            if let Ok(mut child) = Command::new("wl-paste")
                .args(["--watch", "echo", "change"])
                .stdout(Stdio::piped())
                .stderr(Stdio::null())
                .kill_on_drop(true)
                .spawn()
            {
                if let Some(stdout) = child.stdout.take() {
                    let mut lines = BufReader::new(stdout).lines();
                    while let Ok(Some(_)) = lines.next_line().await {
                        if let Ok(Some(snap)) = self.clipboard.read_text().await {
                            if tx.send(snap).await.is_err() {
                                break;
                            }
                        }
                    }
                    let _ = child.kill().await;
                    if tx.is_closed() {
                        return Ok(());
                    }
                }
            }
        }

        // Polling fallback (0.5s per spec 10.2).
        let mut last: Option<(String, bool)> = None;
        loop {
            if let Ok(Some(snap)) = self.clipboard.read_text().await {
                let key = (snap.text.clone(), snap.sensitive);
                if last.as_ref() != Some(&key) {
                    last = Some(key);
                    if tx.send(snap).await.is_err() {
                        break;
                    }
                }
            }
            tokio::time::sleep(Duration::from_millis(500)).await;
        }
        Ok(())
    }
}

fn which_exists(binary: &str) -> bool {
    std::env::var_os("PATH")
        .map(|paths| {
            std::env::split_paths(&paths).any(|dir| {
                let candidate = dir.join(binary);
                candidate.is_file()
            })
        })
        .unwrap_or(false)
}
