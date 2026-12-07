# BLEConnect

An Android and Linux app for seamless clipboard sharing, explicit file transfer,
and finding your phone over Bluetooth.

## Direction

The Linux application is Python with PySide6/Qt; the Android application is
native Kotlin. The wire protocol is implemented twice — Python for Linux,
Kotlin for Android. The canonical dual-implementation contract is stated in
`docs/spec.md` 1.3; both sides implement it against `docs/spec.md` and the
golden vectors in `protocol/vectors/`. Bluetooth has two roles:

- **BLE GATT** carries presence, control messages, find-phone, and clipboard
  text. Android is the peripheral/advertiser; Linux is the central/GATT client.
- **Bluetooth Classic RFCOMM** carries on-demand file transfers.

`docs/spec.md` is the canonical product, protocol, UI, and platform
specification. `docs/architecture.md` records the dependency boundaries.

## Current state

- RFCOMM v2 framing (`protocol.py`) and BLE chunk framing/reassembly
  (`ble_protocol.py`).
- Message names (`messages.py`).
- Ports and use cases for clipboard, file transfer, pairing, and session
  dispatch (`application/`).
- `AppController` and UI-agnostic view models for the Qt interface
  (`presentation/`).
- Linux adapters:
  - BlueZ discovery/pairing and trusted-device persistence.
  - BLE central over `bleak` with chunking and reassembly.
  - RFCOMM profile server and packet link.
  - Wayland/X11 clipboard providers and a change watcher.
  - Local file source and atomic `Downloads/bleconnect` sink.
- Linux composition helper and a small CLI with `send-file` for phone-bound
  transfers.
- File transfer works in both directions: Linux to Android and Android to
  Linux, with SHA-256 verification on the receiving side.
- Unit and integration tests with in-memory fakes.
- Native Kotlin Android app under `android/app/` (Gradle): BLE peripheral,
  foreground service, Compose UI, RFCOMM client, MediaStore, clipboard, find
  phone, and the wire-protocol codecs with their tests.

Not implemented yet:

- Qt interface.
- Clipboard IME for background Android-to-Linux sync.
- Automatic reconnect/backoff and the full GUI orchestration.
- Battery-optimization guidance in the Android app.
- The 30-minute screen-off soak with the native Kotlin service.

## Repository layout

- `src/bleconnect/protocol.py` — RFCOMM v2 framing and validation.
- `src/bleconnect/ble_protocol.py` — BLE frame format, chunking, reassembly.
- `src/bleconnect/messages.py` — message type names and packet helpers.
- `src/bleconnect/application/` — ports, clipboard, file transfer, pairing,
  and session dispatch.
- `src/bleconnect/presentation/` — `AppController` and view models for the
  Qt interface.
- `src/bleconnect/adapters/linux/` — BlueZ pairing, BLE central, RFCOMM,
  clipboard, trusted devices.
- `src/bleconnect/adapters/filesystem/` — local file source and sink.
- `src/bleconnect/platform/` — Linux composition root.
- `android/app/` — native Kotlin Android app (Gradle project).
- `protocol/vectors/` — golden wire vectors shared by the Python and Kotlin
  protocol implementations.
- `tests/` — unit and integration tests with in-memory fakes.
- `docs/spec.md` — canonical specification.
- `docs/architecture.md` — architectural boundaries and dependency direction.

## Development

Use Python 3.11 or newer. Create the environment with `uv sync` and run project
commands with `uv run`.

```sh
uv sync --extra dev --extra linux
uv run pytest
uv run bleconnect --version
```

Extras:

- `linux` — `dbus-next` and `bleak` for BlueZ, BLE, and RFCOMM.
- `gui` — PySide6 and qasync for the future Qt interface.

Clipboard commands use `wl-copy`/`wl-paste` on Wayland or `xclip` on X11; install
the matching desktop package.

## Linux adapter commands

These commands exercise the Linux adapters without a GUI. Run them from the
graphical session so clipboard and BlueZ agents are available.

```sh
# Find the Android BLE peripheral
uv run bleconnect ble-scan

# Send one control ping and wait for pong (production framed BLE service)
uv run bleconnect ble-ping --address AA:BB:CC:DD:EE:FF

# Discover and pair through the desktop BlueZ agent
uv run bleconnect discover
uv run bleconnect pair --address AA:BB:CC:DD:EE:FF
uv run bleconnect forget --address AA:BB:CC:DD:EE:FF

# Accept RFCOMM file transfers and save them under ~/Downloads/bleconnect
uv run bleconnect rfcomm-server

# Send a file to the Android peer (the device must already be trusted)
uv run bleconnect send-file --address AA:BB:CC:DD:EE:FF --path /path/to/file
```

`rfcomm-server` accepts only trusted devices.

`send-file` sends one explicitly selected file to the Android peer. The device
must be trusted first with `uv run bleconnect pair --address ...`. Options:
`--timeout` for the Bluetooth scan and connect (default 10 seconds),
`--connect-timeout` for waiting for the phone to open the RFCOMM link
(default 30 seconds), `--max-size-mib` (default 100), and `--download-dir`
for the fallback receive location. `send-file` replaces `rfcomm-server` while
it runs, because both use the same Bluetooth profile — run one or the other.

```sh
# Check the Android app from Linux over BLE (framed protocol + handshake)
uv run python tools/ble_spike_client.py --address AA:BB:CC:DD:EE:FF
```

`tools/ble_spike_client.py` is a Linux-side BLE test client that speaks the
real framed protocol: it performs the session handshake, pings the phone, and
writes a clipboard frame, so it checks the Android application from Linux
without the full companion. Run it from the repository root; omit `--address`
to scan for the phone instead.

The next milestone is the Linux Qt interface (M3). The native Kotlin Android
app (M4) is implemented; what remains from that milestone is the 30-minute
screen-off soak.
