//! Conformance tests against every case in `protocol/vectors/rfcomm_packets.json` and `file_names.json`.

use std::path::PathBuf;

use bleconnect_core::file_names::sanitize_file_name;
use bleconnect_core::protocol::{decode_packet, encode_packet, Packet};
use serde_json::{Map, Value};

fn vectors_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .parent()
        .unwrap()
        .parent()
        .unwrap()
        .join("protocol")
        .join("vectors")
}

fn load_cases(filename: &str) -> Vec<Value> {
    let path = vectors_dir().join(filename);
    let text = std::fs::read_to_string(&path)
        .unwrap_or_else(|e| panic!("failed to read {}: {e}", path.display()));
    let doc: Value = serde_json::from_str(&text)
        .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
    assert_eq!(doc["format_version"].as_u64(), Some(1));
    let cases = doc["cases"]
        .as_array()
        .expect("cases must be a non-empty array")
        .clone();
    assert!(!cases.is_empty(), "{filename} has no cases");
    cases
}

fn unhex(val: &Value) -> Vec<u8> {
    let s = val.as_str().expect("expected hex string");
    let raw = s.strip_prefix("hex:").expect("expected hex: prefix");
    hex::decode(raw).unwrap_or_else(|e| panic!("bad hex {s}: {e}"))
}

fn parse_packet(v: &Value) -> Packet {
    let packet_type = v["type"].as_str().unwrap().to_string();
    let body: Map<String, Value> = v["body"].as_object().unwrap().clone();
    let payload = unhex(&v["payload"]);
    let id = v["id"].as_str().map(ToString::to_string);
    Packet::new(packet_type, body, payload, id).expect("valid test packet")
}

#[test]
fn rfcomm_vectors_all_cases_pass() {
    let cases = load_cases("rfcomm_packets.json");
    for case in &cases {
        let name = case["name"].as_str().unwrap();
        let kind = case["kind"].as_str().unwrap();
        let inputs = &case["inputs"];
        let expected = &case["expected"];

        match kind {
            "rfcomm_roundtrip" => {
                let packet = parse_packet(&inputs["packet"]);
                let expected_frame = unhex(&expected["frame"]);
                let encoded = encode_packet(&packet)
                    .unwrap_or_else(|e| panic!("case {name} encode failed: {e}"));
                assert_eq!(encoded, expected_frame, "case {name} encoded bytes");
                let decoded = decode_packet(&expected_frame)
                    .unwrap_or_else(|e| panic!("case {name} decode failed: {e}"));
                assert_eq!(decoded, parse_packet(&expected["packet"]), "case {name}");
            }
            "rfcomm_decode_error" => {
                let res = decode_packet(&unhex(&inputs["hex"]));
                assert!(res.is_err(), "case {name} should have failed");
            }
            other => panic!("unhandled RFCOMM vector kind: {other} in case {name}"),
        }
    }
}

#[test]
fn file_name_vectors_all_cases_pass() {
    let cases = load_cases("file_names.json");
    for case in &cases {
        let name = case["name"].as_str().unwrap();
        let input_name = case["inputs"]["name"].as_str().unwrap();
        let outcome = case["expected"]["outcome"].as_str().unwrap();
        match outcome {
            "accepted" => {
                let exp = case["expected"]["name"].as_str().unwrap();
                let actual = sanitize_file_name(input_name)
                    .unwrap_or_else(|e| panic!("case {name} should be accepted: {e}"));
                assert_eq!(actual, exp, "case {name}");
            }
            "rejected" => {
                let res = sanitize_file_name(input_name);
                assert!(res.is_err(), "case {name} should be rejected, got {res:?}");
            }
            other => panic!("unexpected outcome {other} in case {name}"),
        }
    }
}
