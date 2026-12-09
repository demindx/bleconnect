# BLEConnect

[![CI](https://github.com/demindx/bleconnect/actions/workflows/ci.yml/badge.svg)](https://github.com/demindx/bleconnect/actions/workflows/ci.yml)
[![Release](https://github.com/demindx/bleconnect/actions/workflows/release.yml/badge.svg)](https://github.com/demindx/bleconnect/actions/workflows/release.yml)

**BLEConnect** is a lightweight, privacy-first **Linux + Android** companion over Bluetooth Classic (**RFCOMM v2**) for bidirectional clipboard sync, explicit file transfer with SHA-256 verification, and Find Phone — with zero cloud servers, no Wi-Fi required, and a unified **Material Design 3** interface on both platforms.

## Features

- **Bidirectional Clipboard Sync** — Copy text on Linux and paste on Android immediately (and send phone clipboard to Linux in one tap from the app or persistent notification). Sensitive/password clipboard entries are automatically skipped.
- **Explicit File Transfers** — Send files in either direction with chunked streaming, live progress (`KB/MB`), cancellation, collision-safe filenames, and end-to-end **SHA-256** verification. Supports drag-and-drop onto the Linux window or native Android file picker.
- **Find Phone** — Trigger a loud ring on your Android phone from the Linux desktop window or system tray, even when the screen is off.
- **Unified Material Design 3 UI** — Both the pure-Rust Linux companion (`egui`/`eframe` + `ksni` StatusNotifierItem tray) and the native Kotlin Android app (Jetpack Compose Material 3) share the same Cobalt (`#415F91`) dark/light palette, 4-tab navigation (`Overview`, `Files`, `Devices`, `Settings`), and geometric iconography.
- **Single RFCOMM v2 Transport** — Everything runs over one multiplexed Bluetooth Classic RFCOMM stream (SDP UUID `d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10`). Linux runs the persistent RFCOMM server accepting only trusted/bonded peers; Android connects automatically in a foreground service with exponential backoff (`1, 2, 5, 10, 30s`).

## Screenshots

| Linux Desktop (Pure Rust + Material 3) | Android (Kotlin Compose + Material 3) |
| :---: | :---: |
| <img src="docs/images/desktop-overview.png" alt="BLEConnect Linux Desktop" width="460" /> | <img src="docs/images/android-overview.png" alt="BLEConnect Android" width="230" /> |

## Architecture

```mermaid
flowchart LR
    subgraph Linux["Linux Companion (Pure Rust)"]
        UI["ksni Tray + egui Material 3 Window"] --> Core["bleconnect-core\n(RFCOMM v2, Session, Services)"]
        Core --> LinuxAdapters["bleconnect-linux\n(BlueZ RFCOMM, Wayland/X11 Clipboard, XDG)"]
    end
    subgraph Android["Android App (Native Kotlin)"]
        Compose["Compose Material 3 UI"] --> FGS["BleConnectService\n(Foreground Service)"]
        FGS --> AndroidProto["RFCOMM v2 Client\n(Backoff Reconnect, MediaStore)"]
    end
    LinuxAdapters <-->|"Bluetooth Classic RFCOMM v2\nHandshake · Heartbeat · Clipboard · Files · Find Phone"| AndroidProto
```

- Protocol contract & golden test vectors: [`docs/spec.md`](docs/spec.md), [`docs/architecture.md`](docs/architecture.md), and [`protocol/vectors/`](protocol/vectors/).
- Both Rust (`crates/bleconnect-core/tests/protocol_vectors.rs`) and Kotlin (`android/app/.../ConformanceVectorsTest.kt`) validate every packet and filename vector dynamically.

---

## Quick Start & How to Use

### 1. Pair your phone and Linux PC

Pair your Android phone with your Linux machine via your desktop Bluetooth settings, **or** from the BLEConnect CLI:

```sh
# Scan for nearby Bluetooth devices
bleconnect discover

# Pair and mark your phone as trusted for BLEConnect
bleconnect pair --address AA:BB:CC:DD:EE:FF
```

### 2. Start BLEConnect on Linux

```sh
# Run in the system tray (background)
bleconnect tray

# Run in the system tray and open the Material 3 window immediately
bleconnect tray --window
```

Click the BLEConnect icon in your system tray to toggle clipboard sync, ring your phone, or open/reopen the settings window at any time. Closing the window keeps the RFCOMM server and clipboard sync running in the tray.

### 3. Connect from Android

1. Install `bleconnect-android.apk` from [GitHub Releases](https://github.com/demindx/bleconnect/releases) (or build with Gradle).
2. Open **BLEConnect** on Android and grant `BLUETOOTH_CONNECT` and `POST_NOTIFICATIONS` permissions.
3. Open the **Devices** tab and tap your paired Linux PC to set it as the RFCOMM target.
4. The status pill turns green (**Connected**) and the foreground service keeps the link alive automatically.

### 4. Everyday Workflows

- **Clipboard (Linux -> Phone):** Copy any text on Linux; when **Clipboard sync** is enabled it is pushed to Android automatically (or use the **Quick clipboard** input on **Overview** and press `Enter`).
- **Clipboard (Phone -> Linux):** Tap **Send phone clipboard to PC** in the Android app or **Send clipboard** directly in the persistent notification.
  - *Optional seamless background sync (Android 10+):* Open **Settings → Seamless Android clipboard setup** on the desktop app and click **Grant via USB (1-click)** (or enter `IP:PORT` for Wi-Fi ADB) — uses built-in Rust ADB with no external `adb` binary required! Or run `bleconnect grant-android-clipboard` from the CLI.
- **Files (Linux -> Phone):** Open the **Files** tab, click **Browse** (or drag and drop any file onto the window), and click **Send**. Received files on Android are saved to `Downloads/BLEConnect`.
- **Files (Phone -> Linux):** Open **Files** on Android, tap **Pick and send file**, and pick any document or photo. Received files on Linux are saved to `~/Downloads/bleconnect` (configurable in **Settings**).
- **Find Phone:** Click **Find phone** on the Linux **Overview** tab or in the tray menu; tap **Stop ringing** on either device to silence it.

---

## Linux CLI Reference & Examples

All commands work via the installed `bleconnect` binary or `cargo run -p bleconnect-desktop -- <subcommand>`:

```sh
# Show version
bleconnect --version

# Start the system tray service (and optionally open the GUI)
bleconnect tray
bleconnect tray --window

# Discover nearby Bluetooth devices
bleconnect discover

# Pair and trust a phone by Bluetooth MAC address
bleconnect pair --address AA:BB:CC:DD:EE:FF

# Remove a phone from trusted devices
bleconnect forget --address AA:BB:CC:DD:EE:FF

# Headless: accept one incoming file transfer into ~/Downloads/bleconnect
bleconnect rfcomm-server

# Headless: send a file to a trusted Android peer over RFCOMM
bleconnect send-file --address AA:BB:CC:DD:EE:FF /path/to/photo.jpg

# Grant seamless Android clipboard permissions via built-in Rust ADB (USB or Wi-Fi)
bleconnect grant-android-clipboard
bleconnect grant-android-clipboard --tcp 192.168.1.50:5555
```

---

## Building from Source

### Linux Companion (Rust)

**Prerequisites:**
- Rust toolchain (`rustc` / `cargo`, edition 2021+)
- BlueZ (`bluetoothd`) and `libdbus-1-dev` / `pkg-config`
- Clipboard utilities: `wl-copy` & `wl-paste` on Wayland (`wl-clipboard`), or `xclip` on X11

```sh
# Run hardware-free unit, integration, and golden-vector tests
cargo test --workspace

# Build debug or release binary
cargo build --workspace
cargo build --release -p bleconnect-desktop
```

### Android App (Kotlin + Gradle)

**Prerequisites:**
- JDK 17 and Android SDK (API 34, `ANDROID_HOME` configured)

```sh
cd android/app

# Run JVM unit tests and shared-vector conformance suite
./gradlew :app:testDebugUnitTest

# Build debug APK
./gradlew :app:assembleDebug

# Install onto a connected Android device via ADB
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

See [`android/app/README.md`](android/app/README.md) for more Android-specific details.

---

## CI & Releases

GitHub Actions automates verification and release packaging:

- **CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)):** Runs on every push to `main` and every pull request — executes `cargo test --workspace` and release builds on both **Linux** and **Windows**, runs `./gradlew :app:testDebugUnitTest :app:assembleDebug`, and uploads the debug APK artifact.
- **Releases ([`.github/workflows/release.yml`](.github/workflows/release.yml)):** Triggered automatically when pushing a version tag (`v*`, e.g. `v0.3.0`) or manually via **Run workflow**. Builds and publishes:
  - `bleconnect-linux-x86_64.tar.gz` (stripped Linux release binary)
  - `bleconnect-windows-x86_64.zip` (Windows `bleconnect.exe` release binary)
  - `bleconnect-android.apk` (Android APK)
  - `SHA256SUMS.txt`

To cut a new release:

```sh
git tag v0.2.0
git push origin v0.2.0
```
