---
name: bleconnect-review
description: >-
  Runs a strict read-only BLEConnect architecture, protocol, security, test,
  and pattern-note review using the code-reviewer subagent. Use when the user
  asks for a code review of uncommitted changes, a branch, a PR, or specific
  BLEConnect modules.
---

# BLEConnect Read-Only Code Review

Run a focused, read-only review aligned with `AGENTS.md`, `docs/spec.md`, and
`docs/architecture.md`.

## Steps

1. **Collect review context** (as the parent agent, since `code-reviewer` has
   no write/shell tools):
   - Run `git status -sb` and `git diff --stat` (or `git diff main...HEAD --stat`
     when reviewing a branch).
   - Run `uv run pytest -q` to capture current Python test status (and note if
     Android files changed so `./gradlew :app:testDebugUnitTest` status is
     checked or marked unrun).
2. **Define `code-reviewer`**:
   - Read [code-reviewer.md](../bleconnect-team/references/code-reviewer.md).
   - Call `define_subagent` with `Name: "code-reviewer"`,
     `EnableWriteTools: false`, `EnableMCPTools: false`,
     `EnableSubagentTools: false`, and the system prompt from that file.
3. **Invoke `code-reviewer`**:
   - Call `invoke_subagent` with `TypeName: "code-reviewer"`,
     `Role: "BLEConnect Code Reviewer"`, `Workspace: "inherit"`, and a prompt
     listing the exact changed/new file paths, `git diff --stat` summary, and
     test results.
4. **Present the report**:
   - Surface blocking findings (`file:line`), non-blocking improvements,
     missing/weak pattern notes, and verification gaps clearly to the user.
   - Do not modify files unless the user explicitly asks to fix the findings.
