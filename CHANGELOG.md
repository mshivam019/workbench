# Changelog

## 1.3.1 — 2026-12-12

- Powder Blue replaces mint in both themes. New and Send use the same pale blue fill in light and dark mode. Links and selected tabs use deeper blue on light backgrounds for contrast.
- The launcher icon and shortcuts keep their blue accent instead of following the wallpaper. The terminal cursor now matches the app.

## 1.3.0

- Tap Review under a reply to see the changes captured during that turn. Step through individual files without staging anything or mixing in later edits.
- Undo keeps later edits to files with names like `[id].tsx` and preserves ignored files recreated after deletion. It no longer marks unrelated replies as undone. Partial restores show how many files were kept.
- Workbench has matching light and dark themes, labeled project tabs, a shorter Home project list and a Workspace tools sheet. Chat has a full-width message field, editable starter prompts and Copy reply. Files offers a parent-folder button. Run keeps Output, History and Servers visible together.
- Chat tables now scroll sideways. Wrapped cells have room to grow while the reply streams.
- Chat checks attachments before sending. Extract and review text from PDFs and scans on your phone. For screenshots in Antigravity, extract text or switch CLI to send the picture.
- Chat has one toolbar for the terminal, history and new conversations. The composer shrinks when the keyboard opens. Failed replies show a short explanation with expandable details instead of a second command banner.
- Fix: OpenCode models with reasoning levels failed on "CLI default" with "did not select the exact requested model and variant". OpenCode reports its own default as variant `default`, which now counts as a match.
- Approval notification: when the app is in the background, an agent's approval request posts a notification with Deny, Always and Allow. Allow and Always require the phone to be unlocked. The lock screen shows only "An agent is waiting for approval".
- Tool log: each reply lists the tools it used (for example `shell  ls -a`) under a collapsed "N tool calls" row. OpenCode now reports real tool names and Claude Code reports its tool calls; the in-progress status shows the command. The live notification still shows only the tool name, never the command.
- Failed replies offer "Edit and resend", which restores the prompt and attachments without overwriting another draft or sending anything.
- The composer says why Send is unavailable ("Syncing conversation…", "Reply in progress…", "Choose a model below").
- Result banners (for example "Reverted 1 file…") clear after 10 seconds instead of staying on every screen.
- Packages hides Debian packages that other installed packages depend on (such as `node-*` pulled in by npm), with a chip to show them. Filtering still searches everything.
- Chat approval prompts: when Codex, Claude Code or OpenCode asks to run a command, edit files or get extra permissions, the reply shows the command or diff with Deny, Always and Allow. Previously Workbench declined every request and the turn failed. Declining is a normal outcome and does not fail the turn. The live notification says when a reply is waiting for approval.
- Allow all mode, per project, from the shield button under the composer. Agents then run without asking; Codex runs with approval policy `never` and no sandbox. omp and Antigravity do not ask for approvals in either mode.
- Undo a turn from the reply. Workbench keeps the newest 80 working-tree snapshots without changing the index, branches or HEAD.
- In-app browser. Run's listening ports and a new Browser chip open pages inside Workbench, with back, forward, reload and the page's console. Console errors can be added to the project's chat draft. Chat links offer Open here or Other app. Plain HTTP is allowed only to `localhost`, `127.0.0.1` and `::1`.
- Packages (Home and Commands). Installed lists the Debian packages you or Workbench added, npm and Bun globals and pipx Python apps, with a filter. Search covers Debian (`apt-cache search`), npm (registry search) and Python (exact PyPI name). Install and Remove run `apt-get`, `npm -g`, `bun remove -g` or `pipx` in a terminal so output stays visible; apt lists refresh first when older than a day, and pipx installs from Debian on first use. Packages Workbench depends on (Git, Python, OpenSSH, omp, OpenCode and the base system) show as Required and cannot be removed.
- Storage (Home and Commands). Shows free space, the Debian home's size, package caches (Debian, npm, Bun, pnpm, pip, `~/.cache` entries) and per-project dependency and build folders (`node_modules`, `dist`, `build`, `target`, `.venv` and similar) with sizes, plus each project's undo checkpoints. Selected items are cleaned in one step and the screen reports the space freed. Cleanup accepts only items from the latest scan and never follows symlinks.
- Changes shows the branch's upstream with ahead/behind counts from local refs (Refresh never fetches) and offers Fetch, Pull (fast-forward only) and Push. Push confirms the remote, its URL with credentials hidden, and the target branch, and sets the upstream when missing.
- On a non-default branch with a remote, Changes checks the branch's pull request and its checks through GitHub CLI and creates one against the default branch once the branch is pushed.
- Stage or unstage single hunks from a file's diff. Stale diffs are refused without touching the index; new, renamed and mode-changed files are staged whole.
- Run commands use their own lane, so Git, Files and chat sync keep working while a long command runs. Run keeps the last 20 commands per project with exit codes, lists scripts from `package.json`, `pyproject.toml`, `justfile`, `Taskfile.yml` and `Makefile`, summarizes test output with links to failing files, and shows running dev servers with live logs, detected ports, Open terminal and Stop.
- Chat replies notify when they finish in the background, with direct reply from the notification and a live progress notification while the reply runs.
- An open chat answers model-catalog refreshes from its already-running CLI instead of starting a new one.
- Android integration: a Files-app root for `/root/GitHub` (projects only), Share to Workbench (save to a project or attach to chat), launcher shortcuts for recent projects and Terminal, a Debian shell Quick Settings tile, predictive back, the system photo picker for chat attachments, and a fingerprint/PIN check before starting the SSH server, setting the root password or opening sign-in terminals.
- Tools → Diagnostics copies the recent app log, including the last crash's stack trace without message text.
- Drop malformed saved project paths at launch and refuse to save them again.

