# Repository Guidelines

## Project Overview

BLEConnect shares clipboard text, transfers explicitly selected files, and
finds the phone over Bluetooth. The Linux companion is a pure-Rust application
(Cargo workspace, `tokio`, `bluer` for BlueZ RFCOMM/pairing, `ksni` for the
system tray, `egui`/`eframe` with Material Design 3 styling for the desktop
window); the Android app is a fully native Kotlin application (Gradle, Jetpack
Compose Material 3, foreground service). All traffic — handshake, heartbeat,
find-phone, clipboard text, and file transfers — runs over a single unified
Bluetooth Classic **RFCOMM v2** connection (Linux is the RFCOMM SDP server;
Android is the RFCOMM client with exponential backoff reconnect). Linux core
logic stays independent of UI and platform crates; the Android app implements
the same wire protocol in Kotlin against the golden vectors in
`protocol/vectors/`.

`docs/spec.md` is the canonical product and protocol specification.
`docs/architecture.md` records architectural boundaries and dependency rules.

## Project Structure & Module Organization

- `Cargo.toml` - Rust workspace manifest.
- `crates/bleconnect-core/` - platform- and UI-independent protocol, use cases,
  ports, and view models (no BlueZ, D-Bus, `ksni`, or `eframe` dependencies):
  - `src/protocol.rs` - RFCOMM v2 framing, UUID, limits, and validation.
  - `src/messages.rs` - message type names, error codes, and helpers.
  - `src/file_names.rs` - filename sanitization and collision-safe naming.
  - `src/ports.rs` - async trait ports and domain value types.
  - `src/session.rs`, `clipboard_service.rs`, `file_transfer_service.rs`,
    `connection_manager.rs`, `pairing_service.rs` - application services and
    state machines.
  - `src/presentation.rs` - UI-agnostic `AppSnapshot` view model and
    `AppController` facade.
  - `tests/protocol_vectors.rs` - golden wire vector conformance suite.
  - `tests/services.rs` - hardware-free unit and integration tests.
- `crates/bleconnect-linux/` - Linux platform adapters (`bluer` RFCOMM server
  and pairing, Wayland/X11 clipboard, XDG trusted devices/settings/autostart,
  local filesystem source/sink).
- `crates/bleconnect-desktop/` - composition root, CLI binary (`bleconnect`),
  `ksni` StatusNotifierItem tray (`src/tray.rs`), and Material Design 3
  `egui`/`eframe` desktop window (`src/theme.rs`, `src/settings_window.rs`).
- `android/app/` - native Kotlin Android app (Gradle project).
- `protocol/vectors/` - golden wire vectors shared by the Rust and Kotlin
  protocol implementations.
- `docs/` - specification, architecture, and operational notes.

Do not create empty crates or placeholder abstractions. Add a module when its
first behavior exists.

## Build, Test, and Development Commands

Use Cargo (`cargo build`, `cargo test`, `cargo run`) for the Linux companion.
The CLI exposes `cargo run -p bleconnect-desktop -- --version` plus the
subcommands documented in `README.md` (`discover`, `pair`, `forget`,
`rfcomm-server`, `send-file`, `tray`).

- Build workspace: `cargo build --workspace`
- Run hardware-free tests (including golden vectors): `cargo test --workspace`
- Run tray app: `cargo run -p bleconnect-desktop -- tray` (pass `--window` to
  open the `egui` settings window immediately)

The Android app is a native Kotlin Gradle project under `android/app/`; it has
no Rust dependencies. Document new executable commands in `README.md`.

## Coding Style & Naming Conventions

- Rust 2021+, rustfmt defaults (4 spaces), `snake_case` modules/functions,
  `PascalCase` types, `SCREAMING_SNAKE_CASE` constants.
- Explicit types on public traits, services, ports, and protocol data.
- Prefer small functions and typed structs/enums over untyped JSON maps at
  service boundaries.
- Use constructor injection (`Arc<dyn Port>`) and pass dependencies explicitly.
- Avoid hidden global mutable state; the composition root (`bleconnect-desktop`)
  owns wiring.
