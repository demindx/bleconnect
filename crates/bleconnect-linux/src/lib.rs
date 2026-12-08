//! Linux platform adapters for BLEConnect (BlueZ RFCOMM/pairing, clipboard, XDG storage, filesystem).

pub mod autostart;
#[cfg(target_os = "linux")]
pub mod bluez_pairing;
pub mod clipboard;
pub mod filesystem;
#[cfg(target_os = "linux")]
pub mod rfcomm;
pub mod settings;
pub mod trusted_devices;
