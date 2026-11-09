# Roadmap

Remaining work after the post-1.2.0 batch (see CHANGELOG "Unreleased" for what shipped).

## Agent chat

- **Persistent OpenCode server.** Catalog refreshes reuse an open chat, but a cold catalog load or new chat still starts OpenCode's server (about 35 s). Sharing one background `opencode service` would remove most of that.
- **Codex and Claude Code on this phone.** Supported but not installed here. Install, sign-in, catalog and chat still need a device check; sending a prompt may use paid quota.
- **Antigravity reasoning levels.** If `agy` adds a machine-readable model listing with capabilities, load reasoning levels with the catalog.
- **Fork pull requests.** PR creation passes only the branch name as head; `owner:branch` forks are not handled.
- **Reply extras lost once after opening from a notification.** On the phone, one reply whose approval notification was tapped open (not answered from the app or the notification buttons) finished without its tool log and Undo, although the checkpoint refs were written. Answering from the app or from the notification's Allow button kept both. Cause not found yet.
- **Approval prompts on the phone for Codex and Claude Code.** Their approval paths were exercised against the real CLIs on a PC; on the phone only OpenCode's was exercised, because Codex and Claude Code are not installed there.

## Local development

- **Jump to failing line.** Test-summary links open the failing file but not the line.
- **Per-project env and secrets.** A `.env` editor kept out of Git, passed to Run commands and agents, with values hidden in logs.
- **Per-project toolchain versions.** Read `.nvmrc`, `.python-version` and `packageManager` and offer the matching version (for example through mise).
- **Runtime backup and restore.** Export and import the Debian home (projects, CLI logins, keys) for a reinstall or a new phone.

## Reliability and testing

- **Screen-off and process death.** Verify long jobs and terminals through screen-off, Doze and Android killing the app.
- **UI tests.** Instrumented tests for project open, chat send, file import and the model picker (deferred).

## Distribution

- **Public release blocker.** GitHub still serves the pre-reset commit by its SHA. Ask GitHub Support to purge it, or publish from a fresh repository, before going public.
- **CI builds.** Build and sign release APKs in GitHub Actions with a protected signing secret.
- **Update check.** Tell the user when a newer GitHub release exists.

## Known issues

- The first catalog for a newly installed CLI, with no chat open, still takes as long as that CLI's startup.
- Live Update promotion depends on Android 16 accepting the request from an app targeting SDK 35; otherwise it shows as a normal ongoing notification.
- Projects deleted through the Files app stay listed on Home until removed there.
