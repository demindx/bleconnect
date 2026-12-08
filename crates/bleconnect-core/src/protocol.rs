//! Shared packet model and RFCOMM v2 framing (docs/spec.md section 9.2).

use serde_json::{Map, Value};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

pub const PROTOCOL_VERSION: u64 = 2;
pub const RFCOMM_SERVICE_UUID: &str = "d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10";
pub const MAX_HEADER_SIZE: usize = 64 * 1024;
pub const MAX_PAYLOAD_SIZE: usize = 1024 * 1024;
pub const MAX_CLIPBOARD_BYTES: usize = 64 * 1024;

#[derive(Debug, Error, Clone, PartialEq, Eq)]
#[error("{0}")]
pub struct ProtocolError(pub String);

impl ProtocolError {
    pub fn new(msg: impl Into<String>) -> Self {
        Self(msg.into())
    }
}

/// One application message with an optional binary payload.
#[derive(Debug, Clone, PartialEq)]
pub struct Packet {
    pub packet_type: String,
    pub body: Map<String, Value>,
    pub payload: Vec<u8>,
    pub id: Option<String>,
}

impl Packet {
    pub fn new(
        packet_type: impl Into<String>,
        body: Map<String, Value>,
        payload: Vec<u8>,
        id: Option<String>,
    ) -> Result<Self, ProtocolError> {
        let packet_type = packet_type.into();
        if packet_type.is_empty() {
            return Err(ProtocolError::new("packet type must be a non-empty string"));
        }
        if let Some(ref pid) = id {
            if pid.is_empty() {
                return Err(ProtocolError::new("packet id must be a non-empty string"));
            }
        }
        Ok(Self {
            packet_type,
            body,
            payload,
            id,
        })
    }

    pub fn header(&self) -> Map<String, Value> {
        let mut map = Map::new();
        map.insert("version".to_string(), Value::from(PROTOCOL_VERSION));
        map.insert(
            "type".to_string(),
            Value::String(self.packet_type.clone()),
        );
        map.insert("body".to_string(), Value::Object(self.body.clone()));
        if let Some(ref id) = self.id {
            map.insert("id".to_string(), Value::String(id.clone()));
        }
        map
    }
}

/// Encode one RFCOMM v2 frame: `[4B header_len BE][header JSON][4B payload_len BE][payload]`.
pub fn encode_packet(packet: &Packet) -> Result<Vec<u8>, ProtocolError> {
    if packet.packet_type.is_empty() {
        return Err(ProtocolError::new("packet type must be a non-empty string"));
    }
    if let Some(ref id) = packet.id {
        if id.is_empty() {
            return Err(ProtocolError::new("packet id must be a non-empty string"));
        }
    }
    let header_bytes = serde_json::to_vec(&Value::Object(packet.header()))
        .map_err(|e| ProtocolError::new(format!("packet is not JSON serializable: {e}")))?;

    if header_bytes.is_empty() || header_bytes.len() > MAX_HEADER_SIZE {
        return Err(ProtocolError::new(
            "header size is outside the allowed range",
        ));
    }
    if packet.payload.len() > MAX_PAYLOAD_SIZE {
        return Err(ProtocolError::new(
            "payload size is outside the allowed range",
        ));
    }

    let mut out = Vec::with_capacity(8 + header_bytes.len() + packet.payload.len());
    out.extend_from_slice(&(header_bytes.len() as u32).to_be_bytes());
    out.extend_from_slice(&header_bytes);
    out.extend_from_slice(&(packet.payload.len() as u32).to_be_bytes());
    out.extend_from_slice(&packet.payload);
    Ok(out)
}