## 1.2.0 — 2026-10-31

- Import files from phone storage into any Debian folder from Files or Debian files. Copies never overwrite existing files or follow links outside Debian.
- Home's terminal button opens the Debian shell directly, offering a menu only when SSH hosts are saved. Home → Sessions shows a live count and lists active terminals and chat CLIs first, then Debian shell and SSH launchers.
- Fix a crash when opening a project whose saved Terminal view could not be restored; it now falls back to native chat.
- Tools shows one row per tool with a single action (Install, Sign in or Start). Remove status-check, diagnostics and distribution-detail buttons.
- Use one wavy circular spinner for all loading, shown on the page or modal that is loading: the model picker while a catalog loads or waits, and Changes, Files and Run in their own headers. Only Home keeps a spinner on its refresh action. Remove flat and linear progress bars.
- Load the picker's model catalog before syncing chat history, so switching CLIs no longer waits 20–40 s per sync before models appear. Refresh stays available and queues a reload.
- Refresh the Files list as soon as an import finishes.
- Keep one global model catalog per CLI and refresh all installed CLIs in the background at app launch when missing or older than 12 hours, so the picker shows models immediately in every project. Catalog and reasoning loads run outside the command queue. Antigravity reasoning levels load only for the selected model, cutting its catalog from about 90 s to about 10 s. Model and reasoning choices stay available during unrelated background jobs.
- Run shows project scripts (`package.json`, `Makefile`) as one-tap commands, starts dev servers in their own terminal, and finds running dev servers on common ports to open in the browser.
- Replace per-screen SharedPreferences listener and JSON parsing boilerplate with shared helpers.
- Shorten helper text across Home, Files, Chat, SSH, Tools and dialogs. The terminal header shows only its title, Copy and End, with status only while connecting or ending.

## 1.1.1 — 2026-10-30

- Fix the recipient-side Sora rebuild recipe by aligning Android plugin and SDK versions across the app and included library projects. A changed editor string was verified in the rebuilt APK.
- Support a recipient-modified talloc source directory without bypassing pinned default-input checks. Verify the modified function in the relinked PRoot executable, then run that executable with its loader on physical Android.
- Rebuild production PRoot with deterministic compiler path mappings so it does not embed the builder's home directory. Normalize newly assembled source archive ownership.
- Supply refreshed corresponding-source materials, relink evidence and source-distribution guidance while retaining third-party notices and recipient rights.

## 1.1.0 — 2026-10-30

- Add Home cloning from the phone's GitHub account, including private, collaborator and organization repositories, with paginated discovery and exclusive destination creation.
- Replace typed model IDs with CLI-first selection and each tool's native model catalog. Keep omp, OpenCode, Codex, Claude Code and Google conversations separate.
- Stream chat events during execution, preserve partial responses and render native Markdown without duplicating final snapshots.
- Add Native chat / Terminal switching inside Chat, sharing the existing libghostty terminal controls and guarding concurrent conversation writers.
- Supply the selected occ token through supported process-local credential interfaces and distinguish configured credentials from verified live access.
- Wait for OpenCode's private server plugin readiness before account and chat commands without resetting plugins or accounts.
- Add consented installation and browser sign-in for Google's official Antigravity CLI, with native model discovery and chat streaming.
- Keep terminal sessions active until their PTY child exits and is reaped, and expose completion callbacks for Native chat handoff and Home's session manager.
- Remove terminal status-string work from each redraw and keep blocking PTY writes off the lifecycle lock used by the UI and reader.
- Compact the chat composer into one rounded container with inline attachment and Send controls, a growing message field, and a separate compact model row. Remove the nested input outline and move reasoning settings into the model picker.
- Keep opening and dismissing the model picker read-only; refresh catalogs only when needed or explicitly requested.
- Add New chat, Resume and local `/resume` session selection for the current CLI and workspace.
- Add persistent native CLI workers, reviewable attachments, Home session controls and app-private job journals that record interruptions without replaying commands.
- Add Git branch/checkout/pull shortcuts, ripgrep tooling status, portrait locking and bundled terminal symbol fallback.
- Rebuild the Ghostty binding, PRoot/loader and BusyBox from recorded sources and add Apache-2.0 licensing for Workbench-owned code while retaining third-party licenses.

