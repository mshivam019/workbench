"""Optional tools for the current Debian user.

Managed stdin: {"op":"catalog|status|install-consented", "tool":"codex"}.
Git preview: {"op":"git-identity-propose","tool":"git"}; explicit user confirmation:
{"op":"git-identity-confirm","tool":"git:<preview id>"}. Preview alone never writes Git config.
Managed stdout is exactly one credential-free JSON object; curated progress is stderr.
Interactive entry point (PTY ONLY): tools.py terminal <login|configure|inspect|shell> <tool>.
The exact pnpm bootstrap uses npm's generated .bin launcher. Git identity previews
fingerprint all global config sources/includes; confirmation appends final approved
values after includes and rejects changed configuration before atomic replacement.
Account stores are never rewritten or packaged. The user-selected occ Claude token
is read only for process-local OMP authentication; other accounts are preserved.
"""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import shlex
import secrets
import stat
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
import tailscale as tailscale_runtime
import opencode_runtime
from providers import ProviderError, omp_auth_arguments, omp_environment, selected_occ

HOME = Path.home()
STATE = HOME / ".local/state/workbench"
CACHE = STATE / "tools-status.json"
INSTALL_CACHE_KEY = "_installations"
IDENTITY_PROPOSAL_KEY = "_gitIdentityProposal"
# Existing PATH wins. Include supported per-user distribution locations without
# editing shell startup files or replacing an existing executable.
EXTRA_PATH = [HOME / ".local/bin", HOME / ".bun/bin", HOME / ".opencode/bin", HOME / ".local/share/pnpm"]
os.environ["PATH"] = os.environ.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(map(str, EXTRA_PATH))
ENV = dict(os.environ, LC_ALL="C.UTF-8", NO_COLOR="1", CI="1", AWS_PAGER="", AWS_EC2_METADATA_DISABLED="true", GH_PROMPT_DISABLED="1", GIT_TERMINAL_PROMPT="0", COREPACK_ENABLE_NETWORK="0", COREPACK_ENABLE_DOWNLOAD_PROMPT="0", COREPACK_ENABLE_AUTO_PIN="0")
TOOLING = HOME / ".local/share/workbench/tooling"
TOOLCHAIN_HOME = HOME / ".local/share/workbench/toolchain"
PNPM_BOOTSTRAP = TOOLING / ".bootstrap/pnpm-12.15.0"
SHARED_LAUNCHER = TOOLING / "workbench-js"
SHARED_VERSIONS = {"nodeMinimumMajor": 20, "pnpm": "12.15.0", "typescript": "6.0.3", "typescriptLanguageServer": "5.0.1"}
VERSION = re.compile(r"(?<![A-Za-z0-9])v?(\d{1,4}\.\d{1,4}(?:\.\d{1,4})?(?:[-+][A-Za-z0-9.]{1,50})?)")
CATALOG = [
    {"id": "js-tooling", "name": "Shared JS/TS tooling", "command": "workbench-js", "source": "https://registry.npmjs.org · https://github.com/oven-sh/bun/releases/tag/canary", "distribution": "Node.js ≥20; exact pnpm 12.15.0, TypeScript 6.0.3 and typescript-language-server 5.0.1; isolated checksum-pinned Bun canary", "description": "One shared language server and native Bun lint, format and check commands for all projects. No account required; global and agent Bun stay unchanged.", "download": "Downloads missing Debian Node.js/npm, pinned shared npm packages and a ~68 MB Bun prerelease archive. Existing pnpm is preserved; a private exact-version bootstrap is used when needed. The existing shared pnpm store is reused, not a per-project store."},
    {"id": "omp", "name": "omp", "command": "omp", "source": "https://omp.sh/install", "distribution": "Official Linux ARM64 binary; publisher SHA-256 check", "description": "Provider accounts belong to omp, not the standalone Codex or Claude CLI.", "download": "Large native download; no Bun dependency for this binary distribution."},
    {"id": "opencode", "name": "OpenCode", "command": "opencode", "source": "https://opencode.ai/v2/install", "distribution": "Official OpenCode 2 Linux ARM64 installer", "description": "Existing versions, plugins, sessions and account storage are kept.", "download": "Large native download from the public OpenCode distribution."},
    {"id": "codex", "name": "Codex CLI", "command": "codex", "source": "https://github.com/openai/codex", "distribution": "Official @openai/codex npm package and ARM64 binary", "description": "Separate sign-in. omp's Codex OAuth is not copied or converted.", "download": "Downloads Node.js/npm if missing, plus the Codex native package."},
    {"id": "tailscale", "name": "Tailscale", "command": "tailscale", "runtime": "debian-userspace", "source": "https://pkgs.tailscale.com/stable/", "distribution": "Official Linux ARM64 static 1.104.2 (matches PC); publisher SHA-256 verified", "description": "Runs inside Workbench's Debian runtime as an explicitly started, private userspace daemon. SOCKS5/HTTP proxy only, not an Android or device-wide VPN. This phone signs in as its own node; PC keys are never copied.", "download": "Downloads the official ARM64 archive (under 100 MB) only after confirmation. No systemd, autostart, Android app install, global proxy or automatic login."},
    {"id": "claude", "name": "Claude Code", "command": "claude", "source": "https://claude.ai/install.sh", "distribution": "Official stable native installer; publisher SHA-256 check", "description": "A token used by another wrapper does not prove this CLI is signed in.", "download": "Large native download. Existing Anthropic configuration stays in place."},
    {"id": "google-ai", "name": "Antigravity", "command": "agy", "source": "https://antigravity.google/cli/install.sh", "distribution": "Official Google Linux ARM64 native CLI; publisher SHA-512 verified", "description": "Official consumer Google-account route for a Jio-activated Google AI Pro plan. Native Chat uses this tool when Antigravity is selected. Use the Google account holding the subscription; OMP access is separate and Gemini API keys have separate billing. Consumer Gemini CLI access ended June 18, 2026.", "download": "Currently about 60 MiB compressed, plus extracted binary and temporary storage. Downloads only after agreement. No Google credentials are copied into OMP; existing settings and shell profiles are preserved."},
    {"id": "git", "name": "Git", "command": "git", "package": "git", "source": "https://packages.debian.org/trixie/git", "distribution": "Debian signed package repositories", "description": "Git has no universal account login. Use GitHub CLI or SSH for remote access; commit identity is separate.", "download": "Installs only missing Debian packages. No Git identity changes."},
    {"id": "gh", "name": "GitHub CLI", "command": "gh", "package": "gh", "source": "https://packages.debian.org/trixie/gh", "distribution": "Debian signed package repositories", "description": "Browser/device sign-in for this Debian user; existing hosts are preserved.", "download": "Downloads GitHub CLI and any missing Debian dependencies."},
    {"id": "aws", "name": "AWS CLI", "command": "aws", "package": "awscli", "source": "https://packages.debian.org/trixie/awscli", "distribution": "Debian AWS CLI v2 package (glibc)", "description": "IAM Identity Center sign-in; metadata checks use the active/default profile only.", "download": "Debian CLI and Python dependencies; about 120 MB installed before dependencies."},
    {"id": "bun", "name": "Bun", "command": "bun", "source": "https://bun.sh/install", "distribution": "Official Linux aarch64/glibc installer", "description": "No account required. Shell config is not changed.", "download": "Downloads the public Bun native runtime and unzip if missing."},
    {"id": "pnpm", "name": "pnpm", "command": "pnpm", "source": "https://pnpm.io/installation", "distribution": "Official pnpm@12.15.0 npm package", "description": "Matches this workspace's package-manager pin. Existing pnpm versions are kept.", "download": "Downloads Node.js/npm if missing, then pnpm 12.15.0."},
    {"id": "fzf", "name": "fzf", "command": "fzf", "package": "fzf", "source": "https://packages.debian.org/trixie/fzf", "distribution": "Debian signed package repositories", "description": "Fuzzy finding. Open an enhanced shell to try available key bindings without editing your shell config.", "download": "Small Debian native package and missing dependencies."},
    {"id": "ripgrep", "name": "ripgrep", "command": "rg", "package": "ripgrep", "source": "https://packages.debian.org/trixie/ripgrep", "distribution": "Debian signed package repositories", "description": "Fast local text search with rg. No account or authentication required; Check status reads only the local version.", "download": "Small Debian native package and missing dependencies, limited to 10 MiB download. Uses existing package indexes; never refreshes them automatically."},
    {"id": "zoxide", "name": "zoxide", "command": "zoxide", "package": "zoxide", "source": "https://packages.debian.org/trixie/zoxide", "distribution": "Debian signed package repositories", "description": "Use z in an enhanced shell. Existing navigation history is preserved.", "download": "Small Debian native package and missing dependencies."},
]
BY_ID = {item["id"]: item for item in CATALOG}
PROVIDERS = {"omp-codex": ("openai-codex", "Codex OAuth in omp"), "omp-claude": ("anthropic", "Anthropic in omp · selected occ account"), "omp-go": ("opencode-go", "OpenCode Go in omp"), "omp-gemini": ("google-gemini-cli", "Gemini CLI OAuth in omp · upstream integration"), "omp-antigravity": ("google-antigravity", "Antigravity OAuth in omp · upstream integration")}


