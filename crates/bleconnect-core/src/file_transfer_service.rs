//! RFCOMM v2 file transfer state machine (docs/spec.md section 9 and 11.3).

use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;
use uuid::Uuid;

use crate::file_names::sanitize_file_name;
use crate::messages::{
    file_packet, FILE_ACCEPT, FILE_CANCEL, FILE_CHUNK, FILE_COMPLETE, FILE_OFFER, FILE_REJECT,
    FILE_RESULT,
};
use crate::ports::{
    FileSinkFactory, FileSource, PacketLink, PortError, TransferDirection, TransferPhase,
    TransferProgress,
};

pub const CHUNK_SIZE: usize = 64 * 1024;
pub const MAX_FILE_SIZE: u64 = 1024 * 1024 * 1024; // 1 GiB

pub struct FileTransferService;

impl FileTransferService {
    /// Send one file over an RFCOMM `PacketLink`.
    pub async fn send_file(
        link: &dyn PacketLink,
        source: &dyn FileSource,
        transfer_id: Option<String>,
        progress: Option<mpsc::UnboundedSender<TransferProgress>>,
    ) -> Result<String, PortError> {
        let size = source.size();
        if size > MAX_FILE_SIZE {
            return Err(PortError::Storage("file exceeds 1 GiB limit".into()));
        }
        let transfer_id = transfer_id.unwrap_or_else(|| Uuid::new_v4().to_string());
        let name = source.name().to_string();
        let sha256 = source.sha256().await?;

        emit(
            &progress,
            &transfer_id,
            &name,
            TransferDirection::Send,
            TransferPhase::Offering,
            0,
            size,
            None,
        );

        let mut offer_body = Map::new();
        offer_body.insert("transfer_id".into(), Value::String(transfer_id.clone()));
        offer_body.insert("name".into(), Value::String(name.clone()));
        offer_body.insert("size".into(), Value::from(size));
        offer_body.insert("mime".into(), Value::String(source.mime().to_string()));
        offer_body.insert("sha256".into(), Value::String(sha256.clone()));
        link.send(file_packet(FILE_OFFER, offer_body, Vec::new())?)
            .await?;

        emit(
            &progress,
            &transfer_id,
            &name,
            TransferDirection::Send,
            TransferPhase::AwaitingAccept,
            0,
            size,
            None,
        );

        let reply = link.receive().await?;
        let mut offset: u64 = match reply.packet_type.as_str() {
            FILE_ACCEPT => reply.body.get("offset").and_then(Value::as_u64).unwrap_or(0),
            FILE_REJECT => {
                let reason = reply
                    .body
                    .get("reason")
                    .and_then(Value::as_str)
                    .unwrap_or("rejected")
                    .to_string();
                emit(
                    &progress,
                    &transfer_id,
                    &name,
                    TransferDirection::Send,
                    TransferPhase::Failed,
                    0,
                    size,
                    Some(reason.clone()),
                );
                return Err(PortError::Connection(format!("offer rejected: {reason}")));
            }
            FILE_CANCEL => {
                emit(
                    &progress,
                    &transfer_id,
                    &name,
                    TransferDirection::Send,
                    TransferPhase::Cancelled,
                    0,
                    size,
                    Some("cancelled".into()),
                );
                return Err(PortError::Connection("transfer cancelled".into()));
            }
            other => {
                return Err(PortError::Connection(format!(
                    "unexpected response to file_offer: {other}"
                )));
            }
        };

        while offset < size {
            let chunk = source.read_chunk(offset, CHUNK_SIZE).await?;
            if chunk.is_empty() {
                return Err(PortError::Storage("unexpected EOF while reading file".into()));
            }
            let len = chunk.len() as u64;
            let mut body = Map::new();
            body.insert("transfer_id".into(), Value::String(transfer_id.clone()));
            body.insert("offset".into(), Value::from(offset));
            link.send(file_packet(FILE_CHUNK, body, chunk)?).await?;
            offset += len;
            emit(
                &progress,
                &transfer_id,
                &name,
                TransferDirection::Send,
                TransferPhase::Sending,
                offset,
                size,
                None,
            );
        }

        let mut complete_body = Map::new();
        complete_body.insert("transfer_id".into(), Value::String(transfer_id.clone()));
        complete_body.insert("sha256".into(), Value::String(sha256));
        link.send(file_packet(FILE_COMPLETE, complete_body, Vec::new())?)
            .await?;

        emit(
            &progress,
            &transfer_id,
            &name,
            TransferDirection::Send,
            TransferPhase::Verifying,
            size,
            size,
            None,
        );

        let result = link.receive().await?;
        if result.packet_type == FILE_RESULT
            && result.body.get("ok").and_then(Value::as_bool) == Some(true)
        {
            emit(
                &progress,
                &transfer_id,
                &name,
                TransferDirection::Send,
                TransferPhase::Completed,
                size,
                size,
                None,
            );
            return Ok(transfer_id);
        }
        let reason = result
            .body
            .get("error")
            .and_then(Value::as_str)
            .unwrap_or("transfer_failed")
            .to_string();
        emit(
            &progress,
            &transfer_id,
            &name,
            TransferDirection::Send,
            TransferPhase::Failed,
            offset,
            size,
            Some(reason.clone()),
        );
        Err(PortError::Connection(format!("transfer failed: {reason}")))
    }

