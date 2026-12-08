# Architecture

Use a small Clean Architecture / ports-and-adapters structure. Keep feature workflows independent of Bluetooth libraries and desktop or Android APIs.

```text
Linux UI (ksni / egui / CLI) ──> AppController / Services ──> ports
                                                               ▲
                                      bleconnect-linux adapters┘
```

The Linux companion is a pure-Rust Cargo workspace (`bleconnect-core`, `bleconnect-linux`, `bleconnect-desktop`). The Android app is a separate native Kotlin codebase under `android/app/`; it does not depend on the Rust crates. Both sides share only the wire contract; the canonical dual-implementation statement lives in `docs/spec.md` 1.3.

## Responsibilities

- **Presentation (`bleconnect-desktop`)** — `ksni` StatusNotifierItem tray, `egui`/`eframe` settings window, and CLI. Collect user choices and display `AppSnapshot` state via `AppController`; do not implement transport or file access. The Android UI is native Compose inside the Kotlin app.
- **Core (`bleconnect-core`)** — protocol codecs, ports, application services (session, clipboard, file transfer, pending transfers, connection manager, pairing), and UI-agnostic `AppSnapshot` / `AppController`. Depends only on standard/async/serde/hash crates, never on BlueZ, D-Bus, `ksni`, or `eframe`.
- **Linux Adapters (`bleconnect-linux`)** — implement core ports using `bluer` (BLE central, pairing, RFCOMM), `zbus` (`org.bluez.Bearer.LE1` dual-mode support), `wl-clipboard`/`xclip`, XDG JSON repositories/autostart, and atomic `.part` local filesystem I/O.
- **Protocol** — packet types, framing, version negotiation, and payload rules, specified once in `docs/spec.md` and implemented per platform (Rust, Kotlin) against the same golden vectors in `protocol/vectors/`.

## Transport

All traffic — session handshake (`hello`/`hello_ack`), heartbeat (`ping`/`pong`), clipboard text, `find_phone`, and chunked file transfers — runs over a single unified **Bluetooth Classic RFCOMM v2** connection (SDP UUID `d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10`). Linux runs the persistent RFCOMM server (`BluezRfcommServer`, accepting only trusted/bonded peers); Android runs the RFCOMM client inside `BleConnectService` with automatic reconnect/backoff.

## Dependency rules

- `bleconnect-core` may depend only on pure protocol/async/crypto/serde crates; it must NEVER depend on `bluer`, `zbus`, `ksni`, `eframe`, `egui`, or desktop clipboard tools.
- `bleconnect-linux` implements `bleconnect-core::ports` and may depend on OS/D-Bus/BlueZ crates.
- `bleconnect-desktop` is the composition root (`src/main.rs`); UI modules (`src/tray.rs`, `src/settings_window.rs`) depend only on `bleconnect-core::presentation` and `bleconnect-core::ports`, never directly on `bleconnect-linux`.
- `protocol/vectors/` holds golden vectors that both Rust (`crates/bleconnect-core/tests/protocol_vectors.rs`) and Kotlin (`ConformanceVectorsTest.kt`) must pass dynamically.

## Rust workspace layout

```text
Cargo.toml
crates/
  bleconnect-core/
    src/
      protocol.rs              # RFCOMM v2 framing and validation
      ble_protocol.rs          # BLE chunk framing and reassembly
      messages.rs              # Message types, error codes, helpers
      file_names.rs            # Filename sanitization and collision naming
      ports.rs                 # Async trait ports and domain types
      session.rs               # Spec 8.6 handshake, heartbeat, dispatch
      clipboard_service.rs     # 64 KiB limit, sensitive filter, echo suppression
      file_transfer_service.rs # Sender/receiver transfer state machine
      pending_transfers.rs     # BLE file_incoming -> RFCOMM coordination
      connection_manager.rs    # Scan -> connect -> hold -> backoff state machine
      pairing_service.rs       # Discover, pair, forget + trusted store
      presentation.rs          # AppSnapshot + AppController facade
    tests/
      protocol_vectors.rs      # Golden wire vector conformance suite
      services.rs              # Hardware-free unit & integration tests
  bleconnect-linux/
    src/
      ble_central.rs           # bluer BLE central + zbus Bearer.LE1 dual-mode
      bluez_pairing.rs         # bluer discovery and pairing
      rfcomm.rs                # bluer RFCOMM server/client PacketLink
      clipboard.rs             # wl-clipboard / xclip + watcher
      trusted_devices.rs       # XDG JSON trusted-device repository
      settings.rs              # XDG JSON settings repository
      autostart.rs             # XDG .desktop autostart manager
      filesystem.rs            # LocalFileSource & atomic .part LocalFileSink
    tests/
      adapters.rs              # Hardware-free filesystem & XDG tests
  bleconnect-desktop/
    src/
      main.rs                  # Composition root & CLI (clap)
      tray.rs                  # ksni StatusNotifierItem tray
      settings_window.rs       # egui/eframe settings & status window
```

## Native Kotlin Android application

The Android app is a fully native Kotlin application under `android/app/` (package `org.bleconnect.app`). It does not depend on the Rust crates.

```text
android/app/app/src/main/java/org/bleconnect/app/
  BleConnectApp.kt     # application graph
  MainActivity.kt      # launcher activity, permission request
  protocol/            # RFCOMM v2 and BLE framing, handshake; no Android classes
  transfer/            # file state machine, file name rules, clipboard policy
  rfcomm/              # remote communication: RFCOMM client, transfer controller
  ble/                 # BluetoothLeAdvertiser and BluetoothGattServer
  session/             # session facade and control dispatcher
  state/               # observable app state
  service/             # foreground service (connectedDevice), notification
  data/                # clipboard, find phone, MediaStore, SAF
  ui/                  # Compose screens; state observed via coroutines/Flow
```

Add modules when their first behavior is implemented; avoid empty abstractions and one-class-per-file layering without a use case.