class SafeError(Exception):
    pass


def progress(message):
    print(message, file=sys.stderr, flush=True)


def run(args, timeout=35, capture=True, env=None):
    """Never forward subprocess text into managed stdout, stderr or app logs."""
    process = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
                               stderr=subprocess.PIPE if capture else subprocess.DEVNULL,
                               cwd=HOME, env=env or ENV, start_new_session=True)
    try:
        stdout, stderr = process.communicate(timeout=timeout)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.communicate()
        raise SafeError("Command timed out. Existing configuration was not reset; inspect this tool in its dedicated terminal.") from None
    return process.returncode, (stdout or b"").decode("utf-8", "replace"), (stderr or b"").decode("utf-8", "replace")


def executable(tool):
    return shutil.which(BY_ID[tool]["command"])


def installation(tool):
    if tool == "js-tooling":
        return shared_installation()
    if tool == "tailscale":
        return tailscale_runtime.status(check_version=True)
    path = executable(tool)
    if not path:
        return {"installed": False, "health": "missing", "version": ""}
    try:
        code, out, err = run([path, "--version"], timeout=12)
        match = VERSION.search(out) or VERSION.search(err)
        return {"installed": True, "health": "ready" if code == 0 and match else "unverified", "version": match.group(1) if match else ""}
    except (OSError, SafeError):
        return {"installed": True, "health": "unverified", "version": ""}


def account(state, detail):
    return {"state": state, "detail": detail, "checkedAt": int(time.time())}


def load_status():
    try:
        data = json.loads(CACHE.read_text())
        # Only sanitized metadata and a user-requested public profile preview;
        # never CLI diagnostics, credentials or the rest of GitHub's response.
        if not isinstance(data, dict):
            return {}
        # Older versions mistook usage-metadata absence for missing provider
        # authentication. Invalidate only those obsolete sanitized cache claims.
        for key in PROVIDERS:
            if isinstance(data.get(key), dict) and data[key].get("state") == "missing":
                data.pop(key)
        return data
    except (OSError, ValueError):
        return {}


def save_status(status):
    STATE.mkdir(parents=True, exist_ok=True, mode=0o700)
    with tempfile.NamedTemporaryFile(mode="w", dir=STATE, delete=False) as output:
        name = output.name
        json.dump(status, output, separators=(",", ":"))
    os.replace(name, CACHE)


def executable_stamp(tool):
    path = str(SHARED_LAUNCHER) if tool == "js-tooling" else executable(tool)
    if not path:
        return None
    try:
        info = Path(path).stat()
        return [path, info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns]
    except OSError:
        return None


def remember_installation(states, tool, metadata):
    states.setdefault(INSTALL_CACHE_KEY, {})[tool] = dict(metadata, stamp=executable_stamp(tool), versionCheckedAt=int(time.time()))


def detected_installation(states, tool):
    """Filesystem/cache only: catalog and unrelated status never start a CLI."""
    cached = states.get(INSTALL_CACHE_KEY, {}).get(tool, {})
    stamp = executable_stamp(tool)
    if cached and (tool == "js-tooling" or (stamp == cached.get("stamp") and stamp is not None)):
        return {key: value for key, value in cached.items() if key != "stamp"}
    if tool == "js-tooling":
        return {"installed": False, "health": "unverified", "version": "", "components": [{"name": "Shared component checks", "ready": False, "checked": False, "detail": "Not checked here. Check setup status to verify the pinned components; catalog does not start Node, pnpm or Bun."}], "missing": []}
    return {"installed": stamp is not None, "health": "detected" if stamp else "missing", "version": ""}


