# Architecture

Use a small Clean Architecture / ports-and-adapters structure. Keep feature workflows independent of Bluetooth libraries and desktop or Android APIs.

```text
Linux UI (Qt/CLI) ──> Application services ──> ports
                                                ▲
                          platform adapters ────┘
```

The Android app is a separate native Kotlin codebase under `android/app/`; it
does not import this package. Both sides share only the wire contract; the
canonical dual-implementation statement lives in `docs/spec.md` 1.3.

## Responsibilities

- **Presentation** — Linux Qt views (planned) and CLI. Collect user choices and display status; do not implement transport or file access. The Android UI is native Compose inside the Kotlin app and does not live in this package.
- **Application services** — coordinate actions such as pairing, clipboard synchronization, and downloading a file. Depend on interfaces, not platform packages.
- **Repositories** — load and save application data, such as trusted-device metadata and user preferences. A repository is not the Bluetooth connection itself.
- **Platform adapters** — implement ports using BlueZ/RFCOMM and BLE on Linux, OS clipboard APIs, and filesystem access.
- **Protocol** — packet types, framing, version negotiation, and payload rules, specified once in `docs/spec.md` and implemented per platform (Python, Kotlin) against the same golden vectors.

## Transport split

The canonical transport and protocol details live in `docs/spec.md`. Bluetooth
has two distinct roles:

- **BLE GATT** — presence, control messages, find-phone, and clipboard text.
  Android is the peripheral/advertiser; Linux is the central/GATT client.
- **RFCOMM** — on-demand file transfer only. Linux is the server; Android
  connects when a transfer starts.

Clipboard and file transfer use separate ports even though both ultimately cross
Bluetooth. This keeps platform permissions, reconnection rules, and test fakes
independent.

## Dependency rules

Application services may call ports and protocol code. Platform adapters implement ports and may depend on OS libraries. UI calls application services. Keep dependencies pointing inward: application logic must not import Qt, BlueZ, or desktop clipboard tools.

`protocol/vectors/` holds golden vectors that both protocol implementations
must pass. The Kotlin Android app does not depend on the Python `bleconnect`
package; the canonical dual-implementation contract is `docs/spec.md` 1.3.

The RFCOMM v2 framing is specified once in `docs/spec.md` and implemented
twice — it is not shared code between the Python and the Kotlin side. A rooted
filesystem adapter is reserved for directory browsing, which is an explicit
non-goal of the MVP (`docs/spec.md` 1.2); when it is added it must reject
paths that resolve outside the directory explicitly shared by the user.
Clipboard and file operations should be separate ports because their
permissions and platform behavior differ.

## Native Kotlin Android application

The Android app is a fully native Kotlin application under `android/app/`
(package `org.bleconnect.app`). It does not depend on the Python `bleconnect`
package, and no Python runs on Android.

Package layout inside `android/app/`:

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

Protocol contract: the canonical dual-implementation statement lives in
`docs/spec.md` 1.3, and the decision itself is recorded as a pattern note in
`docs/spec.md` 6.4. In short, the protocol is specified once and implemented
twice (Python and Kotlin) against `docs/spec.md` plus the golden vectors in
`protocol/vectors/`; a protocol change lands there first and both
implementations follow.

## Initial module plan

```text
src/bleconnect/
  protocol.py
  ble_protocol.py
  application/
    pairing_service.py
    clipboard_service.py
    file_transfer_service.py
    file_browser_service.py   # future shared-folder feature
    session.py
    ports.py
  presentation/
    app_controller.py
    view_models.py
  adapters/
    linux/bluez_pairing.py
    linux/ble_central.py
    linux/rfcomm.py
    linux/clipboard.py
    linux/trusted_devices.py
    filesystem/file_source.py
    filesystem/file_sink.py
    filesystem/rooted_files.py  # future shared-folder feature
  platform/
    linux.py
```

Outside this package, `protocol/vectors/` holds the golden vectors shared by
the Python and Kotlin protocol implementations.

Implemented today: RFCOMM v2 framing, BLE frame chunking and
reassembly, message helpers, application ports, clipboard, file-transfer, and
pairing services, a packet dispatcher and session loop with the greeting
handshake, `AppController`, view models for the Qt interface, the Linux
composition root, and the Linux adapters (BlueZ pairing, BLE central, RFCOMM
server, clipboard providers/watcher, trusted devices, local file source/sink,
and the `send-file` command). The core and adapters are covered by
hardware-free tests using in-memory links and fakes. On the Kotlin side,
`android/app/` implements the BLE peripheral, foreground service, Compose UI,
RFCOMM client, MediaStore and SAF storage, clipboard, find phone, and the wire
codec, covered by unit tests and the shared-vector conformance test.

Not implemented yet: Qt views, automatic reconnect/backoff, the clipboard IME,
battery-optimization guidance in the Android app, and the 30-minute screen-off
soak. The Python-side items must implement the ports in
`application/ports.py`; application services do not perform platform work. The
Kotlin app follows `docs/spec.md` 1.3 instead.

Add modules when their first behavior is implemented; avoid empty abstractions and one-class-per-file layering without a use case.