Verification: the Python suite passed 93 tests. Direct phone checks covered the updated composer, existing Markdown conversation and cached model picker opening/dismissal without new jobs. The device owner also reported testing and accepting all remaining functional checklist items. That owner-reported acceptance is separate from automated coverage. Modified-Sora relinking has not been exercised.

## 1.0.0 — 2026-10-29

- Publish the first stable ARM64 APK as a non-debuggable release build. Rotate the development signing certificate to the owner's release certificate through an Android signing lineage.
- Replace the Java widget workspace screens with Kotlin, Jetpack Compose and Material 3 Expressive.
- Start at Home instead of reopening the last repository. Show recent projects, explicit continuation, create/open actions and fuzzy project search. Cold-launch verification confirmed that Home starts no runtime command.
- Use a floating, rounded, icon-only navigation dock. Accessibility labels remain available; the dock hides while the keyboard is visible.
- Keep the model picker separate from the chat composer and remove the redundant connection-status footer.
- Embed the selected libghostty renderer and input components authored by Safzan Pirani. The direct app-owned PTY passed interactive stdin/stdout, working-directory, reattachment and keyboard-resize checks on the connected phone.
- Correct Python string transport for repository paths and SSH public keys. Parse OpenSSH configuration field names without assuming lowercase output.
- Add private JSON-lines lifecycle diagnostics at `files/logs/workbench.jsonl`, with one rotated backup and a 512 KiB limit per file. Do not record commands, prompts, terminal contents or credentials.
- Replace the Termux command bridge and loopback SSH with a private Debian runtime, foreground command service and direct JNI PTY. Remove the old bridge permission, package query, callback receiver and SSH bootstrap.
- Add in-app runtime provisioning with download consent, visible progress, separate project preferences and recovery for interrupted Debian package configuration. Existing Termux data is preserved.
- Bind Workbench's own sandbox and Android path alias for PRoot's absolute emulated-hard-link targets. Corrected provisioning completed with exit 0; a phone check verified hard-link contents and timestamps under Workbench's Android UID 10620.
- End direct terminal sessions through PRoot's `SIGQUIT` handler. PRoot ignores HUP and TERM; the corrected path reaps child processes and releases the foreground service.
- Open a direct `/root` terminal from Home without creating or selecting a repository.
- Add a cross-icon action to clear Run's command field and persist the empty draft.
- Remove the healthy Runtime card from Home; retain failure details.
- Replace the Android Tailscale shortcut with explicit Debian userspace-daemon installation, Start/Stop controls, browser authorization from a private terminal and direct socket status. Keep a separate persistent node identity, loopback-only SOCKS5/HTTP proxy and two private 512 KiB daemon logs. Use a short socket path that works across PRoot processes.
- Add native runtime file browsing, Home's folder picker, exclusive folder/file creation and direct native editing without requiring a project.
- Add project Files → New file, preference-backed editor drafts, revision-safe save acknowledgments and descriptor-anchored UTF-8 reads and saves.
- Replace CodeView with Sora 0.23.6 and TextMate syntax highlighting. Add Markwon 4.6.2 Markdown Edit/Preview for the current unsaved draft, without remote image loading. Preserve fullscreen document editing, drafts, selection and editor history across preview toggles. User acceptance covered the editor and Markdown preview.
- Connect native JS/TS editing to the shared phone-local language server over stdio for incremental draft synchronization, diagnostics, completion and cross-file definitions. Close the editor-owned process group when the document session ends.
- Show one continuously scrolling unified Git diff with red removed lines, green added lines, old/new line numbers and wrapped long lines. Preserve rename context and unstage unborn-repository additions without losing newer working content.
- Remove duplicate Back arrows from Git diff and project-file rows. Root file-browser and folder-picker Back now ascend one directory and exit from filesystem root; explicit Close/Cancel still exits directly. Make action sheets keyboard-scrollable and their rows transparent against the shared sheet surface. Keep the navigation dock unchanged.
- Add terminal keyboard toggling, four arrow controls and separate command terminals for authentication and SSH.
- Add optional tool installation and direct selected-tool checks without catalog-wide CLI probes. Preview Git author settings from the phone's GitHub profile before explicit user confirmation.
- Add guided outgoing SSH and an explicitly started, key-only loopback server with per-install keys, host-key-pinned readiness and foreground-owner shutdown. Keep network exposure and Debian password login separately opt-in.
- Isolate selected-Claude chat authentication from inherited API keys and endpoint overrides without replacing account credentials.
- Share TypeScript 6.0.3 and typescript-language-server 5.0.1 through one pinned toolchain. PC and phone LSP checks and all eleven Bun scenarios passed; the approved Bun canary remains isolated from agent runtimes.

Visual evidence is stored beside the checkout: `workbench-home.png`, `workbench-icon-dock.png` and `workbench-keyboard-layout.png`. Runtime debugging uses SSH, shell state and logs rather than screenshots.
