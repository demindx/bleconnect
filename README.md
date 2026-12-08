# BLEConnect

An Android and Linux app for seamless clipboard sharing, explicit file transfer,
and finding your phone over Bluetooth.

## Direction

The Linux companion is a pure-Rust application (`tokio`, `bluer`, `ksni` system
tray, `egui`/`eframe` Material Design 3 UI); the Android application is native
Kotlin (Gradle, Jetpack Compose Material 3 with Dynamic Color, foreground
service). Both sides communicate over a single unified **Bluetooth Classic
RFCOMM v2** connection (SDP UUID `d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10`):

- **Linux** runs the persistent RFCOMM server (accepting only trusted/bonded
  peers).
- **Android** runs the RFCOMM client in a foreground service (`connectedDevice`)
  with automatic exponential-backoff reconnect (`1, 2, 5, 10, 30s`).
- One multiplexed RFCOMM v2 stream carries `hello`/`hello_ack`, `ping`/`pong`
  heartbeat, `clipboard`, `find_phone`/`find_phone_stop`, and chunked file
  transfers (`file_offer`..`file_result`) with SHA-256 verification.

Shared golden vectors live in `protocol/vectors/` (`rfcomm_packets.json`,
`file_names.json`) and are verified by both Rust and Kotlin unit tests.

## Development

Requires Rust (`rustc` / `cargo`, edition 2021) and BlueZ on Linux.

```sh
cargo test --workspace
cargo build --workspace
cargo run -p bleconnect-desktop -- --version
```

Clipboard commands use `wl-copy`/`wl-paste` on Wayland or `xclip` on X11.

## Linux commands

```sh
# Start the system tray app (ksni)
cargo run -p bleconnect-desktop -- tray

# Start the tray app and open the Material 3 egui window immediately
cargo run -p bleconnect-desktop -- tray --window

# Discover, pair, and forget devices via BlueZ
cargo run -p bleconnect-desktop -- discover
cargo run -p bleconnect-desktop -- pair --address AA:BB:CC:DD:EE:FF
cargo run -p bleconnect-desktop -- forget --address AA:BB:CC:DD:EE:FF

# Accept one incoming RFCOMM file transfer into ~/Downloads/bleconnect (headless)
cargo run -p bleconnect-desktop -- rfcomm-server

# Send a file over RFCOMM to a trusted Android peer
cargo run -p bleconnect-desktop -- send-file --address AA:BB:CC:DD:EE:FF /path/to/file
```

## Android app

See `android/app/README.md` for Gradle build, unit test
(`./gradlew :app:testDebugUnitTest`), and ADB installation instructions.