def snapshot(states, fresh_status=None):
    rows = []
    for entry in CATALOG:
        if entry["id"] == "tailscale":
            runtime = tailscale_runtime.status()
            row = dict(entry, **runtime)
            row["account"] = account("not_installed" if not runtime["installed"] else "missing" if runtime["loginNeeded"] else "configured_unverified" if runtime["connection"] == "running" else "not_checked", runtime["connectionDetail"])
            rows.append(row)
            continue
        row = dict(entry, **detected_installation(states, entry["id"]))
        row["account"] = dict(states.get(entry["id"], account("not_checked", "Not checked. Use Check status; no model prompt is sent.")), cached=fresh_status != entry["id"])
        if entry["id"] == "js-tooling":
            row["account"] = account("not_required", "No account required. Only Check status for this row verifies shared components.")
        if entry["id"] == "ripgrep":
            row["account"] = account("not_required", "No account required. Check status reads only the local rg version.")
        if not row["installed"] and entry["id"] != "js-tooling":
            row["account"] = account("not_installed", "Install this optional tool before checking its CLI account.")
        if entry["id"] == "omp":
            row["accounts"] = [dict(id=key, name=name, **dict(states.get(key, account("not_checked", "Not checked in this omp profile.")), cached=fresh_status != key)) for key, (_, name) in PROVIDERS.items()]
        if entry["id"] == "git":
            proposal = states.get(IDENTITY_PROPOSAL_KEY, {})
            if proposal.get("expiresAt", 0) > time.time():
                row["identityProposal"] = {key: proposal[key] for key in ("id", "name", "email", "login", "nameFallback", "expiresAt")}
        rows.append(row)
    return rows


def require_platform():
    code, arch, _ = run(["dpkg", "--print-architecture"])
    libc = os.confstr("CS_GNU_LIBC_VERSION") or ""
    if code != 0 or arch.strip() != "arm64" or not libc.startswith("glibc ") or not Path("/etc/debian_version").exists():
        raise SafeError("Installation is supported only inside Workbench's Debian ARM64/glibc runtime.")


def checked_install(args, stage, env=None):
    progress(stage)
    code, _, _ = run(args, timeout=1800, capture=False, env=env)
    if code != 0:
        raise SafeError(stage + " failed (exit " + str(code) + "). Check connectivity, free space and package-manager health in a terminal. Existing accounts were not reset.")


def apt(packages, small=False):
    missing = []
    for package in packages:
        code, out, _ = run(["dpkg-query", "-W", "-f=${db:Status-Status}", package])
        if code != 0 or out.strip() != "installed":
            missing.append(package)
    if not missing:
        return
    env = dict(ENV, DEBIAN_FRONTEND="noninteractive", NEEDRESTART_MODE="l")
    args = ["apt-get", "install", "-y", "--no-install-recommends", "--no-upgrade", "-o", "Dpkg::Options::=--force-confold", *missing]
    if small:
        code, plan, _ = run([*args, "--print-uris"], env=env)
        if code != 0:
            raise SafeError("The small-package download could not be checked using existing Debian indexes. Inspect package-manager status in a terminal; indexes were not refreshed.")
        try:
            size = sum(int(shlex.split(line)[2]) for line in plan.splitlines() if line.startswith("'"))
        except (ValueError, IndexError):
            raise SafeError("Debian did not provide a readable download-size plan. Nothing was installed.") from None
        if size > 10 * 1024 * 1024:
            raise SafeError("This installation would download more than the approved 10 MiB small-package limit. Nothing was installed.")
        progress("Approved Debian download: " + str(size) + " bytes; existing package indexes only")
    else:
        checked_install(["apt-get", "update"], "Refreshing signed Debian package indexes", env)
    checked_install(args, "Installing missing Debian dependencies", env)


def read_object(path):
    try:
        value = json.loads(path.read_text())
        return value if isinstance(value, dict) else {}
    except (OSError, ValueError):
        return {}


def shared_manifest():
    value = read_object(TOOLING / "toolchain.json")
    if any(value.get(key) != expected for key, expected in SHARED_VERSIONS.items()):
        raise SafeError("Bundled shared tooling metadata is missing or does not match the approved versions. Update Workbench before setup.")
    if not all((TOOLING / name).is_file() for name in ("toolchain.mjs", "install_bun.py", "package.json", "pnpm-lock.yaml")):
        raise SafeError("The bundled shared tooling files are incomplete. Update Workbench before setup.")
    pin = value.get("bunCanary", {})
    if not re.fullmatch(r"[a-f0-9]{40}", pin.get("commit", "")) or not pin.get("assets", {}).get("linux-arm64"):
        raise SafeError("The bundled isolated Bun pin is incomplete. No unpinned download is allowed.")
    return value


def shared_node():
    # A compatible Debian Node can be used even when an older custom Node wins PATH.
    for candidate in dict.fromkeys((shutil.which("node"), "/usr/bin/node")):
        if not candidate or not os.access(candidate, os.X_OK):
            continue
        try:
            code, out, _ = run([candidate, "--version"], timeout=12)
            match = VERSION.search(out)
            if code == 0 and match and int(match.group(1).split(".")[0]) >= 20:
                return candidate, match.group(1)
        except (OSError, SafeError):
            pass
    return None, ""


def shared_environment(node, manifest, pnpm=None):
    env = dict(ENV, PATH=str(Path(node).parent) + ":" + ENV["PATH"],
               WORKBENCH_TOOLCHAIN_HOME=str(TOOLCHAIN_HOME),
               WORKBENCH_BUN=str(TOOLCHAIN_HOME / "bun" / manifest["bunCanary"]["commit"] / "linux-arm64/bun"),
               BUN_ENABLE_CRASH_REPORTING="0")
    if pnpm:
        env["WORKBENCH_PNPM"] = pnpm
    return env


def shared_pnpm(node, manifest):
    if not node:
        return None
    for candidate in dict.fromkeys((shutil.which("pnpm"), str(PNPM_BOOTSTRAP / "node_modules/.bin/pnpm"))):
        if not candidate or not os.access(candidate, os.X_OK):
            continue
        try:
            code, out, _ = run([candidate, "--version"], timeout=20, env=shared_environment(node, manifest))
            if code == 0 and out.strip() == manifest["pnpm"]:
                return candidate
        except (OSError, SafeError):
            pass
    return None


def shared_launcher(node, manifest, pnpm):
    env = shared_environment(node, manifest, pnpm)
    keys = ["WORKBENCH_TOOLCHAIN_HOME", "WORKBENCH_BUN", "BUN_ENABLE_CRASH_REPORTING"]
    if pnpm:
        keys.append("WORKBENCH_PNPM")
    assignments = [key + "=" + env[key] for key in keys]
    return "#!/bin/sh\nexec " + " ".join(shlex.quote(item) for item in ("env", *assignments, node, str(TOOLING / "toolchain.mjs"))) + ' "$@"\n'


