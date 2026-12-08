---
name: bleconnect-android-test
description: >-
  Builds the native Kotlin BLEConnect Android app with Gradle, runs JUnit and
  shared-vector conformance tests, inspects the APK/manifest, and executes ADB
  or real-device checks via the android-tester subagent. Use when testing,
  building, or verifying the Android app.
---

# BLEConnect Android Build & Device Verification

Delegate Android Gradle builds, APK inspection, and ADB/device verification to
the dedicated `android-tester` subagent without modifying repository source
files.

## Steps

1. **Check requested scope**: Determine whether the user wants unit tests only
   (`:app:testDebugUnitTest`), a debug APK build + manifest/APK inspection
   (`:app:assembleDebug`), or full ADB/real-device verification.
2. **Define `android-tester`**:
   - Read [android-tester.md](../bleconnect-team/references/android-tester.md).
   - Call `define_subagent` with `Name: "android-tester"`,
     `EnableWriteTools: true`, `EnableMCPTools: false`,
     `EnableSubagentTools: false`, and the system prompt from that file.
3. **Invoke `android-tester`**:
   - Call `invoke_subagent` with `TypeName: "android-tester"`,
     `Role: "Android Build and Test Operator"`, `Workspace: "inherit"`, and
     clear instructions specifying which checks to execute.
4. **Report exact evidence**:
   - Summarize commands actually run, pass/fail results, APK inspection
     findings, device state (`adb devices -l`), and any blockers (missing
     device, unauthorized ADB, missing JDK 17 / Android SDK, or network
     restrictions).
   - Never bypass ADB authorization or fabricate hardware test results.
