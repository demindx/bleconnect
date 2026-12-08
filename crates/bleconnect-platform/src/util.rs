//! Portable Bluetooth address & UUID helpers for Windows RFCOMM adapters.

/// Format a Win32 48-bit `BTH_ADDR` (`u64`) into standard `AA:BB:CC:DD:EE:FF`.
pub fn format_bt_addr(addr: u64) -> String {
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        (addr >> 40) & 0xff,
        (addr >> 32) & 0xff,
        (addr >> 24) & 0xff,
        (addr >> 16) & 0xff,
        (addr >> 8) & 0xff,
        addr & 0xff,
    )
}

/// Parse a `AA:BB:CC:DD:EE:FF` Bluetooth MAC string into a Win32 48-bit `BTH_ADDR`.
pub fn parse_bt_addr(s: &str) -> Option<u64> {
    let parts: Vec<&str> = s.trim().split(':').collect();
    if parts.len() != 6 {
        return None;
    }
    let mut out: u64 = 0;
    for part in parts {
        if part.len() != 2 {
            return None;
        }
        let byte = u8::from_str_radix(part, 16).ok()?;
        out = (out << 8) | (byte as u64);
    }
    Some(out)
}

/// Canonical BLEConnect RFCOMM v2 SDP service UUID components
/// (`d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10`).
pub const SERVICE_UUID_DATA1: u32 = 0xd37b_4a30;
pub const SERVICE_UUID_DATA2: u16 = 0x8e74;
pub const SERVICE_UUID_DATA3: u16 = 0x4f36;
pub const SERVICE_UUID_DATA4: [u8; 8] = [0x9a, 0x01, 0x7d, 0x3a, 0x8f, 0x7c, 0x2b, 0x10];

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bt_addr_roundtrip() {
        let addr = parse_bt_addr("c0:d5:e2:f7:6e:74").expect("valid mac");
        assert_eq!(format_bt_addr(addr), "C0:D5:E2:F7:6E:74");
        assert!(parse_bt_addr("invalid").is_none());
        assert!(parse_bt_addr("AA:BB:CC").is_none());
    }
}
