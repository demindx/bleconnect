//! Local filesystem `FileSource` and atomic `.part` `FileSink` adapters.

use std::path::PathBuf;

use async_trait::async_trait;
use bleconnect_core::file_names::{sanitize_file_name, unique_file_name};
use bleconnect_core::ports::{FileSink, FileSinkFactory, FileSource, PortError};
use sha2::{Digest, Sha256};
use tokio::fs::{File, OpenOptions};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio::sync::Mutex;

pub struct LocalFileSource {
    path: PathBuf,
    name: String,
    size: u64,
    mime: String,
}

impl LocalFileSource {
    pub async fn open(path: PathBuf) -> Result<Self, PortError> {
        let meta = tokio::fs::metadata(&path).await?;
        if !meta.is_file() {
            return Err(PortError::Storage("path is not a regular file".into()));
        }
        let name = path
            .file_name()
            .and_then(|s| s.to_str())
            .ok_or_else(|| PortError::Storage("invalid file name".into()))?
            .to_string();
        Ok(Self {
            path,
            name,
            size: meta.len(),
            mime: "application/octet-stream".to_string(),
        })
    }
}

#[async_trait]
impl FileSource for LocalFileSource {
    fn name(&self) -> &str {
        &self.name
    }

    fn size(&self) -> u64 {
        self.size
    }

    fn mime(&self) -> &str {
        &self.mime
    }

    async fn sha256(&self) -> Result<String, PortError> {
        let mut file = File::open(&self.path).await?;
        let mut hasher = Sha256::new();
        let mut buf = vec![0u8; 64 * 1024];
        loop {
            let n = file.read(&mut buf).await?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
        }
        Ok(hex::encode(hasher.finalize()))
    }

    async fn read_chunk(&self, offset: u64, length: usize) -> Result<Vec<u8>, PortError> {
        let mut file = File::open(&self.path).await?;
        file.seek(std::io::SeekFrom::Start(offset)).await?;
        let mut buf = vec![0u8; length];
        let n = file.read(&mut buf).await?;
        buf.truncate(n);
        Ok(buf)
    }
}

pub struct LocalFileSinkFactory {
    download_dir: PathBuf,
}

impl LocalFileSinkFactory {
    pub fn new(download_dir: PathBuf) -> Self {
        Self { download_dir }
    }

    pub fn expand_tilde(path: &str) -> PathBuf {
        if let Some(rest) = path.strip_prefix("~/") {
            if let Some(home) = directories::BaseDirs::new() {
                return home.home_dir().join(rest);
            }
        }
        PathBuf::from(path)
    }
}

#[async_trait]
impl FileSinkFactory for LocalFileSinkFactory {
    async fn open(&self, name: &str, size: u64) -> Result<Box<dyn FileSink>, PortError> {
        let safe = sanitize_file_name(name).map_err(PortError::Storage)?;
        tokio::fs::create_dir_all(&self.download_dir).await?;
        let unique = unique_file_name(&self.download_dir, &safe)?;
        let destination = self.download_dir.join(&unique);
        let temp_path = self.download_dir.join(format!("{unique}.part"));
        let file = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&temp_path)
            .await?;
        Ok(Box::new(LocalFileSink {
            destination,
            temp_path,
            expected_size: size,
            state: Mutex::new(SinkState {
                file: Some(file),
                written: 0,
            }),
        }))
    }
}

struct SinkState {
    file: Option<File>,
    written: u64,
}

pub struct LocalFileSink {
    destination: PathBuf,
    temp_path: PathBuf,
    expected_size: u64,
    state: Mutex<SinkState>,
}

#[async_trait]
impl FileSink for LocalFileSink {
    async fn write(&self, data: &[u8]) -> Result<(), PortError> {
        if data.is_empty() {
            return Ok(());
        }
        let mut guard = self.state.lock().await;
        let file = guard
            .file
            .as_mut()
            .ok_or_else(|| PortError::Storage("file sink is already closed".into()))?;
        file.write_all(data).await?;
        guard.written += data.len() as u64;
        Ok(())
    }

    async fn finish(&self, _sha256: &str) -> Result<String, PortError> {
        let mut guard = self.state.lock().await;
        if guard.written != self.expected_size {
            guard.file.take();
            let _ = tokio::fs::remove_file(&self.temp_path).await;
            return Err(PortError::Storage(
                "received size does not match offer".into(),
            ));
        }
        if let Some(mut file) = guard.file.take() {
            file.flush().await?;
            file.sync_all().await?;
        }
        tokio::fs::rename(&self.temp_path, &self.destination).await?;
        Ok(self.destination.display().to_string())
    }

    async fn abort(&self) -> Result<(), PortError> {
        let mut guard = self.state.lock().await;
        guard.file.take();
        let _ = tokio::fs::remove_file(&self.temp_path).await;
        Ok(())
    }
}
