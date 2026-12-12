# BLEConnect

[![CI](https://github.com/demindx/bleconnect/actions/workflows/ci.yml/badge.svg)](https://github.com/demindx/bleconnect/actions/workflows/ci.yml)
[![Release](https://github.com/demindx/bleconnect/actions/workflows/release.yml/badge.svg)](https://github.com/demindx/bleconnect/actions/workflows/release.yml)

**BLEConnect** is a lightweight, privacy-first **Linux, Windows, and Android** companion over Bluetooth Classic (**RFCOMM v2**) for seamless bidirectional clipboard sync, explicit file transfer with SHA-256 verification, and Find Phone — with zero cloud servers, no Wi-Fi required, and a unified **Material Design 3** interface on every platform.

## Features

- **Seamless Bidirectional Clipboard Sync** — Copy text on your PC (Linux or Windows) and paste on Android immediately. For `Phone → PC`, use the one-tap button/notification **or** enable automatic background sync in one click using the built-in pure-Rust ADB wizard (no external `adb` binary needed). Sensitive/password clipboard entries are automatically skipped.
- **Explicit File Transfers** — Send files in either direction with chunked streaming, live progress (`KB/MB`), cancellation, collision-safe filenames, and end-to-end **SHA-256** verification. Supports drag-and-drop onto the desktop window or the native Android file picker.
- **Find Phone** — Trigger a loud ring on your Android phone from the desktop window or system tray, even when the screen is off.
- **Custom PC Shell Commands & Android SmartHome Tiles** — Define custom PC shell commands (plus 4 OS-appropriate defaults: Lock, Suspend, Reboot, Shutdown) strictly on your PC allowlist, run them from the Android **Commands** tab, or pin them into Android's **Quick Settings → Device control (SmartHome)** shade via `ControlsProviderService`.
- **Phone Battery Level on PC** — Live Android battery percentage and charging indicator (`⚡`) shown right in the desktop system tray tooltip/menu and Material 3 **Overview** card.
- **Phone Notifications → PC** — Mirror Android notifications natively to your Linux desktop (D-Bus `org.freedesktop.Notifications`, with synced dismissal when cleared on the phone) or Windows 10/11 (WinRT Toast notifications). Automatically skips duplicate notifications for apps already running on your PC (Telegram, Discord, Slack, Signal, Steam, Spotify, etc.), and includes a searchable per-app mute list on Android.
- **Unified Material Design 3 UI** — Both the pure-Rust desktop companion (`egui`/`eframe` + native system tray on Linux `ksni` and Windows `tray-icon`) and the native Kotlin Android app (Jetpack Compose Material 3) share the same Cobalt (`#415F91`) dark/light palette, 4-tab navigation (`Overview`, `Files`, `Devices`, `Settings`), and geometric iconography.
- **Single RFCOMM v2 Transport** — Everything runs over one multiplexed Bluetooth Classic RFCOMM stream (SDP UUID `d37b4a30-8e74-4f36-9a01-7d3a8f7c2b10`). The PC runs the persistent RFCOMM server accepting only trusted/bonded peers; Android connects automatically in a foreground service with exponential backoff (`1, 2, 5, 10, 30s`).

## Screenshots

| Desktop (Pure Rust + Material 3) | Android (Kotlin Compose + Material 3) |
| :---: | :---: |
| <img src="docs/images/desktop-overview.png" alt="BLEConnect Desktop" width="460" /> | <img src="docs/images/android-overview.png" alt="BLEConnect Android" width="230" /> |

## Architecture

```mermaid
flowchart LR
    subgraph Desktop["Desktop Companion (Pure Rust: Linux & Windows)"]
        UI["System Tray (ksni / tray-icon) + egui Material 3 Window"] --> Core["bleconnect-core\n(RFCOMM v2, Session, Services, AppController)"]
        Core --> Platform["bleconnect-platform\n(Linux BlueZ/Wayland/X11 · Windows Winsock2/arboard · Rust ADB)"]
    end
    subgraph Android["Android App (Native Kotlin)"]
        Compose["Compose Material 3 UI"] --> FGS["BleConnectService\n(Foreground Service + Seamless Clipboard Watcher)"]
        FGS --> AndroidProto["RFCOMM v2 Client\n(Backoff Reconnect, MediaStore)"]
    end
    Platform <-->|"Bluetooth Classic RFCOMM v2\nHandshake · Heartbeat · Clipboard · Files · Find Phone"| AndroidProto
```

- Protocol contract & golden test vectors: [`docs/spec.md`](docs/spec.md), [`docs/architecture.md`](docs/architecture.md), and [`protocol/vectors/`](protocol/vectors/).
- Both Rust (`crates/bleconnect-core/tests/protocol_vectors.rs`) and Kotlin (`android/app/.../ConformanceVectorsTest.kt`) validate every packet and filename vector dynamically.

---

## Quick Start & How to Use

### 1. Download & Install

Grab the latest binaries from [GitHub Releases](https://github.com/demindx/bleconnect/releases):
- **Linux:** `bleconnect-linux-x86_64.tar.gz` (extract `bleconnect` into `~/.local/bin` or anywhere on `PATH`)
- **Windows:** `bleconnect-windows-x86_64.zip` (extract and double-click `bleconnect.exe`)
- **Android:** `bleconnect-android.apk`

### 2. Pair your phone and PC

Pair your Android phone with your Linux or Windows PC via system Bluetooth settings, **or** from the BLEConnect UI (**Devices → Scan → Pair & Trust**) / CLI:

```sh
# Scan for nearby Bluetooth devices
bleconnect discover

# Pair and mark your phone as trusted for BLEConnect
bleconnect pair --address AA:BB:CC:DD:EE:FF
```

### 3. Start BLEConnect on Desktop

```sh
# Start in the system tray and open the Material 3 window (default when double-clicking)
bleconnect

# Start in the system tray in the background
bleconnect tray

# Start in the system tray and open the window immediately
bleconnect tray --window
```

Click the BLEConnect icon in your system tray to toggle clipboard sync, ring your phone, or open/reopen the window at any time. Closing the window keeps the RFCOMM server and clipboard sync running in the tray.

### 4. Connect from Android

1. Open **BLEConnect** on Android and grant `BLUETOOTH_CONNECT` and `POST_NOTIFICATIONS` permissions.
2. Open the **Devices** tab and tap your paired PC to set it as the RFCOMM target.
3. The status pill turns green (**Connected**) and the foreground service keeps the link alive automatically.

### 5. Enable Seamless `Phone → PC` Clipboard Sync (Optional, Android 10+)

Because Android 10+ restricts background clipboard reads, you can either tap **Send phone clipboard to PC** manually or enable automatic background sync once using the **built-in pure-Rust ADB wizard** (no external `adb` installation required):

1. Enable **USB debugging** (or **Wireless debugging**) on your Android phone.
2. On the desktop app, open **Settings → Seamless Android clipboard setup**:
   - **USB (1-click):** Plug in your phone and click **Grant via USB (1-click)**.
   - **Wi-Fi / TCP:** Enter `IP:PORT` and click **Grant via Wi-Fi**.
   - *(Or from CLI: `bleconnect grant-android-clipboard` / `bleconnect grant-android-clipboard --tcp 192.168.1.50:5555`)*
3. Unplug the cable — permissions persist across reboots. On Android 13+, tap **Allow** once when the system asks to confirm device log access for BLEConnect.

### 6. Everyday Workflows

- **Clipboard (PC → Phone):** Copy any text on Linux/Windows; when **Clipboard sync** is enabled it is pushed to Android automatically (or use **Quick clipboard** on **Overview** and press `Enter`).
- **Clipboard (Phone → PC):** Copy text in any app (when seamless sync is enabled), or tap **Send phone clipboard to PC** in the app / persistent notification.
- **Files (PC → Phone):** Open the **Files** tab, click **Browse** (or drag and drop any file onto the window), and click **Send**. Received files on Android are saved to `Downloads/BLEConnect`.
- **Files (Phone → PC):** Open **Files** on Android, tap **Pick and send file**, and pick any document or photo. Received files on desktop are saved to `~/Downloads/bleconnect` (configurable in **Settings**).
- **Find Phone:** Click **Find phone** on the desktop **Overview** tab or tray menu; tap **Stop ringing** on either device to silence it.
- **PC Commands & SmartHome:** Manage commands on the desktop **Commands** tab (4 defaults included). Run them from Android's **Commands** tab or pin them in **Quick Settings → Device control → BLEConnect**.
- **Phone Notifications → PC:** On Android, open **Settings → Forward notifications to PC → Open Notification access settings** and enable **BLEConnect**. New phone notifications appear natively on Linux (D-Bus) and Windows (Toast) and can be toggled on either device.

---

## Desktop CLI Reference & Examples

All commands work via `bleconnect` (or `bleconnect.exe` on Windows, or `cargo run -p bleconnect-desktop -- <subcommand>`):

```sh
# Show version
bleconnect --version

# Start tray + Material 3 window (same as `bleconnect tray --window`)
bleconnect

# Start the system tray service in the background
bleconnect tray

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

### Desktop Companion (Rust — Linux & Windows)

**Prerequisites:**
- Rust toolchain (`rustc` / `cargo`, stable 1.90+)
- **Linux:** BlueZ (`bluetoothd`), `pkg-config`, `libdbus-1-dev`, `libusb-1.0-0-dev`, plus `wl-clipboard` (Wayland) or `xclip` (X11)
- **Windows:** Windows 10/11 with Bluetooth + MSVC build tools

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
- **Releases ([`.github/workflows/release.yml`](.github/workflows/release.yml)):** Triggered automatically when pushing a version tag (`v*`, e.g. `v0.3.2`) or manually via **Run workflow**. Builds and publishes:
  - `bleconnect-linux-x86_64.tar.gz` (stripped Linux release binary)
  - `bleconnect-windows-x86_64.zip` (Windows `bleconnect.exe` release binary)
  - `bleconnect-android.apk` (Android APK)
  - `SHA256SUMS.txt`

To cut a new release:

```sh
git tag -a v0.3.2 -m "BLEConnect v0.3.2"
git push origin v0.3.2
```