- Code identifiers and repository documentation are English. Explaining changes
  to the maintainer in Russian is welcome.

## Design Principles

- Simplicity by default. Prefer the smallest solution that satisfies the current
  requirement, then refactor when pressure appears.
- KISS: avoid indirection that earns nothing.
- DRY: remove real duplication, not incidental similarity. Apply the rule of
  three before extracting an abstraction.
- YAGNI: do not build speculative features or extension points. YAGNI applies
  to features, not to justified mechanisms such as async I/O or a state machine.
- Composition over inheritance; shallow trait hierarchies.
- Adapters return clear `PortError` values; the facade converts them into
  user-facing state instead of leaking platform errors into the UI.

## Pragmatic Complexity

Complexity is allowed when it is justified. A construct is reasonable when all
of the following hold:

- It solves a concrete current requirement, not a hypothetical one.
- It removes duplication, a class of bugs, or a platform leak.
- It stays isolated and testable without hardware.
- It can be explained in one short note and removed without touching many files.

Do not add complexity "for the future", for symmetry, or because a pattern
exists. Proc macros, generic frameworks, dependency-injection containers, and
event buses are not forbidden, but require a written justification.

For every non-trivial design decision, state a short note:

```text
Pattern: <name>
Where: <module or file:line>
Why: <problem solved and why a simpler option is insufficient>
Rejected alternative: <option and reason>
```

## Design Patterns Policy

Use a pattern only when it names an existing problem. Typical choices:

| Pattern | Typical location | Purpose |
| --- | --- | --- |
| Ports and Adapters | `bleconnect-core/src/ports.rs`, `bleconnect-linux/` | Keep use cases free of platform APIs |
| Strategy | clipboard backends, peer connectors | Choose a backend at runtime |
| Adapter | BlueZ (`bluer`/`zbus`), `ksni`, `egui` | Isolate foreign APIs |
| Repository | trusted devices, settings | Separate persistence from use cases |
| Observer | `tokio::sync::watch` to tray/`egui` | Update views without coupling |
| State | `connection_manager.rs`, `file_transfer_service.rs` | Explicit, testable transitions |
| Facade | `AppController` | One entry point for tray and `egui` |
| Factory / Composition Root | `bleconnect-desktop/src/main.rs` | Assemble concrete adapters once |

Prefer plain methods over Command objects unless queueing or undo is required.
Do not introduce a pattern without a concrete problem it reduces.

## Architecture & Dependency Rules

```text
ksni tray / egui view ──> AppSnapshot / AppController ──> services ──> ports
                                                                        ▲
                                                bleconnect-linux adapters┘
```

- UI (`bleconnect-desktop`) depends on `AppSnapshot` and `AppController`, never
  on adapters directly (only `main.rs` as composition root constructs adapters).
- Services in `bleconnect-core` depend only on ports and protocol modules.
- Adapters in `bleconnect-linux` implement ports and may depend on OS crates.
- `bleconnect-core` must NEVER depend on `bluer`, `zbus`, `ksni`, `eframe`,
  `egui`, or desktop clipboard binaries.
- The Kotlin Android app does not depend on the Rust crates.
- The canonical dual-implementation contract is `docs/spec.md` 1.3; both Rust
  and Kotlin implementations follow it and the golden vectors in
  `protocol/vectors/`.

## Presentation Layer

- Write view models (`AppSnapshot`) and the facade (`AppController`) in
  `bleconnect-core` with no UI crate imports. The Android UI is native Compose
  in Kotlin and shares only the wire contract (`docs/spec.md` 1.3).
- Linux uses `ksni` for the StatusNotifierItem system tray and `eframe`/`egui`
  for the pure-Rust settings window, backed by a `tokio` multi-threaded runtime.
- Views collect input and render state only. Connection, clipboard, and file
  behavior belongs in `AppController` or services.
- Never block the `egui` render thread; spawn async operations on the `tokio`
  runtime handle and read state via `AppController::snapshot()`.

## Documentation

- `docs/spec.md` is the canonical specification: goals, use cases, functional
  requirements, UI flows, protocol, data model, platform constraints, testing,
  and roadmap. Update it when behavior or requirements change.
