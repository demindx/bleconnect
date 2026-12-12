//! Shared message type names, error codes, and packet helpers (docs/spec.md section 14).

use serde_json::{Map, Value};

use crate::protocol::{Packet, ProtocolError};

pub const CLIPBOARD: &str = "clipboard";
pub const HELLO: &str = "hello";
pub const HELLO_ACK: &str = "hello_ack";
pub const PING: &str = "ping";
pub const PONG: &str = "pong";
pub const FIND_PHONE: &str = "find_phone";
pub const FIND_PHONE_STOP: &str = "find_phone_stop";
pub const FILE_INCOMING: &str = "file_incoming";
pub const COMMANDS_SYNC: &str = "commands_sync";
pub const COMMAND_RUN: &str = "command_run";
pub const COMMAND_RESULT: &str = "command_result";
pub const BATTERY: &str = "battery";
pub const NOTIFICATION: &str = "notification";
pub const NOTIFICATION_REMOVED: &str = "notification_removed";
pub const ERROR: &str = "error";

pub const FILE_OFFER: &str = "file_offer";
pub const FILE_ACCEPT: &str = "file_accept";
pub const FILE_REJECT: &str = "file_reject";
pub const FILE_CHUNK: &str = "file_chunk";
pub const FILE_COMPLETE: &str = "file_complete";
pub const FILE_RESULT: &str = "file_result";
pub const FILE_CANCEL: &str = "file_cancel";

pub const CONTROL_TYPES: &[&str] = &[
    HELLO,
    HELLO_ACK,
    PING,
    PONG,
    FIND_PHONE,
    FIND_PHONE_STOP,
    FILE_INCOMING,
    COMMANDS_SYNC,
    COMMAND_RUN,
    COMMAND_RESULT,
    BATTERY,
    NOTIFICATION,
    NOTIFICATION_REMOVED,
    ERROR,
];

pub const FILE_TYPES: &[&str] = &[
    FILE_OFFER,
    FILE_ACCEPT,
    FILE_REJECT,
    FILE_CHUNK,
    FILE_COMPLETE,
    FILE_RESULT,
    FILE_CANCEL,
];

pub const ERROR_CODES: &[&str] = &[
    // 14.1 transport and session codes
    "unsupported_version",
    "protocol_error",
    "timeout",
    "closed",
    // 14.2 file-transfer codes
    "busy",
    "file_too_large",
    "invalid_offer",
    "invalid_size",
    "invalid_name",
    "invalid_offset",
    "invalid_chunk",
    "empty_chunk",
    "size_mismatch",
    "hash_mismatch",
    "storage_error",
    "unknown_transfer",
    "rejected",
    "cancelled",
    "transfer_failed",
];

pub fn is_control(packet_type: &str) -> bool {
    CONTROL_TYPES.contains(&packet_type)
}

pub fn is_file(packet_type: &str) -> bool {
    FILE_TYPES.contains(&packet_type)
}

pub fn is_error_code(value: &str) -> bool {
    ERROR_CODES.contains(&value)
}

/// Echo integer `ts` in `pong` body when present; omit otherwise (spec 8.6).
pub fn pong_body(ping_body: &Map<String, Value>) -> Map<String, Value> {
    let mut out = Map::new();
    if let Some(ts) = ping_body.get("ts") {
        if !ts.is_boolean() && (ts.is_i64() || ts.is_u64()) {
            out.insert("ts".to_string(), ts.clone());
        }
    }
    out
}

pub fn coerce_error_code<'a>(value: Option<&'a str>, fallback: &'a str) -> &'a str {
    debug_assert!(is_error_code(fallback));
    match value {
        Some(v) if is_error_code(v) => v,
        _ => fallback,
    }
}

pub fn coerce_incoming_error_code(value: Option<&Value>) -> String {
    match value.and_then(Value::as_str) {
        None => "protocol_error".to_string(),
        Some(s) if is_error_code(s) => s.to_string(),
        Some(_) => "transfer_failed".to_string(),
    }
}

pub fn clipboard_packet(text: impl Into<String>) -> Packet {
    let mut body = Map::new();
    body.insert("text".to_string(), Value::String(text.into()));
    Packet {
        packet_type: CLIPBOARD.to_string(),
        body,
        payload: Vec::new(),
        id: None,
    }
}

pub fn control_packet(
    packet_type: &str,
    body: Map<String, Value>,
) -> Result<Packet, ProtocolError> {
    if !is_control(packet_type) {
        return Err(ProtocolError::new(format!(
            "not a control message type: {packet_type}"
        )));
    }
    Packet::new(packet_type, body, Vec::new(), None)
}

pub fn file_packet(
    packet_type: &str,
    body: Map<String, Value>,
    payload: Vec<u8>,
) -> Result<Packet, ProtocolError> {
    if !is_file(packet_type) {
        return Err(ProtocolError::new(format!(
            "not a file message type: {packet_type}"
        )));
    }
    Packet::new(packet_type, body, payload, None)
}
