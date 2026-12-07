# BLEConnect Android App (native Kotlin)

Native Kotlin Android application implementing the BLEConnect wire protocol
from `docs/spec.md` (dual-implementation contract: `docs/spec.md` 1.3 plus the
golden vectors in `protocol/vectors/`). No Python, no Kivy, no pyjnius.

## Project

- Gradle project under `android/app/` (root `bleconnect-android`, module
  `:app`), built with the wrapper in `android/app/gradlew`.
- Package, namespace, and application id `org.bleconnect.app`.
- `minSdk` 29 (Android 10), `targetSdk` 34, `compileSdk` 34, version `0.1.0`.

## Requirements

- JDK 17 (`export JAVA_HOME=$HOME/.sdkman/candidates/java/current`); the
  module compiles to JVM target 17.
- Android SDK with `ANDROID_HOME` pointing at it
  (`export ANDROID_HOME=$HOME/android-sdk`).
- Network access to `dl.google.com` and `repo1.maven.org` on the first build.

## Commands

Run everything from `android/app`:

```sh
cd android/app

# Unit tests: protocol codec, handshake, clipboard policy, file state machine,
# file name rules, shared-vector conformance. No Bluetooth hardware needed.
./gradlew :app:testDebugUnitTest

# Debug APK -> app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleDebug

# Install over a connected device (replaces an existing install)
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Launch the launcher activity
adb shell am start -n org.bleconnect.app/.MainActivity
```

The activity requests the runtime permissions it needs on first launch:
`BLUETOOTH_CONNECT` and `BLUETOOTH_ADVERTISE` on Android 12+, and
`POST_NOTIFICATIONS` on Android 13+.

Device checks — BLE advertising, the GATT handshake, RFCOMM transfer, and find
phone — require a bonded Android device and the Linux companion.

## Permissions

Declared in `app/src/main/AndroidManifest.xml`:

| Permission | Purpose |
| --- | --- |
| `BLUETOOTH`, `BLUETOOTH_ADMIN` (`maxSdkVersion` 30) | legacy Android 10-11 |
| `BLUETOOTH_CONNECT` | Android 12+ connections and pairing |
| `BLUETOOTH_ADVERTISE` | Android 12+ advertising |
| `POST_NOTIFICATIONS` | Android 13+ foreground notification |
| `FOREGROUND_SERVICE` | foreground service |
| `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Android 14+ `connectedDevice` type |

`BLUETOOTH_SCAN` is deliberately not declared: the app is a peripheral and
never scans. `ACCESS_NOTIFICATION_POLICY` is not declared either. The manifest
also requires `android.hardware.bluetooth_le`.

## Bonding

The GATT characteristics are created with `PERMISSION_READ_ENCRYPTED` and
`PERMISSION_WRITE_ENCRYPTED`, so the host must be bonded with the phone before
any characteristic can be read or written. Centrals that are not
`BOND_BONDED` are rejected as soon as they connect.

## Layout

```text
app/src/main/java/org/bleconnect/app/
  BleConnectApp.kt      # application graph
  MainActivity.kt       # launcher activity, permission request
  protocol/             # wire codec, BLE frames, RFCOMM v2, handshake; pure JVM
  transfer/             # file state machine, file name rules, clipboard policy
  ble/                  # BluetoothLeAdvertiser + BluetoothGattServer
  rfcomm/               # RFCOMM client and transfer controller
  session/              # session facade and control dispatcher
  service/              # foreground service (connectedDevice)
  data/                 # clipboard, find phone, MediaStore, SAF
  state/                # observable app state
  ui/                   # Compose screens
```

## Golden vectors

The shared wire vectors live in `<repo>/protocol/vectors/` —
`ble_frames.json`, `rfcomm_packets.json`, and `file_names.json`. They are added
to the unit-test classpath from `app/build.gradle.kts`, so
`:app:testDebugUnitTest` checks the Kotlin implementation against the same
bytes that `uv run pytest` checks on the Python side.

## Not done yet

- The 30-minute screen-off soak has not been run; it must be performed against
  this native service (`docs/spec.md` 12.3 and 16.3).
- Battery-optimization guidance is not implemented, so background reliability
  must not be assumed.