    /// Receive one file over an RFCOMM `PacketLink`, verifying size and SHA-256.
    pub async fn receive_file(
        link: &dyn PacketLink,
        sink_factory: &dyn FileSinkFactory,
        progress: Option<mpsc::UnboundedSender<TransferProgress>>,
    ) -> Result<String, PortError> {
        let offer = link.receive().await?;
        if offer.packet_type != FILE_OFFER {
            return Err(PortError::Connection(format!(
                "expected file_offer, got {}",
                offer.packet_type
            )));
        }
        let transfer_id = offer
            .body
            .get("transfer_id")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| PortError::Connection("invalid_offer".into()))?
            .to_string();

        let raw_name = offer.body.get("name").and_then(Value::as_str).unwrap_or("");
        let safe_name = match sanitize_file_name(raw_name) {
            Ok(n) => n,
            Err(_) => {
                send_reject(link, &transfer_id, "invalid_name").await?;
                return Err(PortError::Storage("invalid_name".into()));
            }
        };

        let size = match offer.body.get("size").and_then(Value::as_u64) {
            Some(s) if s <= MAX_FILE_SIZE => s,
            Some(_) => {
                send_reject(link, &transfer_id, "file_too_large").await?;
                return Err(PortError::Storage("file_too_large".into()));
            }
            None => {
                send_reject(link, &transfer_id, "invalid_size").await?;
                return Err(PortError::Storage("invalid_size".into()));
            }
        };

        let expected_sha = offer
            .body
            .get("sha256")
            .and_then(Value::as_str)
            .map(|s| s.to_ascii_lowercase());

        let sink = match sink_factory.open(&safe_name, size).await {
            Ok(s) => s,
            Err(err) => {
                send_reject(link, &transfer_id, "storage_error").await?;
                return Err(err);
            }
        };

        let mut accept_body = Map::new();
        accept_body.insert("transfer_id".into(), Value::String(transfer_id.clone()));
        accept_body.insert("offset".into(), Value::from(0u64));
        link.send(file_packet(FILE_ACCEPT, accept_body, Vec::new())?)
            .await?;

        let mut received: u64 = 0;
        let mut hasher = Sha256::new();