def shared_installation():
    components = []
    def component(name, ready, detail):
        components.append({"name": name, "ready": bool(ready), "detail": detail})
    try:
        manifest = shared_manifest()
    except SafeError as error:
        return {"installed": False, "health": "missing", "version": "", "components": [{"name": "Bundled tooling", "ready": False, "detail": str(error)}], "missing": ["Bundled tooling"]}
    component("Bundled tooling", True, "Approved manifest, launcher source and frozen lockfile available")
    node, version = shared_node()
    component("Node.js ≥20", node is not None, version or "Missing compatible Node.js")
    pnpm = shared_pnpm(node, manifest)
    component("pnpm 12.15.0", pnpm is not None, "Exact version available; other pnpm versions kept" if pnpm else "Exact version missing; private bootstrap needed")
    for package, expected, entrypoint in (("typescript", manifest["typescript"], "lib/tsserver.js"), ("typescript-language-server", manifest["typescriptLanguageServer"], "lib/cli.mjs")):
        root = TOOLING / "node_modules" / package
        actual = read_object(root / "package.json").get("version")
        available = actual == expected and (root / entrypoint).is_file()
        component(package + " " + expected, available, "Exact shared package available" if available else "Missing or mismatched shared package")
    pin = manifest["bunCanary"]
    directory = TOOLCHAIN_HOME / "bun" / pin["commit"] / "linux-arm64"
    binary = directory / "bun"
    provenance = read_object(directory / "provenance.json")
    ready = False
    if node and os.access(binary, os.X_OK) and provenance.get("commit") == pin["commit"] and provenance.get("asset") == pin["assets"]["linux-arm64"]:
        try:
            env = shared_environment(node, manifest)
            code, revision, _ = run([str(binary), "--revision"], timeout=15, env=env)
            revision = revision.strip()
            suffix = revision.rsplit("+", 1)[-1]
            matching = code == 0 and "canary" in revision and len(suffix) >= 7 and pin["commit"].startswith(suffix)
            code, out, err = run([str(binary), "--help"], timeout=15, env=env)
            text = re.sub(r"\x1b\[[0-9;]*m", "", out + "\n" + err)
            ready = matching and code == 0 and all(re.search(r"^\s{2,}" + name + r"\s", text, re.M) for name in ("lint", "fmt", "check"))
        except (OSError, SafeError):
            pass
    component("Isolated Bun canary", ready, "Pinned revision, provenance and native lint/fmt/check available; crash uploads disabled" if ready else "Pinned isolated runtime missing, mismatched or native capabilities unavailable")
    launcher_ready = False
    if node:
        try:
            launcher_ready = os.access(SHARED_LAUNCHER, os.X_OK) and SHARED_LAUNCHER.read_text() == shared_launcher(node, manifest, pnpm)
        except OSError:
            pass
    component("Shared command", launcher_ready, str(SHARED_LAUNCHER) if launcher_ready else "Install creates the private workbench-js command")
    missing = [item["name"] for item in components if not item["ready"]]
    return {"installed": not missing, "health": "ready" if not missing else "incomplete", "version": "TS 6.0.3 · TLS 5.0.1 · pnpm 12.15.0" if not missing else "", "components": components, "missing": missing}


def install_shared_tooling():
    require_platform()
    manifest = shared_manifest()
    if shared_installation()["installed"]:
        return "All pinned shared tooling is already ready. Global tools, account stores and project configuration were not changed."
    node, _ = shared_node()
    if not node or not shutil.which("npm"):
        apt(["nodejs", "npm", "ca-certificates"])
        node, _ = shared_node()
    if not node:
        env = dict(ENV, DEBIAN_FRONTEND="noninteractive", NEEDRESTART_MODE="l")
        checked_install(["apt-get", "update"], "Refreshing signed Debian Node.js package indexes", env)
        checked_install(["apt-get", "install", "-y", "--no-install-recommends", "-o", "Dpkg::Options::=--force-confold", "nodejs", "npm"], "Ensuring Debian Node.js 20 or newer and npm", env)
        node, _ = shared_node()
    if not node:
        raise SafeError("Debian did not provide Node.js 20 or newer. Setup cannot continue with an older Node.js.")
    pnpm = shared_pnpm(node, manifest)
    if not pnpm:
        if not shutil.which("npm"):
            raise SafeError("npm is unavailable after Debian setup. The exact private pnpm bootstrap could not be installed.")
        checked_install(["npm", "install", "--prefix", str(PNPM_BOOTSTRAP), "--no-save", "--package-lock=false", "--registry=https://registry.npmjs.org", "--no-audit", "--no-fund", "pnpm@12.15.0"], "Installing exact pnpm 12.15.0 in the toolchain-private bootstrap; existing pnpm stays unchanged", shared_environment(node, manifest))
        pnpm = shared_pnpm(node, manifest)
    if not pnpm:
        raise SafeError("The private pnpm bootstrap did not report exactly 12.15.0. Existing package managers were preserved.")
    env = shared_environment(node, manifest, pnpm)
    # No store override by default: pnpm uses this user's one existing shared store,
    # including an existing configured store-dir. No npmrc or shell file is written.
    checked_install([node, str(TOOLING / "toolchain.mjs"), "setup"], "Installing pinned shared TypeScript and language server using the shared pnpm store", env)
    checked_install(["python3", str(TOOLING / "install_bun.py"), "--accept-prerelease"], "Installing the consented isolated Bun canary; verifying archive checksum and revision; crash uploads disabled", env)
    # This launcher is private to Workbench's tooling, never ~/.bun/bin or PATH.
    with tempfile.NamedTemporaryFile(mode="w", dir=TOOLING, prefix=".workbench-js-", delete=False) as output:
        output.write(shared_launcher(node, manifest, pnpm))
        temporary = Path(output.name)
    try:
        temporary.chmod(0o755)
        os.replace(temporary, SHARED_LAUNCHER)
    finally:
        temporary.unlink(missing_ok=True)
    health = shared_installation()
    if not health["installed"]:
        raise SafeError("Shared setup is incomplete. Missing or mismatched: " + ", ".join(health["missing"]) + ". Existing global and agent Bun were not changed.")
    return "Shared JS/TS tooling is ready. Use the shared command in any project, or Open tooling shell. The isolated prerelease has crash uploads disabled; global/agent Bun, existing pnpm and accounts were kept."


def shared_terminal(action):
    if not shared_installation()["installed"]:
        raise SafeError("Shared setup is incomplete. Return to Tools and tap Install to finish every pinned component.")
    if action == "inspect":
        print("Shared editor configuration (merge it into your LSP client's settings):", flush=True)
        return subprocess.call([str(SHARED_LAUNCHER), "lsp-config"], cwd=HOME)
    with tempfile.TemporaryDirectory(prefix="workbench-js-shell-") as directory:
        rc = Path(directory) / "bashrc"
        rc.write_text('[ ! -f "$HOME/.bashrc" ] || . "$HOME/.bashrc"\n'
                      'wb-js() { ' + shlex.quote(str(SHARED_LAUNCHER)) + ' "$@"; }\n'
                      'printf "\\nShared JS/TS tooling ready. cd to a project, then use:\\n  wb-js lint\\n  wb-js format-check\\n  wb-js check\\n  wb-js verify\\n  wb-js format (writes formatting changes)\\n  wb-js lsp-config\\nLSP command: wb-js lsp --stdio (stdout is the LSP protocol).\\nThe isolated Bun canary has crash uploads disabled. Exit to close.\\n"\n')
        return subprocess.call(["/bin/bash", "--rcfile", str(rc), "-i"], cwd=HOME)




