# Roadmap

Planned work after 1.2.0, ordered by value to the phone-only workflow. Each item names the gap it closes and how to tell it is done. Nothing here is implemented yet.

## 1. Close gaps in the core workflow

| Item | Gap today | Done when |
|---|---|---|
| Push and pull from Changes | `workspace.py` supports `push`, but the Changes **Remote** button only shows a message. | Remote shows ahead/behind counts and offers Push and Pull (ff-only), with the destination shown before pushing. |
| Pull requests | Publishing creates a repo, but there is no PR flow. | From a branch, create a PR with `gh pr create`, then see its status and checks. |
| Stage hunks, not just files | Changes stages whole files only. | Tap a hunk in the diff to stage or unstage it. |
| Concurrent commands | One command runs at a time, so a long command blocks Git actions, syncs and file listing. | Independent jobs (Git status, file listing, chat sync) run alongside a long command, each with its own spinner. |
| Run history | Run keeps only the last output. | The last 20 commands per project, with exit codes, can be re-run with one tap. |

## 2. Agent chat

- **Reply notifications.** A long agent reply should notify when it finishes, opening the conversation when tapped.
- **Reuse the open chat CLI for catalogs.** With a global cache, the only remaining wait is the first load for a newly installed CLI (about 26 s for omp, 34 s for OpenCode). A `models` request through the resident chat worker would remove that while a chat is open.
- **Persistent OpenCode server.** OpenCode spends about 35 s starting its server for every catalog load and new chat. Sharing one background `opencode service` between chat and catalogs would remove most of that.
- **Codex and Claude Code on this phone.** Both are supported but not installed here. Their install, sign-in, catalog and chat need to be exercised on the device.
- **Antigravity reasoning levels.** If `agy` adds a machine-readable model listing with capabilities, load reasoning levels with the catalog like the other CLIs.

## 3. Local development

- **Find every listening port.** Run currently checks common dev ports. Reading listening sockets from inside Debian, if Android allows it, would show any server.
- **Dev server logs.** Show the latest output of a running `dev` terminal inside Run, without opening the terminal.
- **Test result summaries.** Parse common test output, including `pnpm test`, `pytest` and `go test`, into pass/fail counts with links to failing files.
- **More script sources.** Add `pyproject.toml` scripts, `justfile` recipes and `Taskfile.yml`.

## 4. Native Android integration

These were evaluated on the POCO F6 (Android 16) and are supported there. None has been started.

| Feature | Value |
|---|---|
| Documents provider | Debian's `/root` appears in the Files app and in every app's file picker, so files can move both ways. |
| Share to Workbench | Share a file from any app into a project or the chat. |
| Live Update notifications | Show agent replies and long jobs as an Android 16 progress chip. |
| Direct reply | Answer the agent from its completion notification. |
| App shortcuts and Quick Settings tile | Open recent projects, Terminal or an SSH host from the launcher or Quick Settings. |
| Predictive back | Use Android's native back-gesture preview. |
| Biometric lock | Require fingerprint or face before starting the SSH server or opening credential terminals. |

Not possible on this device: Android's built-in Linux VM (no hypervisor), and on-device Gemini Nano (no AICore).

## 5. Reliability and testing

- **Screen-off and process death.** Verify long jobs and terminals through screen-off, Doze and Android killing the app. Report anything lost instead of silently restarting it.
- **UI tests.** The Python suite covers the runtime helpers, but the Compose UI has no automated tests. Add instrumented tests for project open, chat send, file import and the model picker.
- **Crash reporting.** Write uncaught exceptions to the private app log with a one-tap "copy diagnostics" in Tools. This would have made the project-open crash visible immediately.

## 6. Distribution

- **Public release blocker.** History was reset, but GitHub still serves the old commit by its SHA. Before making the repository public, ask GitHub Support to purge it, or publish from a fresh repository.
- **CI builds.** Build and sign release APKs in GitHub Actions with a protected signing secret. Attach source bundles automatically.
- **Update check.** Tell the user when a newer GitHub release exists, and link to it.

## Known issues

- One saved project has a malformed path (`/root/GitHub/\/root\/GitHub\/test`). Find where it was saved and repair or drop invalid entries.
- The first catalog for a newly installed CLI still takes as long as that CLI's startup.
