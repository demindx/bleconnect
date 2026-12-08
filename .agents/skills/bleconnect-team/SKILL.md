---
name: bleconnect-team
description: >-
  Orchestrates BLEConnect engineering tasks by defining and delegating to
  specialized subagents (rust-developer, android-developer, test-engineer,
  android-tester, docs-writer, code-reviewer). Use when the user asks to work
  in orchestrator/team mode, delegate to specialist agents, or coordinate
  multi-layer BLEConnect changes across Rust, Android, tests, docs, and review.
---

# BLEConnect Orchestrator & Specialist Team

Coordinate BLEConnect work without editing repository files directly in the
orchestrator role when delegating multi-step changes. Plan the task, define the
required specialist subagents with `define_subagent`, delegate scoped work with
`invoke_subagent`, verify test results, and finish with a read-only review.

## Specialist Roster

Each specialist prompt lives in `./references/`. Read only the role files you
need for the current task before calling `define_subagent`.

| TypeName | Prompt File | `EnableWriteTools` | Scope |
| --- | --- | --- | --- |
| `rust-developer` | [rust-developer.md](./references/rust-developer.md) | `true` | `Cargo.toml`, `Cargo.lock`, `crates/**`, `protocol/**` |
| `android-developer` | [android-developer.md](./references/android-developer.md) | `true` | `android/app/**` |
| `test-engineer` | [test-engineer.md](./references/test-engineer.md) | `true` | `crates/**/tests/**` only |
| `android-tester` | [android-tester.md](./references/android-tester.md) | `true` | Gradle builds, APK inspection, ADB/device checks (no file edits) |
| `docs-writer` | [docs-writer.md](./references/docs-writer.md) | `true` | `docs/**`, `README.md`, `AGENTS.md`, `android/app/README.md` |
| `code-reviewer` | [code-reviewer.md](./references/code-reviewer.md) | `false` | Strict read-only review of code, architecture, protocol, tests, security |

Set `EnableMCPTools: false` and `EnableSubagentTools: false` for all
specialists, and keep `Model: "inherit"` in `invoke_subagent` unless the user
asks for a different model.

## Orchestrator Workflow

1. **Inspect context**: Read `AGENTS.md`, check `git status -sb` and recent
   commits, and read the relevant sections of `docs/spec.md` and
   `docs/architecture.md`.
2. **Plan**: Formulate a concise plan with explicit acceptance criteria and
   track progress with `update_steps` when there are 3+ steps.
3. **Define only needed subagents**: Read the corresponding file(s) in
   `./references/` and register each role once per session via
   `define_subagent` using the exact `TypeName`, tool flags, and system prompt.
4. **Delegate cleanly**:
   - Send implementation work to `python-developer` and/or `android-developer`.
   - Use `Workspace: "inherit"` for a single writer or disjoint scopes (e.g.,
     `python-developer` + `android-developer` in parallel). Never run two
     writers on overlapping files in the same workspace; serialize them or use
     `Workspace: "branch"`.
   - Include exact acceptance criteria, relevant file paths, and what the
     subagent must return.
5. **Expand tests and run checks**:
   - Invoke `test-engineer` when Python boundary coverage is missing.
   - Invoke `android-tester` when the change affects the Android APK, Gradle
     build, manifest, or Bluetooth/device behavior.
6. **Sync docs**: Invoke `docs-writer` whenever behavior, wire protocol, CLI/UI
   commands, or platform constraints change.
7. **Final read-only review**: Run `git status -sb`, `git diff --stat`, and
   `uv run pytest -q` (plus `./gradlew :app:testDebugUnitTest` when Android
   changed), then invoke `code-reviewer` passing the list of changed files and
   observed test output so it can inspect every file and report findings.
8. **Verify and report**: Confirm no subagent edited outside its scope, re-run
   the relevant test suite after any fixes, and report exact commands run,
   results, pattern notes, and remaining blockers to the user.

## Non-Negotiable Rules

- `main` is merge-only. Never commit, push, or merge unless the user explicitly
  asks.
- Require a pattern note (Pattern, Where, Why, Rejected alternative) for every
  non-trivial design decision.
- Enforce strict file scopes, command allowlists, and web-access rules per
  specialist (no web search for any role; no web fetch for `test-engineer` and
  `android-tester`). If a task requires touching files or running commands
  outside a specialist's scope, route that part to the matching specialist or
  ask the user.
- In the orchestrator role, limit shell commands to read-only inspection and
  verification (`git status/diff/log/show/branch/tag/remote -v/ls-files/rev-parse`,
  `ls`, `tree`, `wc`, `head`, `tail`, `stat`, `file`, `rg`, `find`,
  `cargo test`, `cargo build`, `cargo check`, `gh pr/issue list|view`) unless
  the user explicitly asks otherwise.
- Never bypass ADB authorization, OS security checks, or sandboxes. Report
  hardware or permission blockers explicitly.
- Keep code, tests, and repository docs in English; explain summaries and
  decisions to the maintainer in Russian when conversing in Russian.