        loop {
            let packet = match link.receive().await {
                Ok(p) => p,
                Err(err) => {
                    let _ = sink.abort().await;
                    return Err(err);
                }
            };
            match packet.packet_type.as_str() {
                FILE_CHUNK => {
                    let offset = packet.body.get("offset").and_then(Value::as_u64);
                    if offset != Some(received) {
                        let _ = sink.abort().await;
                        send_result(link, &transfer_id, false, Some("invalid_offset")).await?;
                        return Err(PortError::Storage("invalid_offset".into()));
                    }
                    if packet.payload.is_empty() {
                        let _ = sink.abort().await;
                        send_result(link, &transfer_id, false, Some("empty_chunk")).await?;
                        return Err(PortError::Storage("empty_chunk".into()));
                    }
                    if received + (packet.payload.len() as u64) > size {
                        let _ = sink.abort().await;
                        send_result(link, &transfer_id, false, Some("size_mismatch")).await?;
                        return Err(PortError::Storage("size_mismatch".into()));
                    }
                    if let Err(err) = sink.write(&packet.payload).await {
                        let _ = sink.abort().await;
                        send_result(link, &transfer_id, false, Some("storage_error")).await?;
                        return Err(err);
                    }
                    hasher.update(&packet.payload);
                    received += packet.payload.len() as u64;
                    emit(
                        &progress,
                        &transfer_id,
                        &safe_name,
                        TransferDirection::Receive,
                        TransferPhase::Receiving,
                        received,
                        size,
                        None,
                    );
                }
                FILE_COMPLETE => {
                    emit(
                        &progress,
                        &transfer_id,
                        &safe_name,
                        TransferDirection::Receive,
                        TransferPhase::Verifying,
                        received,
                        size,
                        None,
                    );
                    if received != size {
                        let _ = sink.abort().await;
                        send_result(link, &transfer_id, false, Some("size_mismatch")).await?;
                        return Err(PortError::Storage("size_mismatch".into()));
                    }
                    let actual_sha = hex::encode(hasher.finalize());
                    let complete_sha = packet
                        .body
                        .get("sha256")
                        .and_then(Value::as_str)
                        .map(|s| s.to_ascii_lowercase())
                        .or(expected_sha);
                    if let Some(expected) = complete_sha {
                        if expected != actual_sha {
                            let _ = sink.abort().await;
                            send_result(link, &transfer_id, false, Some("hash_mismatch")).await?;
                            return Err(PortError::Storage("hash_mismatch".into()));
                        }
                    }
                    let saved_path = match sink.finish(&actual_sha).await {
                        Ok(p) => p,
                        Err(err) => {
                            let _ = sink.abort().await;
                            send_result(link, &transfer_id, false, Some("storage_error")).await?;
                            return Err(err);
                        }
                    };
                    send_result(link, &transfer_id, true, None).await?;
                    emit(
                        &progress,
                        &transfer_id,
                        &safe_name,
                        TransferDirection::Receive,
                        TransferPhase::Completed,
                        size,
                        size,
                        None,
                    );
                    return Ok(saved_path);
                }
                FILE_CANCEL => {
                    let _ = sink.abort().await;
                    emit(
                        &progress,
                        &transfer_id,
                        &safe_name,
                        TransferDirection::Receive,
                        TransferPhase::Cancelled,
                        received,
                        size,
                        Some("cancelled".into()),
                    );
                    return Err(PortError::Connection("cancelled".into()));
                }
                _ => {
                    let _ = sink.abort().await;
                    send_result(link, &transfer_id, false, Some("protocol_error")).await?;
                    return Err(PortError::Connection("protocol_error".into()));
                }
            }
        }
    }
}

async fn send_reject(
    link: &dyn PacketLink,
    transfer_id: &str,
    reason: &str,
) -> Result<(), PortError> {
    let mut body = Map::new();
    body.insert("transfer_id".into(), Value::String(transfer_id.to_string()));
    body.insert("reason".into(), Value::String(reason.to_string()));
    link.send(file_packet(FILE_REJECT, body, Vec::new())?).await
}

async fn send_result(
    link: &dyn PacketLink,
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
    link.send(file_packet(FILE_RESULT, body, Vec::new())?).await
}

#[allow(clippy::too_many_arguments)]
fn emit(
    tx: &Option<mpsc::UnboundedSender<TransferProgress>>,
    transfer_id: &str,
    name: &str,
    direction: TransferDirection,
    phase: TransferPhase,
    bytes_transferred: u64,
    total_bytes: u64,
    error: Option<String>,
) {
    if let Some(tx) = tx {
        let _ = tx.send(TransferProgress {
            transfer_id: transfer_id.to_string(),
            name: name.to_string(),
            direction,
            phase,
            bytes_transferred,
            total_bytes,
            error,
        });
    }
}