def official_script(url, args=(), extra_env=None):
    with tempfile.TemporaryDirectory(prefix="workbench-tool-") as directory:
        script = str(Path(directory) / "install.sh")
        checked_install(["curl", "--proto", "=https", "--proto-redir", "=https", "--fail", "--silent", "--show-error", "--location", "--connect-timeout", "20", "--max-time", "120", "--output", script, url], "Downloading the public installer over HTTPS")
        checked_install(["/bin/bash", script, *args], "Installing the selected public distribution", dict(ENV, **(extra_env or {})))


def install_google_ai():
    # Follow the official installer's Linux ARM64 manifest and checksum, without
    # its shell-alias/PATH rewrites or postinstall startup.
    apt(["curl", "ca-certificates"])
    manifest_url = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json"
    code, out, _ = run(["curl", "--proto", "=https", "--fail", "--silent", "--show-error", "--connect-timeout", "15", "--max-time", "30", manifest_url])
    try:
        manifest = json.loads(out)
        url, checksum = manifest["url"], manifest["sha512"]
        if code != 0 or not isinstance(url, str) or not url.startswith("https://storage.googleapis.com/antigravity-public/") or not re.fullmatch(r"[a-f0-9]{128}", checksum):
            raise ValueError()
    except (ValueError, KeyError, TypeError):
        raise SafeError("Google's official release manifest could not be validated. Nothing was installed.") from None
    target = HOME / ".local/bin/agy"
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".workbench-google-ai-", dir=target.parent) as directory:
        archive = Path(directory) / "agy.tar.gz"
        checked_install(["curl", "--proto", "=https", "--proto-redir", "=https", "--fail", "--silent", "--show-error", "--location", "--connect-timeout", "20", "--max-time", "600", "--output", str(archive), url], "Downloading the consented official Google ARM64 release")
        digest = hashlib.sha512()
        with archive.open("rb") as source:
            for chunk in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(chunk)
        if digest.hexdigest() != checksum:
            raise SafeError("Google archive SHA-512 did not match its official manifest. Nothing was installed.")
        staged = Path(directory) / "agy"
        try:
            with tarfile.open(archive, "r:gz") as bundle:
                member = bundle.getmember("antigravity")
                if not member.isfile():
                    raise ValueError()
                with bundle.extractfile(member) as source, staged.open("xb") as target:
                    shutil.copyfileobj(source, target)
        except (tarfile.TarError, KeyError, ValueError):
            raise SafeError("Google's native release archive format changed. Nothing was installed.") from None
        staged.chmod(0o755)
        # Link fails on any pre-existing file; never replace a concurrent install.
        os.link(staged, target)


def install(tool):
    if tool == "js-tooling":
        return install_shared_tooling()
    require_platform()
    if tool == "tailscale":
        try:
            progress("Downloading the approved official ARM64 Tailscale release with publisher SHA-256 verification")
            return tailscale_runtime.install()
        except tailscale_runtime.SafeError as error:
            raise SafeError(str(error)) from None
    if executable(tool):
        return "Existing executable kept. No update, reinstall or configuration change was performed."
    entry = BY_ID[tool]
    for directory in EXTRA_PATH:
        candidate = directory / entry["command"]
        if candidate.exists() or candidate.is_symlink():
            raise SafeError("An existing tool file or launcher is present but not executable. It was preserved; inspect its permissions or broken link in a terminal before installing.")
    if "package" in entry:
        apt([entry["package"]], small=tool == "ripgrep")
    elif tool == "omp":
        apt(["curl", "ca-certificates"])
        official_script(entry["source"], ["--binary"], {"PI_INSTALL_DIR": str(HOME / ".local/bin"), "PI_BUILD_URL": "https://build.stencil.so"})
    elif tool == "opencode":
        apt(["curl", "ca-certificates", "tar"])
        official_script(entry["source"], ["--no-modify-path"])
        target = HOME / ".opencode/bin/opencode"
        if target.is_file() and os.access(target, os.X_OK):
            launcher = HOME / ".local/bin/opencode"
            launcher.parent.mkdir(parents=True, exist_ok=True)
            # symlink() refuses a race/collision rather than replacing a user file.
            launcher.symlink_to(target)
    elif tool == "claude":
        apt(["curl", "ca-certificates"])
        official_script(entry["source"], ["stable"])
    elif tool == "bun":
        apt(["curl", "ca-certificates", "unzip"])
        # Bun's installer only modifies recognized interactive shell profiles.
        official_script(entry["source"], extra_env={"SHELL": "/bin/false", "BUN_INSTALL": str(HOME / ".bun"), "GITHUB": "https://github.com"})
    elif tool == "google-ai":
        install_google_ai()
    elif tool in ("codex", "pnpm"):
        if not shutil.which("node") or not shutil.which("npm"):
            apt(["nodejs", "npm"])
        code, out, _ = run(["node", "--version"])
        match = VERSION.search(out)
        if code != 0 or not match or int(match.group(1).split(".")[0]) < 18:
            raise SafeError("Node.js 18 or newer is required. Existing Node.js was preserved; update it deliberately in the terminal before installing this tool.")
        # User prefix avoids system/global ownership and does not rewrite npmrc.
        package = "@openai/codex@latest" if tool == "codex" else "pnpm@12.15.0"
        checked_install(["npm", "install", "--global", "--prefix", str(HOME / ".local"), "--registry=https://registry.npmjs.org", "--no-audit", "--no-fund", package], "Downloading and installing the official npm package")
    if not executable(tool):
        raise SafeError("Installer finished without a discoverable executable. Existing configuration was preserved. Inspect the official installer in a terminal.")
    health = installation(tool)
    if health["health"] != "ready":
        raise SafeError("An executable was installed but its version check failed. Inspect native runtime compatibility in a terminal; no account was changed.")
    return "Installed for this Debian user. Sign-in is separate; existing configuration and account stores were kept."


