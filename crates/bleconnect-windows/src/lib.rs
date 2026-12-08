//! Windows platform adapters for BLEConnect (Win32 Winsock2 Bluetooth RFCOMM,
//! paired device enumeration, clipboard, and Registry autostart).

pub mod autostart;
#[cfg(target_os = "windows")]
pub mod bluetooth_pairing;
#[cfg(target_os = "windows")]
pub mod clipboard;
#[cfg(target_os = "windows")]
pub mod rfcomm;
pub mod util;
