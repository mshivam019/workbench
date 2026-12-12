# Workbench

Run coding agents, edit files and review Git changes on an Android phone. Workbench runs the terminal and development tools in its own Debian environment. **Your PC can be off.** Cloud models still need internet access and your own provider account.

[Download for Android](https://github.com/mshivam019/workbench/releases/latest) · [What changed](CHANGELOG.md) · [Build from source](#build) · [Licenses](PUBLIC-RELEASE.md)

![Workbench on Android: project picker, a chat reply and the diff for that reply](.github/readme/workbench.webp)

## Get started

1. On an **ARM64 phone running Android 11 or newer**, download the `arm64-v8a.apk` from Releases. If you're upgrading, install over the existing app. Uninstalling deletes the local workspace.
2. Open Workbench and approve the Debian download. Allow about 100 MB of downloads and 500 MB of storage for the base environment, plus space for tools and projects.
3. Create a project or clone one from GitHub. In **Workspace tools → Tools & accounts**, install your preferred CLI and sign in. Provider rates and usage limits apply.
4. In **Chat**, pick a model and ask it to explain the project. After an edit, tap **Review** below the reply to see the patch. Use **Changes** to stage and commit what you want to keep.

Work in trusted repositories. **Ask** shows approval requests from supported CLIs. It cannot make a CLI that never asks for permission stop before it runs a command. See [approval behavior](#approvals-and-allow-all).

## Interaction model

- The bottom bar labels Chat, Files, Changes and Run. It hides while typing. Home shows the most recent project once, with the other projects below. Open Workspace tools for Debian files, accounts, SSH, packages and storage.
- Project selection combines recent projects with phone-local zoxide history. Short ordered-subsequence queries match project names and paths.
- Files supports folder browsing, fzf-backed fuzzy quick open and native portrait editing with line numbers, text-size controls and wrapping. New file creates in the displayed folder without overwriting an existing path. Import from phone copies files chosen in Android's picker into the displayed folder, so agents can read them; a name collision gets a ` (n)` suffix instead of overwriting. Drafts persist outside Android's saved-state Bundle; save acknowledgments advance their revision without replacing newer edits.
- Changes separates staged and unstaged files. Tap a file for one continuously scrolling unified diff, with red removed lines, green added lines, old/new line numbers and wrapped long lines. Rename context is retained. Visible actions stage or unstage selected files; commits include only the index.
- Changes also offers branch switching/creation, detached commit or tag checkout, and fast-forward-only pull. These operations reject dirty working trees; they never stash, discard changes, rebase or force a branch update.
- New projects initialize local Git without a remote or GitHub login. Publishing is separate, private by default, and requires an explicit review and confirmation before creating a GitHub repository and pushing committed history.
- Home → Clone lists repositories accessible to the phone's signed-in `gh` account, including private, collaborator and organization repositories. Search filters loaded pages; Load more retrieves the next page. Cloning creates a new folder under `/root/GitHub` and opens it as a project. Existing destinations are never overwritten.
- The command sheet searches uncommon actions. Project terminals start in the selected repository. Run shows the project's `package.json` scripts (run with the package manager its lockfile implies) and `Makefile` targets as one-tap commands; `dev`, `start`, `serve`, `preview` and `watch` scripts open in their own terminal so they keep running. Run also scans common dev-server ports on loopback and opens a found server in Workbench's browser. A cross-icon action clears the command draft.
- The in-app browser opens from Run's listening ports, the Browser chip or a chat link's Open here. It has an address bar, back, forward, reload and the page's console. Console errors can be added to the project's chat draft. Only `http` and `https` load, and cleartext HTTP is permitted only to `localhost`, `127.0.0.1` and `::1`.
- Packages lists what is installed in the runtime and searches Debian, npm and PyPI. Installed shows Debian packages marked as manually installed (minus required, important and library packages), npm and Bun globals and pipx apps. Install and Remove open a terminal running `assets/packages.py terminal`, which validates the name and runs `apt-get install --no-install-recommends`, `apt-get remove`, `npm -g`, `bun remove -g` or `pipx`. Python apps use pipx, installed from Debian on first use; PyPI has no search API, so Python search looks up the exact project name. Runtime and Tools packages are protected from removal.
- Storage (`assets/storage.py`) measures package caches, `~/.cache` entries, rebuildable folders in each project (up to four levels deep, skipping `.git` and symlinks) and undo checkpoints. Cleaning re-derives every target from a fresh listing, so a request cannot name an arbitrary path. Removing checkpoints deletes the refs and runs `git prune --expire=now`; Undo then reports that the checkpoint was removed.
- Home's terminal button opens a Debian shell at `/root`; with saved SSH hosts it first offers Debian shell or a host. Home → Sessions (with a live count) lists every open libghostty terminal and resident native chat CLI first, then can start a Debian shell or SSH session. Tap one to reopen it, or close a single session without stopping the others.
- Home omits the non-actionable healthy runtime card. Runtime failures retain a details action.
- Debian files browses the private Debian filesystem without a project. New folder, New file and Import from phone act in the displayed directory; newly created files open in the native editor. Imports never follow a Debian symbolic link out of the private filesystem. Home Open uses the same browser as a folder picker, with New folder and a separate confirmation for Git initialization.
- Loading uses one wavy circular spinner, shown where the loading happens: centered while a page or modal has nothing to show yet, or beside the control that is waiting. There are no linear progress bars, so content does not shift.
- Tools lists each optional tool with one action: Install, Sign in (dedicated login terminal) or Start. Git identity setup previews the signed-in phone GitHub profile and no-reply address before the user confirms.
- The terminal has a keyboard visibility toggle and four arrow keys. Project Back respects nested folders, diff views and unsaved-editor confirmation. Shared action sheets scroll above the keyboard.
- Sora provides native syntax-highlighted editing. Markdown Edit/Preview renders the current draft without saving it. JS/TS documents connect to the shared phone-local language server for completion and type diagnostics; Editor options → Definition navigates to a symbol's definition and retains the source draft.
- Workbench activities stay in portrait. Chat shows the branch and CLI below the project name. Tap the model to change reasoning or provider, or open More actions to move a conversation to the terminal. The shield controls approvals. Starter prompts fill the draft without sending. Copy reply copies the original Markdown. The conversation list owns vertical scrolling, including drags that start over rendered Markdown.

The navigation borrows established conventions from lazygit, VS Code and Neovim. It does not require desktop keyboard shortcuts, hovering, or modal editing.

## Agent chat

Choose an installed CLI, then a model from its own catalog. Workbench supports omp, OpenCode, Codex CLI, Claude Code and Google's Antigravity CLI. Tools handles optional installation and sign-in. Workbench keeps one catalog per CLI, shared by every project, and refreshes each installed CLI's catalog in the background when the app starts if it is missing or older than 12 hours (about 30 s on the test phone, without blocking other actions). The picker therefore shows models immediately; its Refresh icon reloads installed tools and the selected catalog. Catalog loads run outside the command queue, so they never wait for a chat sync or block opening projects and running commands. Catalogs are read from `/root`, so project-local CLI configuration does not change the list. A failed refresh keeps the cached list and reports the failure. Reasoning choices come from the selected CLI/model's capabilities; Antigravity reports them only per model, so they load after a model is selected. Catalog entries and configured credentials do not prove subscription entitlement or live model access.

Native chat receives incremental text while the CLI runs and renders assistant Markdown with Markwon. Swipe wide tables sideways. Nested tables and tables over 512 cells use wrapped text rows. Final snapshots replace streamed text rather than append a second copy. Scrolling away from the bottom pauses automatic following. Earlier plaintext history remains available read-only.

Native and Terminal views share the selected CLI conversation. Switching to Terminal closes the native worker before the PTY takes ownership. Returning to Native offers Wait or Stop and switch when terminal activity is unknown, then waits for the PTY to exit and imports the native transcript. It does not require a separate manual End session action. Unsupported or mismatched conversation identities produce an error rather than a separate terminal-only conversation.

Native chat keeps the CLI process open between messages. omp uses its RPC process; OpenCode keeps an authenticated loopback server; Codex uses app-server; Claude and Antigravity keep their structured streams open. Explicit model or reasoning changes can require reopening a process while preserving its conversation. Failed prompts are never automatically replayed.

### Approvals and Allow all

Each project has a permission mode, shown by the shield button under the composer. In **Ask** mode, a tool request from Codex (command, file change or extra permissions), Claude Code (`--permission-prompt-tool stdio`) or OpenCode (`permission.asked`) appears in the reply as a card with the command, path or diff and Deny, Always and Allow. The worker waits for the answer; closing the session denies it. Declining is a normal outcome, so the turn continues and does not fail. **Always** maps to Codex `acceptForSession`, Claude's suggested permission rules and OpenCode's saved `always` reply. In **Allow all** mode every request is granted without a card; Codex turns also use approval policy `never` and `dangerFullAccess`. omp and Antigravity do not send approval requests. The mode applies from the next message.

### Review and undo a turn

Tap **Review** below a reply to compare the Git working tree at the start and end of the turn. Use the arrows to move between files. This read-only view includes any concurrent edits made during the turn, but excludes later edits. Binary files and files larger than 1 MiB have no text preview. Long patches show the first 96 KiB or 2,000 lines, whichever comes first.

**Undo** asks for confirmation. It restores files that still match the end of the turn and keeps later edits. Commits and staged changes stay intact. Use **Changes** to see the current working tree.

The newest 80 snapshots live under `refs/workbench/checkpoints/`. Snapshots include tracked files and non-ignored untracked files. Keep private local files out of Git before starting chat. Storage cleanup removes checkpoint refs. Projects outside Git have no snapshots.

### Document privacy

For scans and screenshots, Google's bundled ML Kit recognizer reads Latin text on the device. Google receives usage and performance metrics, not the image or recognized text. See [ML Kit terms and privacy](https://developers.google.com/ml-kit/terms). Review the text before replacing the attachment. When you send a message, your CLI and its provider can receive the prompt and attached content.

New chat starts a separate native conversation in the same workspace. Resume, including a literal `/resume` entered in the composer, opens the selected CLI's workspace-scoped history. Listing sessions does not change the active conversation. Switching preserves the draft and model settings. Workbench keeps up to 20 private local history snapshots within 8 MiB for attachment receipts; the CLI's original session history is not deleted when those local snapshots age out.

The attachment icon imports private copies from Android's document picker. Limits are eight files, 20 MiB per file and 40 MiB per message. Supported images use the selected CLI's native image input; text files provide explicit private paths. Workbench's Antigravity stream accepts text only. For a screenshot, choose **Switch CLI** to send the image with another engine, or **Extract text** to read it locally. For PDFs, choose **Extract text**. Check the preview, then tap **Use text** to replace just that draft attachment with a text file. Nothing sends until you tap Send. **Edit and resend** restores failed prompts and attachments into an empty draft.

PDF extraction supports up to 25 pages and 128,000 characters. Android 15 and newer read embedded text first. Scanned pages, earlier Android versions and images use the bundled [ML Kit Latin-script recognizer](https://developers.google.com/ml-kit/vision/text-recognition/v2/android). Text recognition runs on the phone and may miss formatting or misread words. Check the names, numbers and page order before sending. Committed native message IDs preserve attachment previews across conversation handoff and resume.

OpenCode uses its own console/Zen account and enabled models; Go is not required. Workbench waits for private, authenticated loopback-server plugin readiness before opening the CLI. It preserves plugins, accounts and sessions rather than disabling extensions to hide startup errors.

An existing selected `occ` token can supply omp's Anthropic provider and Claude Code through their supported process-local credential interfaces. Tools distinguishes a configured token from verified account access. It does not replace stored accounts or treat missing usage metadata as a missing token.

For consumer Google AI Pro/Ultra benefits, including eligible Jio plans, use the official Antigravity CLI behind native chat. Installation requires a separate download and Google browser sign-in. Gemini API credentials have separate quotas and billing; the consumer subscription does not become an API key. See [Google's CLI transition guidance](https://developers.googleblog.com/an-important-update-transitioning-gemini-cli-to-antigravity-cli/).

## Private runtime

Workbench 0.3 replaces the external Termux command bridge with an app-owned Debian environment. `RuntimeService` owns provisioning and command execution in a foreground service. libghostty connects to a direct JNI PTY. Neither path uses Termux's `RUN_COMMAND` service or an SSH connection.

First launch asks before downloading Debian ARM64 and installing Git, Python, certificates, curl and OpenSSH. Allow roughly 100 MB of downloads and 500 MB of storage. The runtime lives under `files/runtime/`; repositories live in its `/root/GitHub`. SSH host keys are generated locally. The SSH server is not started during provisioning.

The app keeps project state in `workbench-owned` preferences. It does not silently import credentials, skills or repositories. Optional tools require explicit installation consent and individual account sign-in; the APK contains no personal account configuration. An authorized migration must retain a protected source backup and verify portable files and account access before removing the source app.

### Background execution

The foreground service holds a partial CPU wake lock for active commands and PTYs. An idle native chat worker keeps its service resident without holding that CPU lock. Tools → Background jobs reports battery optimization and notification state and opens Android's settings only when requested. The app does not keep the display lit to simulate background survival.

Each command keeps an atomic private journal under `no_backup/jobs/`, with up to 1 MiB each for stdout and stderr and explicit truncation flags. Workbench retains up to 24 jobs for seven days. After Android replaces the process, unfinished jobs show an interrupted state with unknown exit status and any captured output. They are never replayed automatically. Screen-off operation still depends on Android and manufacturer restrictions; force-stop and process eviction can terminate jobs. The optional SSH server retains its separate explicit start/stop policy.

### Optional SSH

SSH is independent of the local terminal and command service. Connect out guides key generation, destination setup and host-key verification. Turning managed outgoing SSH off blocks new managed connections without deleting keys or acting as a firewall.

Accept in starts a separate foreground-owned SSH server only after an explicit action. It binds `127.0.0.1` and requires public keys by default. Network exposure and password login require separate opt-ins. Each installation generates its own host keys. Compare the shown host fingerprint before accepting a connection. Stop closes the listener and its sessions; the server never starts on boot or process recreation.

The optional password terminal runs Debian's `passwd root`, not an Android-root operation. Password input is not captured or stored by the app. Setting a password does not enable network password login. Authorized SSH users can access the runtime's projects and saved credentials.

Tools manages a separate Tailscale node inside Debian using `tailscaled` 1.104.2 in userspace-networking mode. Start and stop its dedicated native terminal explicitly. Open the sign-in terminal and tap its authorization link to sign in through the phone browser. The node has its own private identity; Workbench never imports PC node keys or opens or changes the Android Tailscale app.

Only clients configured for the loopback SOCKS5 or HTTP proxy at `127.0.0.1:1055` use this connection. This is not a transparent Android VPN. Status queries use the private `/run/wb/ts.sock` socket, whose short translated Android pathname permits access across PRoot processes. Identity stays under `/root/.local/share/workbench/tailscale`. `daemon.log` and `daemon.log.1` in that directory are private, bounded to 512 KiB each, and may contain sensitive network metadata; do not publish them unredacted. The daemon does not auto-start, and Android can terminate it under background restrictions.

### Verification status

- An Android activity at target SDK 35 launched the bundled PRoot, shell, `id` and `uname` under its own UID.
- The installed Workbench app downloaded Debian and ran `apt-get` and `dpkg` under Android UID `10620`, separate from Termux's UID `10401`.
- The first package installation failed on `perlthanks.dpkg-new` timestamps. The isolated launch omitted the own-sandbox bindings required by PRoot's absolute emulated-hard-link targets. The corrected build binds only Workbench's sandbox and its Android path alias, creates rootfs-local `.l2s` storage, and repairs interrupted package configuration before installing the base packages.
- The corrected in-app installation completed with exit 0. UI-launched checks confirmed Git 2.47.3, Python execution, Android UID 10620, hard-link contents and timestamps, and failure propagation as `[exit 7]`.
- The direct libghostty PTY confirmed interactive stdin/stdout on `/dev/pts/1`, repository working directory, session reattachment, and resize from 20 to 42 rows as the keyboard closed.
- Explicit terminal shutdown reaped the PTY child and stopped its foreground service. Android's process list contained only the Workbench app afterward, with no Workbench `proot`, `bash` or SSH daemon.
- Local evidence: `.local/owned-runtime-verification.json`. The checks launched commands through the app UI. `run-as` only read results; it did not launch the verified runtime processes.
- The installed Home terminal executed `pwd` as `/root` with no selected project. The Run clear action emptied its persisted command draft.
- User acceptance confirmed the Sora editor, syntax highlighting, Markdown preview, Back navigation and duplicate-Back removal. Native LSP acceptance exercised completion insertion, a cross-file definition jump from an unsaved draft and a TypeScript string-to-number diagnostic.
- PRoot Tailscale authenticated through the phone browser to the same account as the PC. Its private socket reported Running, a ping received a DERP-relayed pong from the PC, and the node identity survived an APK update and explicit daemon stop/restart. Direct peer-to-peer connectivity was not established during that ping.

The device owner reported testing and accepting the functional checklist for v1.1.0, including the chat, terminal and background-job changes. This is device acceptance, not a guarantee against Android force-stop or process eviction. Version 1.1.1 adds exercised Sora/talloc relinking and source-path-normalized native builds. [Source distribution and licensing](PUBLIC-RELEASE.md) describes the matching release materials and recipient rebuild rights. Repository visibility remains an owner decision.

### Runtime sources and licenses

Original Workbench code and documentation use [Apache-2.0](LICENSE), with attribution in [NOTICE](NOTICE). This is not an Apache-2.0 license for every file or every component in the APK. Bundled dependencies, fonts and copied assets retain their own licenses. Root license/notice files are also packaged under `assets/licenses/workbench/` in the APK.

Safzan Pirani authored the selected terminal JNI/view integration and diff parsing adapted here. The repository owner explicitly confirmed Safzan's authorization for public redistribution of the copied code under Apache-2.0 without its original project branding. [The integration notice](assets/licenses/integration-permission-NOTICE.txt) records that attestation and the separate Ghostty MIT attribution. Adapted native source and pinned build provenance are in `native-src/ghostty_jni.c` and `native-src/ghostty-PROVENANCE.txt`. This permission does not cover unrelated upstream code or replace any third-party license.

JetBrains Mono remains under SIL OFL-1.1; Symbols Nerd Font Mono remains under MIT. Their full notices are in `assets/fonts/`. Keep those notices when distributing either font.

PRoot and its loader are rebuilt from [oonid/pr](https://github.com/oonid/pr) revision `d50675bf59d81ca6429dc93077bc82f9313c6521` with pinned talloc source. The retained `libpr-cli.so` and Android PTY source also come from that revision under MIT. PRoot uses GPL-2.0-or-later and statically links LGPL-3.0-or-later talloc; the combined distribution elects GPL-3.0-or-later. BusyBox 1.37.0 is rebuilt from its recorded Alpine configuration and patches with musl, utmps and skalibs sources; BusyBox remains GPL-2.0-only. The native build scripts and provenance are in `native-src/`, and license texts are packaged in `assets/licenses/`. Each release supplies matching app and third-party source archives beside the APK, with exercised modified-library rebuild instructions in [PUBLIC-RELEASE.md](PUBLIC-RELEASE.md).

Android API 29+ blocks execution from writable app storage. PRoot and its loader are packaged in the APK's native library directory, which Android installs with an executable label. The Linux guest uses that loader rather than executing guest binaries directly from app data. See [Android execution restrictions](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission) and the source checkout's `docs/targetsdk35-compatibility.md`.

The native source editor uses the unmodified Maven Central artifacts `io.github.Rosemoe.sora-editor:editor`, `language-textmate` and `editor-lsp`, all pinned to **0.23.6** ([source tag](https://github.com/Rosemoe/sora-editor/tree/0.23.6)). Sora is Copyright (C) 2020–2024 Rosemoe and licensed under LGPL-2.1-or-later. `assets/licenses/sora-LGPL-2.1.txt` contains the license. The release source materials include Sora source; this repository supplies the app source and Gradle build so recipients can replace the dependency and rebuild/relink it. Signing credentials are never distributed.

Markdown preview uses `io.noties.markwon:core`, `ext-tables` and `ext-strikethrough` **4.6.2**, under Apache-2.0 ([source](https://github.com/noties/Markwon/tree/6f8b8e71f57ffd9b25cc02f99a301b4f06550f77)). Its CommonMark core, tables and strikethrough parsers are **0.13.0**, under BSD-2-Clause ([source tag](https://github.com/commonmark/commonmark-java/tree/commonmark-parent-0.13.0)). Their license texts are in `assets/licenses/markwon-Apache-2.0.txt` and `commonmark-BSD-2-Clause.txt`.

The phone LSP bridge also pins `org.eclipse.lsp4j:org.eclipse.lsp4j` **0.24.0**, under EPL-2.0 ([source](https://github.com/eclipse-lsp4j/lsp4j/tree/202c299f0b066e1c6048998bad917bc9fe988cab)); its license and NOTICE are packaged in `assets/licenses/`. Sora's bundled TM4E sources and JDT annotations use EPL-2.0. Its TextMate dependencies include Joni **2.2.6** and JCodings **1.0.63** (MIT), Gson **2.13.1** and SnakeYAML Engine **2.9** (Apache-2.0). Regex copyright notices and JDT's notice are also packaged there. The upstream Sora source tag contains its TM4E source.

TextMate grammar and language-configuration assets are copied unchanged from [VS Code 1.105.1](https://github.com/microsoft/vscode/tree/7d842fb85a0275a4a8e4d7e040d2625abbf7f084), revision `7d842fb85a0275a4a8e4d7e040d2625abbf7f084`. JavaScript/JSX and TypeScript/TSX derive from Microsoft's TypeScript-TmLanguage; JSON/JSONC and Markdown derive from Microsoft's grammar repositories; Python derives from MagicStack/MagicPython; shell derives from Jeff Hykin's better-shell-syntax. Those upstream grammars use MIT. The supporting JavaScript regular-expression grammar uses the permissive TextMate Bundle License. `assets/licenses/textmate-grammars.txt` retains the relevant upstream copyright and license notices, including the Markdown TextMate notice. `assets/textmate/sources.json` records every copied asset's source URL and SHA-256. The dark and light token themes are Workbench code.

## Reuse evaluation

| Project | Finding | Decision |
| --- | --- | --- |
| [Gitling](https://github.com/maneeshacooray/Gitling) | Native Compose/Material 3 Expressive Git UI; staged/unstaged lists, diffs, local repositories; GPLv3 | Inspect source and screenshots for interaction conventions. Do not copy implementation into Workbench without resolving combined distribution licensing. |
| [Sora](https://github.com/Rosemoe/sora-editor) | Native Android editor with touch selection, IME support, undo/redo and TextMate grammars; LGPL-2.1-or-later | Integrated at 0.23.6 for source editing. Preserve the widget and its Content across draft updates and preview toggles. |
| [Markwon](https://github.com/noties/Markwon) | Native Android Markdown rendering; Apache-2.0 | Integrated at 4.6.2 for explicit Edit/Preview mode, without a WebView or network/image plugins. |
| Selected integration by Safzan Pirani | Existing libghostty JNI/view integration and diff parsing | Adapt selected components under the public Apache-2.0 authorization confirmed by the repository owner. Preserve author attribution and Ghostty MIT notices; do not copy unrelated navigation or private host configuration. |
| [fzf](https://github.com/junegunn/fzf), [zoxide](https://github.com/ajeetdsouza/zoxide) | Existing fuzzy file selection and frecency-based directory navigation | Use the actual runtime tools rather than creating a second project-history database. |

The Gitling and selected-integration evaluations used source, documents and screenshots, not runtime tests of those apps. Dependency integration is separate from the installed-phone acceptance checks.

## Build

JDK 17, Android SDK platform 36, build tools 36.0.0, NDK 28.2.13676358 and Gradle 8.13. Set `sdk.dir` in ignored `local.properties`. `./build.sh` compiles `native-src/ptyjni.c`, then builds the debug Compose APK with shared workspace-local Gradle caches. Set `ANDROID_NDK_HOME` to override the NDK path.

`./build.sh release` builds the non-debuggable unsigned `build/outputs/apk/release/Workbench-release-unsigned.apk`. Sign it with your protected keystore using Android's `apksigner`; supply passwords through protected files or stdin, never command arguments or Git. Release APKs use the owner's release certificate and an authenticated signing lineage from the development certificate, preserving existing app data on supported Android versions. Keep that lineage and signing keys for future upgrades. Never uninstall an app merely to resolve a signing mismatch.

Normal APK builds use the bundled terminal library. To rebuild it, set `GHOSTTY_SOURCE` to the pinned Ghostty checkout, `ZIG` to Zig 0.17.0, `ANDROID_NDK_HOME` to NDK 28.2.13676358, and `WORKBENCH_GHOSTTY_ALLOW_FETCH=1`, then run `bash native-src/build-ghostty.sh`. This explicit native build may fetch pinned dependencies. `native-src/build-proot.sh` and `native-src/build-busybox.sh` document the corresponding runtime rebuilds; the release source bundle supplies their covered source inputs and relinking instructions.

`assets/workspace.py` executes Git and file operations through argv arrays and JSON requests. It does not interpolate filenames into shell commands. The foreground runtime service stores bounded command results in app-private preferences and reports exit codes independently of activity recreation.

## Shared JavaScript and TypeScript tooling

Use the same `tooling/toolchain.mjs` entrypoint on Linux PCs and inside Workbench's Debian guest, not native Android or Termux. It requires Node.js 20 or newer and pnpm **12.15.0**, and installs TypeScript **6.0.3** and typescript-language-server **5.0.1** from the frozen lockfile. Node hosts the language server; the agent's Bun runtime is separate.

From this repository's root:

```sh
TOOLING="$(pwd)/tooling"
node "$TOOLING/toolchain.mjs" setup
node "$TOOLING/toolchain.mjs" lsp-config
node "$TOOLING/smoke-lsp.mjs"
```

Install the exact pnpm version separately if needed. `WORKBENCH_PNPM` selects an existing pnpm executable; `WORKBENCH_PNPM_STORE` optionally selects an existing shared store for this invocation. Setup does not change global pnpm, shell or editor configuration.

Merge the command, arguments, filetypes and `initializationOptions` printed by `lsp-config` into your editor's existing LSP settings. The initialization options select the shared TypeScript installation and disable automatic typing downloads. The server command is `node "$TOOLING/toolchain.mjs" lsp --stdio`; stdout carries only LSP messages. The smoke check exercises initialization, TS2322 diagnostics and `toUpperCase` completion in both TypeScript and checked JavaScript, then shuts down the server.

The phone's Shared JS/TS tooling installer calls this same setup, installs a private pnpm bootstrap if the exact version is missing, and creates `/root/.local/share/workbench/tooling/workbench-js`. That launcher accepts the same operations and remembers the private tool selections. For example:

```sh
/root/.local/share/workbench/tooling/workbench-js lsp-config
node /root/.local/share/workbench/tooling/smoke-lsp.mjs
```

For omp, the user profile is `~/.omp/agent/lsp.json` (`/root/.omp/agent/lsp.json` in Workbench). Map `lsp-config`'s `initializationOptions` to omp's `initOptions`, use `fileTypes` for `.js`, `.jsx`, `.mjs`, `.cjs`, `.ts` and `.tsx`, and retain the existing project root markers and unrelated settings. The configured PC and phone profiles select the shared server and disable duplicate `typescript-native`, Biome and ESLint servers. New omp sessions read this profile; if a session has already loaded its LSP configuration, start a new omp process to use changes. Live reload has not been verified.

The phone LSP smoke exited 0, confirming initialization, TS2322 diagnostics and `toUpperCase` completion in both JavaScript and TypeScript, followed by clean shutdown.

### Native Bun checks

Stable Bun 1.4.4 includes `fmt` and `check`, but its native linter is [disabled at compile time](https://github.com/oven-sh/bun/blob/38afee6c84fcf48c0edb2466aa4b27d287a59c30/src/runtime/cli/lint_command.rs). `--no-script` cannot enable it. Workbench's checks therefore require explicit approval to install an isolated prerelease; they do not substitute another linter or report success when lint is unavailable.

The approved pin is **1.4.4-canary.1+da867c60b**, source commit `da867c60bf0bcbf9d6d36994f8ca0efa42075115`. This is a prerelease with different stability guarantees from the agent's stable Bun. The moving upstream release label names a different commit; the embedded revision and checksum-pinned artifacts in [`tooling/toolchain.json`](tooling/toolchain.json) are authoritative. Installation verifies archive size, SHA-256 and the executable's revision. If upstream removes or replaces those artifacts, installation fails rather than following a newer canary.

Only after approving that prerelease:

```sh
node "$TOOLING/toolchain.mjs" install-bun-canary --accept-prerelease
node "$TOOLING/toolchain.mjs" status
node "$TOOLING/smoke-bun.mjs"
```

The installer supports Linux glibc x64 and ARM64. It stores the binary under `~/.local/share/workbench/toolchain/bun/<commit>/linux-<arch>/bun`, or under `WORKBENCH_TOOLCHAIN_HOME` when set. The shared launcher selects it without changing `PATH`, global Bun, agent Bun or personal configuration. Checks disable Bun crash reporting for that process.

Run checks from the target project's directory, keeping `TOOLING` as the absolute path set above:

```sh
node "$TOOLING/toolchain.mjs" lint
node "$TOOLING/toolchain.mjs" check
node "$TOOLING/toolchain.mjs" format-check
node "$TOOLING/toolchain.mjs" format       # Writes formatted files.
node "$TOOLING/toolchain.mjs" verify       # lint, format-check, then check.
```

Individual commands accept native Bun flags and paths. They preserve the project directory and configuration, bypass package scripts with `--no-script`, and propagate native exit codes. `verify` takes no arguments and stops on the first failure. The Bun smoke uses disposable fixtures to check successful lint/type/format checks, real `no-debugger` and TS2322 failures, rejection and repair of unformatted code, formatter idempotence, script bypass and the combined `verify` command.

The native Bun smoke passed all 11 scenarios on Linux x64 (PC) and Debian Linux ARM64 (phone) with the pinned revision above. On the phone, `node /root/.local/share/workbench/tooling/smoke-bun.mjs` exited 0. The deliberately invalid lint, type and formatting fixtures each exited 1; valid fixtures, formatting repair and combined verification exited 0.