def usage_status(key):
    provider, _ = PROVIDERS[key]
    path = executable("omp")
    if not path:
        return account("not_installed", "omp is not installed.")
    env = omp_environment(ENV)
    auth_args = omp_auth_arguments(env) if provider == "anthropic" else []
    if provider == "anthropic" and selected_occ(env):
        return account("configured_unverified", "The selected occ Claude OAuth token is supplied to OMP for this process without replacing stored accounts. Usage reports can refer to other stored accounts and do not establish live access for this selected token; unavailable metadata or a scope-related 403 does not prove it is absent or expired. No model prompt was sent.")
    code, _, _ = run([path, "usage", "invalidate", "--provider", provider, "--no-extensions", *auth_args], env=env)
    if code != 0:
        return account("unverified", "Could not invalidate the usage cache. No fresh account verification is claimed.")
    started = int(time.time() * 1000)
    code, out, _ = run([path, "usage", "--provider", provider, "--json", "--no-extensions", *auth_args], timeout=90, env=env)
    try:
        data = json.loads(out)
        if code != 0 or not isinstance(data, dict) or not isinstance(data.get("reports"), list):
            raise ValueError()
    except ValueError:
        return account("unverified", "Usage metadata could not be read. This does not establish a missing or expired login.")
    reports = [r for r in data["reports"] if isinstance(r, dict) and r.get("provider") == provider]
    # Cache invalidation plus a concrete limits report is metadata evidence, not
    # an inference request. Empty/errored reports never become a verified login.
    valid = [r for r in reports if r.get("limits") and not r.get("error") and not r.get("errors")]
    if valid and isinstance(data.get("generatedAt"), (int, float)) and data["generatedAt"] >= started:
        return account("verified_metadata", "Fresh provider usage metadata accepted for at least one account. No model prompt sent; model access is not guaranteed.")
    if reports or data.get("accountsWithoutUsage") or data.get("disabledCredentials"):
        return account("configured_unverified", "omp reports stored/disabled account metadata, but no successful fresh usage report. Live access remains unverified.")
    return account("unverified", "No fresh usage report is available. Usage metadata does not enumerate all environment/config credentials, so this does not establish a missing or expired login. No model prompt was sent.")


def status(tool, states):
    if tool == "tailscale":
        runtime = tailscale_runtime.status(check_version=True)
        remember_installation(states, tool, runtime)
        return account("not_installed" if not runtime["installed"] else "missing" if runtime["loginNeeded"] else "configured_unverified" if runtime["connection"] == "running" else "not_checked", runtime["connectionDetail"])
    if tool == "js-tooling":
        health = shared_installation()
        remember_installation(states, tool, health)
        return account("not_required", "All pinned shared components are ready." if health["installed"] else "Setup incomplete. Missing or mismatched: " + ", ".join(health["missing"]) + ". Tap Install to finish.")
    if tool in PROVIDERS:
        return usage_status(tool)
    if not executable(tool):
        return account("not_installed", "This optional CLI is not installed.")
    path = executable(tool)
    if tool == "omp":
        return account("not_checked", "Check each omp provider separately below. Standalone CLI sign-ins are independent.")
    if tool == "google-ai":
        return account("unverified", "Antigravity detected. This version has no documented prompt-free account-status command here. Open Antigravity sign-in to inspect the account and plan; no model request was sent. OMP Chat access and Gemini API billing are separate.")
    if tool in ("bun", "pnpm", "fzf", "zoxide", "ripgrep"):
        health = installation(tool)
        remember_installation(states, tool, health)
        return account("not_required", "No account required. Selected tool version checked locally." if health["health"] == "ready" else "No account required. Executable found, but its version check remains unverified.")
    if tool == "git":
        values = [run([path, "config", "--get", name])[0] == 0 for name in ("user.name", "user.email")]
        return account("configured_unverified" if all(values) else "missing", "Commit name/email are configured; remote credentials were not tested. Git has no universal sign-in." if all(values) else "Commit name or email is not configured. Nothing was written; GitHub/SSH login is separate.")
    if tool == "gh":
        code, out, _ = run([path, "api", "user", "--jq", ".id"], timeout=45)
        if code == 0 and out.strip().isdigit():
            return account("verified_metadata", "GitHub accepted the active/default host account metadata request. Other hosts/accounts were not checked.")
        return account("unverified", "GitHub account metadata was not accepted or could not be reached. Use private-terminal auth status; no credentials were removed.")
    if tool == "aws":
        code, out, _ = run([path, "sts", "get-caller-identity", "--output", "json", "--cli-connect-timeout", "10", "--cli-read-timeout", "15"], timeout=45)
        try:
            data = json.loads(out)
        except ValueError:
            data = {}
        if code == 0 and isinstance(data, dict) and data.get("Account") and data.get("Arn"):
            return account("verified_metadata", "AWS STS accepted the active/default profile identity request. No resource or model operation was performed.")
        return account("unverified", "Active/default AWS credentials could not be verified. Named profiles may still be configured; inspect them privately in the terminal.")
    if tool == "codex":
        code, out, err = run([path, "login", "status"])
        text = (out + err).lower()
        if code == 0 and "logged in" in text and "not logged in" not in text:
            return account("configured_unverified", "Codex CLI reports a local sign-in. No live model request was sent. This is separate from omp's OAuth.")
        if "not logged in" in text:
            return account("missing", "Codex CLI reports no local sign-in. An omp Codex account is not transferred automatically.")
        return account("unverified", "This Codex version did not provide a recognized login status. Inspect it in the terminal.")
    if tool == "claude":
        code, out, _ = run([path, "auth", "status"])
        try:
            data = json.loads(out)
        except ValueError:
            data = {}
        if code == 0 and isinstance(data, dict) and data.get("loggedIn") is True:
            return account("configured_unverified", "Claude Code reports local authentication; live model access has not been tested. Wrapper tokens are not imported.")
        if isinstance(data, dict) and data.get("loggedIn") is False:
            return account("missing", "Claude Code reports no CLI sign-in. Existing wrapper tokens/configuration were preserved, not converted.")
        return account("unverified", "No recognized Claude Code auth status is available from this version. Existing tokens do not prove live CLI access.")
    if tool == "opencode":
        try:
            state, detail = opencode_runtime.status(path, ENV)
            return account(state, detail)
        except opencode_runtime.SafeError as error:
            raise SafeError(str(error)) from None
    raise SafeError("Unknown status target.")


def supports(path, args, flag):
    code, out, err = run([path, *args, "--help"])
    return code == 0 and flag in out + err