- `docs/architecture.md` explains boundaries and dependency direction.
- `README.md` documents user-facing commands and setup steps.
- Keep examples runnable; do not document commands or features that do not exist.

## Agents

Primary agent:

- `orchestrator` - plans work, delegates to specialists, and verifies results;
  does not edit files itself.

Specialists (configured in `.agents/skills/` and `.opencode/agents/`):

- `rust-developer` (formerly `python-developer`) - Rust core, Linux adapters,
  CLI, `ksni` tray, `egui` UI, and hardware-free Cargo tests.
- `android-developer` - the native Kotlin Android app: Gradle project, BLE
  peripheral, foreground service, Compose UI, MediaStore, and Android-specific
  tests.
- `code-reviewer` - read-only review of architecture, protocol, tests, and
  pattern notes.
- `test-engineer` - writes and runs hardware-free `cargo test` coverage.
- `android-tester` - builds with Gradle, inspects manifests, and runs ADB/device
  checks.
- `docs-writer` - updates specs, architecture, and README files; does not edit
  code.

Subagents must not commit, push, merge, or edit outside their allowed scope
unless the user explicitly asks. They report findings and the commands actually
run.

## Testing Guidelines

- Use `cargo test --workspace` for Rust unit and integration tests.
- Prefer fakes and injected ports over hardware. Test transport-agnostic
  behavior with in-memory channels or TCP, not RFCOMM.
- Kotlin unit tests for the Android app run with
  `./gradlew :app:testDebugUnitTest`; the shared-vector conformance test lives
  in `crates/bleconnect-core/tests/protocol_vectors.rs` (only the vector data
  lives in `protocol/vectors/`) and must pass on both the Rust and Kotlin sides.
- Both Rust and Kotlin vector conformance tests must read every case in the
  vector files dynamically rather than a fixed list.
- CI must run without Bluetooth hardware.
- Real-device checks require a paired Android device and a Linux machine with
  BlueZ. State which checks were actually run when reporting changes.
- Cover boundaries explicitly: malformed frames, paths outside the shared root,
  missing permissions, disconnects, and reconnect behavior.

## Definition of Done

- Behavior is covered by unit or integration tests that do not need Bluetooth.
- `cargo test --workspace` passes for the changed area (and
  `./gradlew :app:testDebugUnitTest` when Android changes).
- Documentation (`docs/spec.md`, `README.md`, or both) is updated when behavior
  or user-facing commands change.
- `bleconnect-core` has no GUI or platform crate dependencies.
- Non-trivial design decisions include a short pattern note.
- User-facing changes have a manual check or screenshot when practical.

## Commit & Pull Request Guidelines

Commit and push completed work unless the user explicitly says not to. Use
small, logical commits with concise imperative subjects (for example, `Add egui
settings window`) and keep unrelated changes separate. Before committing,
inspect `git status`, `git diff`, and `git log --oneline -10`; stage only the
intended files and never commit secrets, credentials, build outputs, or local
tool state.

Workflow:

- `main` is merge-only. Never commit or push directly to `main`; open a pull
  request instead. If work was started on `main` by mistake, move the commits
  to a branch before continuing.
- Create one branch per issue:
  `issue-<number>-<short-slug>` (for example, `issue-1-m0-spike`). Use
  `chore/<slug>` or `docs/<slug>` for work without an issue.
- Track non-trivial work with a GitHub issue when a remote is available:
  `gh issue create --title "..." --body "..."`. Reference the issue in commit
  messages and in the pull request.
- Push the branch (`git push -u origin <branch>`) and open a pull request with
  `gh pr create --base main --head <branch>`. Pull requests should explain the
  purpose and implementation, list checks run, link related issues, and include
  screenshots or sample output for UI changes.
- Merge through the pull request after checks pass. Do not force-push `main`,
  rewrite published history, or amend a pushed commit unless the user
  explicitly asks.
- If the remote or `gh` authentication is unavailable, report that instead of
  silently leaving work local.

## Configuration & Secrets

Keep credentials and machine-specific settings out of version control. Provide
safe example configuration with placeholders, and document required environment
variables without including live tokens or keys.