/// Decode exactly one complete RFCOMM v2 frame.
pub fn decode_packet(data: &[u8]) -> Result<Packet, ProtocolError> {
    if data.len() < 8 {
        return Err(ProtocolError::new("frame is too short"));
    }
    let header_size = u32::from_be_bytes([data[0], data[1], data[2], data[3]]) as usize;
    if header_size == 0 || header_size > MAX_HEADER_SIZE {
        return Err(ProtocolError::new(format!(
            "invalid header size: {header_size}"
        )));
    }
    let header_end = 4usize
        .checked_add(header_size)
        .ok_or_else(|| ProtocolError::new("header size overflow"))?;
    if data.len() < header_end + 4 {
        return Err(ProtocolError::new("frame is too short"));
    }
    let payload_size = u32::from_be_bytes([
        data[header_end],
        data[header_end + 1],
        data[header_end + 2],
        data[header_end + 3],
    ]) as usize;
    if payload_size > MAX_PAYLOAD_SIZE {
        return Err(ProtocolError::new(format!(
            "invalid payload size: {payload_size}"
        )));
    }
    let payload_start = header_end + 4;
    let payload_end = payload_start
        .checked_add(payload_size)
        .ok_or_else(|| ProtocolError::new("payload size overflow"))?;
    if data.len() != payload_end {
        return Err(ProtocolError::new("frame has trailing or missing bytes"));
    }
    parse_packet(&data[4..header_end], data[payload_start..payload_end].to_vec())
}

/// Read one RFCOMM v2 frame from an async reader.
pub async fn read_packet<R: AsyncRead + Unpin>(reader: &mut R) -> Result<Packet, std::io::Error> {
    let mut len_buf = [0u8; 4];
    reader.read_exact(&mut len_buf).await?;
    let header_size = u32::from_be_bytes(len_buf) as usize;
    if header_size == 0 || header_size > MAX_HEADER_SIZE {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            format!("invalid header size: {header_size}"),
        ));
    }
    let mut header_bytes = vec![0u8; header_size];
    reader.read_exact(&mut header_bytes).await?;

    reader.read_exact(&mut len_buf).await?;
    let payload_size = u32::from_be_bytes(len_buf) as usize;
    if payload_size > MAX_PAYLOAD_SIZE {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            format!("invalid payload size: {payload_size}"),
        ));
    }
    let mut payload = vec![0u8; payload_size];
    reader.read_exact(&mut payload).await?;

    parse_packet(&header_bytes, payload)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e.0))
}

/// Write one RFCOMM v2 frame to an async writer.
pub async fn write_packet<W: AsyncWrite + Unpin>(
    writer: &mut W,
    packet: &Packet,
) -> Result<(), std::io::Error> {
    let bytes = encode_packet(packet)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidInput, e.0))?;
    writer.write_all(&bytes).await?;
    writer.flush().await
}

fn parse_packet(header_bytes: &[u8], payload: Vec<u8>) -> Result<Packet, ProtocolError> {
    let text = std::str::from_utf8(header_bytes)
        .map_err(|_| ProtocolError::new("header is not valid UTF-8 JSON"))?;
    let value: Value = serde_json::from_str(text)
        .map_err(|_| ProtocolError::new("header is not valid UTF-8 JSON"))?;
    let obj = value
        .as_object()
        .ok_or_else(|| ProtocolError::new("header must be a JSON object"))?;

    let version_val = obj
        .get("version")
        .ok_or_else(|| ProtocolError::new("header version is not an integer"))?;
    if version_val.is_boolean() || !version_val.is_i64() && !version_val.is_u64() {
        return Err(ProtocolError::new("header version is not an integer"));
    }
    if version_val.as_u64() != Some(PROTOCOL_VERSION) {
        return Err(ProtocolError::new("unsupported protocol version"));
    }

    let packet_type = obj
        .get("type")
        .and_then(Value::as_str)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ProtocolError::new("packet type must be a non-empty string"))?
        .to_string();

    let body = match obj.get("body") {
        None => Map::new(),
        Some(v) => v
            .as_object()
            .ok_or_else(|| ProtocolError::new("packet body must be an object"))?
            .clone(),
    };

    let id = match obj.get("id") {
        None | Some(Value::Null) => None,
        Some(v) => {
            let s = v
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| ProtocolError::new("packet id must be a non-empty string"))?;
            Some(s.to_string())
        }
    };

    Packet::new(packet_type, body, payload, id)
}