def interactive(action, tool):
    if tool == "tailscale":
        try:
            return tailscale_runtime.terminal({"inspect": "status", "shell": "proxy-shell"}.get(action, action))
        except tailscale_runtime.SafeError as error:
            raise SafeError(str(error)) from None
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        raise SafeError("Sign-in and diagnostics require a dedicated native terminal, never a managed background command.")
    if tool == "js-tooling" and action in ("inspect", "shell"):
        return shared_terminal(action)
    base = "omp" if tool in PROVIDERS else tool
    if base not in BY_ID or not executable(base):
        raise SafeError("Install this tool first, then reopen its terminal action.")
    path = executable(base)
    env = omp_environment(dict(os.environ, AWS_PAGER="")) if base == "omp" else dict(os.environ, AWS_PAGER="")
    for key in ("CI", "GH_PROMPT_DISABLED", "GIT_TERMINAL_PROMPT"):
        env.pop(key, None)
    if base == "opencode" and action in ("login", "inspect"):
        try:
            return opencode_runtime.terminal(path, action, env)
        except opencode_runtime.SafeError as error:
            raise SafeError(str(error)) from None
    if base == "google-ai" and action in ("login", "inspect", "shell"):
        print("Sign in to Antigravity with the Google account where the Jio Google AI Pro offer was activated. Google determines current eligibility and quotas. Do not enter a task if you only want to sign in. Antigravity does not authenticate OMP Chat; API keys are a separate billing route. Never paste Google tokens into OMP.", flush=True)
        return subprocess.call([path], env=env, cwd=HOME)
    if action == "shell" and base in ("fzf", "zoxide"):
        # Separate interactive shell; no startup-file writes, no current-shell injection.
        with tempfile.TemporaryDirectory(prefix="workbench-shell-") as directory:
            rc = Path(directory) / "bashrc"
            rc.write_text('[ ! -f "$HOME/.bashrc" ] || . "$HOME/.bashrc"\n'
                          'if command -v zoxide >/dev/null; then eval "$(zoxide init bash)"; fi\n'
                          'if [ -f /usr/share/doc/fzf/examples/key-bindings.bash ]; then . /usr/share/doc/fzf/examples/key-bindings.bash; fi\n'
                          'printf "\\nWorkbench enhanced shell: zoxide and available fzf key bindings enabled for this shell only. Exit to close.\\n"\n')
            return subprocess.call(["/bin/bash", "--rcfile", str(rc), "-i"], env=env, cwd=HOME)
    if action == "inspect":
        commands = {"codex": [path, "login", "status"], "claude": [path, "auth", "status"], "gh": [path, "auth", "status"], "aws": [path, "sts", "get-caller-identity"], "git": [path, "config", "--show-origin", "--get-regexp", r"^user\.(name|email)$"], "omp": [path, "usage", "--no-extensions"]}
        args = commands.get(base, [path, "--version"])
        if tool in PROVIDERS:
            args = [path, "usage", "--provider", PROVIDERS[tool][0], "--no-extensions"]
            if PROVIDERS[tool][0] == "anthropic":
                args.extend(omp_auth_arguments(env))
    elif action == "login":
        if tool in PROVIDERS:
            args = [path, "login", PROVIDERS[tool][0]]
        elif base == "omp":
            args = [path, "login"]
        elif base == "codex":
            if not supports(path, ["login"], "--device-auth"):
                raise SafeError("This Codex version does not advertise device sign-in. Inspect codex login --help in the terminal before choosing its supported browser flow.")
            args = [path, "login", "--device-auth"]
        elif base == "claude":
            args = [path, "auth", "login"]
        elif base == "gh":
            args = [path, "auth", "login", "--web"]
        elif base == "aws":
            print("Use an existing IAM Identity Center profile name, or press Enter for the active/default profile. No keys or passwords are requested here.", flush=True)
            profile = input("Profile: ").strip()
            args = [path, "sso", "login", "--no-browser"]
            if supports(path, ["sso", "login"], "--use-device-code"):
                args.append("--use-device-code")
            if profile:
                args += ["--profile", profile]
        else:
            raise SafeError("This tool has no account login. Use GitHub CLI or SSH for Git remote access.")
    elif action == "configure" and base == "aws":
        args = [path, "configure", "sso", "--no-browser"]
        if supports(path, ["configure", "sso"], "--use-device-code"):
            args.append("--use-device-code")
    else:
        raise SafeError("Unknown terminal action.")
    print("This is a dedicated terminal. Sign-in stays in the tool's own store; no app credential import.\nAfter finishing, return to Tools and tap Check status.\n", flush=True)
    return subprocess.call(args, env=env, cwd=HOME)


def git_global_target():
    explicit = os.environ.get("GIT_CONFIG_GLOBAL")
    if explicit:
        return Path(explicit).expanduser()
    home_config = HOME / ".gitconfig"
    xdg_config = Path(os.environ.get("XDG_CONFIG_HOME", str(HOME / ".config"))) / "git/config"
    return home_config if home_config.exists() or home_config.is_symlink() or not xdg_config.exists() else xdg_config


def git_config_stamp():
    git = executable("git")
    if not git:
        raise SafeError("Git is no longer available. Nothing was written.")
    code, out, _ = run([git, "config", "--global", "--includes", "--show-origin", "--null", "--get-regexp", "."])
    if code not in (0, 1):
        raise SafeError("Global Git configuration could not be read safely. Nothing was written.")
    target = git_global_target()
    paths = {target, HOME / ".gitconfig", Path(os.environ.get("XDG_CONFIG_HOME", str(HOME / ".config"))) / "git/config"}
    fields = out.split("\0")
    for index in range(0, len(fields) - 1, 2):
        origin, entry = fields[index:index + 2]
        if not origin.startswith("file:"):
            continue
        source = Path(origin[5:])
        paths.add(source)
        key, separator, value = entry.partition("\n")
        if separator and (key == "include.path" or (key.startswith("includeif.") and key.endswith(".path"))):
            included = Path(os.path.expanduser(value))
            paths.add(included if included.is_absolute() else source.parent / included)
    stamps = []
    for path in sorted(paths, key=str):
        resolved = path.resolve()
        try:
            info = resolved.stat()
            stamps.append([str(path), str(resolved), info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, hashlib.sha256(resolved.read_bytes()).hexdigest()])
        except FileNotFoundError:
            stamps.append([str(path), str(resolved), None])
    # Hash configuration values rather than persisting possibly sensitive includes.
    return {"files": stamps, "effective": hashlib.sha256(out.encode("utf-8")).hexdigest()}


def propose_git_identity(states):
    path = executable("gh")
    if not path or not executable("git"):
        raise SafeError("Install Git and sign in to GitHub CLI on this phone first.")
    progress("Reading this phone's signed-in GitHub profile; no Git configuration changes")
    code, out, _ = run([path, "api", "--hostname", "github.com", "user"], timeout=30)
    try:
        profile = json.loads(out)
        login, identifier, display_name = profile["login"], profile["id"], profile.get("name")
        if code != 0 or not isinstance(login, str) or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,38}", login) or type(identifier) is not int or identifier <= 0:
            raise ValueError()
        fallback = not isinstance(display_name, str) or not display_name.strip()
        name = login if fallback else display_name.strip()
        if len(name) > 256 or any(ord(char) < 32 or ord(char) == 127 for char in name):
            raise ValueError()
    except (ValueError, KeyError, TypeError):
        raise SafeError("The phone's signed-in GitHub profile could not be read safely. Sign in with gh on this phone, then request a new proposal.") from None
    states[IDENTITY_PROPOSAL_KEY] = {"id": secrets.token_hex(16), "name": name, "email": str(identifier) + "+" + login + "@users.noreply.github.com", "login": login, "nameFallback": fallback, "expiresAt": int(time.time()) + 600, "configStamp": git_config_stamp()}
    return "Review the phone GitHub profile proposal below. Git name/email have not been changed."


def confirm_git_identity(states, target):
    proposal = states.get(IDENTITY_PROPOSAL_KEY, {})
    if not isinstance(target, str) or target != "git:" + proposal.get("id", "") or not proposal.get("id") or proposal.get("expiresAt", 0) <= time.time():
        raise SafeError("This Git identity proposal expired or was replaced. Request and review a fresh proposal before confirming.")
    if proposal.get("configStamp") != git_config_stamp():
        raise SafeError("Global Git configuration changed since the preview. Nothing was written. Request and review a fresh proposal.")
    git = executable("git")
    if not git:
        raise SafeError("Git is no longer available. Nothing was written.")
    destination = git_global_target().resolve()
    destination.parent.mkdir(parents=True, exist_ok=True)
    lock_path = Path(str(destination) + ".lock")
    # Explicit user-confirmed application only. Never called by catalog/status.
    # Stage both values and atomically replace the original, preserving symlinks,
    # other config entries, includes and mode. Git's normal writer lock is held.
    try:
        lock_fd = os.open(lock_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    except FileExistsError:
        raise SafeError("Git configuration is locked by another writer. Nothing was changed; wait and request a new proposal.") from None
    temporary = None
    try:
        if proposal["configStamp"] != git_config_stamp():
            raise SafeError("Git configuration changed during confirmation. Nothing was written; request a fresh proposal.")
        original = destination.read_bytes() if destination.exists() else b""
        mode = stat.S_IMODE(destination.stat().st_mode) if destination.exists() else 0o600
        with tempfile.NamedTemporaryFile(dir=git_global_target().parent, prefix=".workbench-git-", delete=False) as staged:
            temporary = Path(staged.name)
            staged.write(original)
        for key, value in (("user.name", proposal["name"]), ("user.email", proposal["email"])):
            code, _, _ = run([git, "config", "--file", str(temporary), "--unset-all", key], capture=False)
            if code not in (0, 5):
                raise SafeError("Git could not stage the approved identity. Original configuration was preserved.")
        # Append a final section: replacing an earlier value in place could leave
        # a later include overriding the explicitly approved global identity.
        with temporary.open("a", encoding="utf-8") as staged:
            staged.write("\n[user]\n")
            for key, value in (("name", proposal["name"]), ("email", proposal["email"])):
                staged.write("\t" + key + " = " + json.dumps(value, ensure_ascii=False) + "\n")
        for key, value in (("user.name", proposal["name"]), ("user.email", proposal["email"])):
            code, out, _ = run([git, "config", "--file", str(temporary), "--includes", "--get", key])
            if code != 0 or out.rstrip("\n") != value:
                raise SafeError("Git could not verify the approved identity with existing includes. Original configuration was preserved.")
        if proposal["configStamp"] != git_config_stamp():
            raise SafeError("Global Git configuration changed while staging. Nothing was written; request a fresh proposal.")
        os.chmod(temporary, mode)
        with temporary.open("rb") as staged:
            os.fsync(staged.fileno())
        if proposal["configStamp"] != git_config_stamp():
            raise SafeError("Global Git configuration changed before saving. Nothing was written; request a fresh proposal.")
        os.replace(temporary, destination)
        temporary = None
    finally:
        os.close(lock_fd)
        lock_path.unlink(missing_ok=True)
        if temporary is not None:
            temporary.unlink(missing_ok=True)
    states.pop(IDENTITY_PROPOSAL_KEY, None)
    states["git"] = account("configured_unverified", "The user-confirmed global commit identity was saved from this phone's GitHub profile. Project overrides and remote authentication were not changed or tested.")
    return "Approved Git name and GitHub noreply email saved atomically for this Debian user. Project-specific configuration and remote credentials were kept."


def managed(request):
    if not isinstance(request, dict):
        raise SafeError("Expected one JSON request object.")
    op, tool = request.get("op", "catalog"), request.get("tool", "")
    if op not in ("catalog", "status", "install-consented", "git-identity-propose", "git-identity-confirm"):
        raise SafeError("Unknown managed operation. Sign-in must use a dedicated native terminal.")
    if op not in ("catalog", "git-identity-confirm") and tool not in BY_ID and tool not in PROVIDERS:
        raise SafeError("Choose a tool from the catalog.")
    states = load_status()
    message = "Installed tools detected locally. Account checks run only when requested."
    fresh_status = None
    if op == "git-identity-propose":
        if tool != "git":
            raise SafeError("Choose Git to propose a commit identity.")
        message = propose_git_identity(states)
    elif op == "git-identity-confirm":
        message = confirm_git_identity(states, tool)
        fresh_status = "git"
    elif op == "install-consented":
        if tool not in BY_ID:
            raise SafeError("Install omp before choosing an omp provider account.")
        message = install(tool)
        remember_installation(states, tool, installation(tool))
    elif op == "status":
        progress("Checking shared tooling locally" if tool == "js-tooling" else "Checking account metadata without sending a model prompt")
        fresh_status = tool
        try:
            states[tool] = status(tool, states)
        except (OSError, SafeError):
            states[tool] = account("unverified", "The status command failed or timed out. Existing credentials were preserved; inspect this tool in its dedicated terminal.")
        message = "Shared component status refreshed locally. No downloads or account requests were made." if tool == "js-tooling" else "Status updated. Local sign-in and live metadata verification are shown separately."
    if op != "catalog":
        save_status(states)
    return {"schema": 1, "ok": True, "operation": op, "tools": snapshot(states, fresh_status), "message": message, "checkedAt": int(time.time())}


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "terminal":
        try:
            if len(sys.argv) != 4:
                raise SafeError("Expected terminal action and tool ID.")
            return interactive(sys.argv[2], sys.argv[3])
        except (SafeError, ProviderError) as error:
            print(str(error), file=sys.stderr)
            return 1
        except (OSError, EOFError):
            print("Terminal action could not finish. Check the tool's supported commands and connection; existing accounts were not reset.", file=sys.stderr)
            return 1
    code = 0
    try:
        # Single foreground runtime operation, with a lock for direct CLI callers.
        STATE.mkdir(parents=True, exist_ok=True, mode=0o700)
        with (STATE / "tools.lock").open("a") as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise SafeError("Another tool operation is running. Wait for it to finish.") from None
            raw = sys.stdin.buffer.read(8193)
            if len(raw) > 8192:
                raise SafeError("Tool request is too large.")
            result = managed(json.loads(raw))
    except (SafeError, ProviderError) as error:
        result = {"schema": 1, "ok": False, "error": str(error)}
        code = 1
    except (OSError, ValueError, TypeError, KeyError):
        result = {"schema": 1, "ok": False, "error": "Tool operation could not finish. No credential reset was performed. Check runtime connectivity, storage and supported CLI commands."}
        code = 1
    if code:
        progress(result["error"])
    print(json.dumps(result, separators=(",", ":")), flush=True)
    return code


if __name__ == "__main__":
    sys.exit(main())
