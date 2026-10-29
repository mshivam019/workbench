"""OpenCode authentication with a bounded, private v2 startup handshake.

The v2 CLI waits only five seconds for location plugins. Debian under PRoot can
need longer even with healthy built-ins. Warm the same location on a leased,
loopback-only server, then hand the supported server URL to the unmodified CLI.
No plugins, configuration, sessions or credential stores are changed.
"""
import base64
from contextlib import contextmanager
import json
import os
from pathlib import Path
import queue
import re
import secrets
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request


class SafeError(Exception):
    pass


def environment(source=None):
    env = dict(os.environ if source is None else source)
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(
        str(Path.home() / suffix) for suffix in (".local/bin", ".bun/bin", ".opencode/bin"))
    return env


def open_api(url, env, route, project, timeout=45, payload=None):
    headers = {"Authorization": "Basic " + base64.b64encode(("opencode:" + env["OPENCODE_PASSWORD"]).encode()).decode(),
               "x-opencode-directory": urllib.parse.quote(str(project), safe="")}
    data = None
    if payload is not None:
        data = json.dumps(payload).encode()
        headers["Content-Type"] = "application/json"
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    return opener.open(urllib.request.Request(url.rstrip("/") + route, headers=headers, data=data), timeout=timeout)


def api(url, env, route, project, timeout=45, payload=None):
    with open_api(url, env, route, project, timeout=timeout, payload=payload) as response:
        return json.load(response)


def _v2(path, env):
    try:
        result = subprocess.run([path, "auth", "list", "--help"], env=env,
                                capture_output=True, text=True, timeout=20)
    except (OSError, subprocess.TimeoutExpired):
        raise SafeError("OpenCode's authentication capabilities could not be read. Existing data was preserved.") from None
    return result.returncode == 0 and "--standalone" in result.stdout and "--format" in result.stdout


@contextmanager
def server(path, env, announce=False, project=None, on_started=None):
    location = str(Path(project or Path.home()).resolve(strict=True))
    directory = Path.home() / ".local/state/workbench/opencode"
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd, filename = tempfile.mkstemp(prefix="startup-", suffix=".log", dir=directory)
    password = secrets.token_urlsafe(32)
    child_env = dict(env, OPENCODE_PASSWORD=password, OPENCODE_PRINT_LOGS="1")
    log = os.fdopen(fd, "w", buffering=1)
    process = None
    deadline = time.monotonic() + 90
    try:
        if announce:
            print("Starting private OpenCode server; waiting for location plugins (up to 90 seconds).\n"
                  f"Private startup log: {filename}\nNo plugins or account stores are changed.", flush=True)
        process = subprocess.Popen([path, "serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0"],
                                   env=child_env, cwd=location, stdin=subprocess.PIPE,
                                   stdout=subprocess.PIPE, stderr=log, text=True)
        first_line = queue.Queue(maxsize=1)

        def drain():
            first = process.stdout.readline()
            first_line.put(first)
            # Continue draining after the protocol handshake, just as the CLI does.
            for line in process.stdout:
                log.write(line)

        reader = threading.Thread(target=drain, daemon=True)
        reader.start()
        try:
            ready = json.loads(first_line.get(timeout=max(0.1, deadline - time.monotonic())))
            url = ready["url"]
            parsed = urllib.parse.urlsplit(url)
            if (parsed.scheme != "http" or parsed.hostname != "127.0.0.1" or not parsed.port
                    or parsed.username or parsed.password or parsed.path not in ("", "/")
                    or parsed.query or parsed.fragment):
                raise ValueError("Unexpected server endpoint")
        except (queue.Empty, ValueError, KeyError, TypeError):
            raise SafeError(f"OpenCode did not report a private loopback server within 90 seconds. Inspect {filename}.") from None
        headers = {"Authorization": "Basic " + base64.b64encode(("opencode:" + password).encode()).decode(),
                   "x-opencode-directory": urllib.parse.quote(location, safe="")}
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

        def get(route):
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise SafeError(f"OpenCode location plugins did not settle within 90 seconds. Inspect {filename}; no plugin was disabled.")
            request = urllib.request.Request(url.rstrip("/") + route, headers=headers)
            with opener.open(request, timeout=min(45, remaining)) as response:
                return json.load(response)

        # plugin.list initializes the location without its five-second readiness
        # barrier. model.default is the CLI's documented initial-generation boundary.
        get("/api/plugin")
        while True:
            try:
                get("/api/model/default")
                break
            except urllib.error.HTTPError as error:
                body = error.read().decode("utf-8", errors="replace")
                log.write(f"Readiness HTTP {error.code}: {body}\n")
                try:
                    failure = json.loads(body)
                except ValueError:
                    failure = {}
                if (error.code != 503 or not isinstance(failure, dict) or failure.get("service") != "plugin"
                        or failure.get("message") != "Location plugins did not finish activating"):
                    raise SafeError(f"OpenCode startup returned HTTP {error.code}. Inspect {filename}; account state is unknown.") from None
                # Only the known, transient activation barrier is awaited again.
                # Every other server error is surfaced, and the overall wait is bounded.
        inventory = get("/api/plugin")
        plugins = inventory.get("data") if isinstance(inventory, dict) else None
        if not isinstance(plugins, list) or not plugins:
            raise SafeError(f"OpenCode returned no settled plugin inventory. Inspect {filename}.")
        failed = [plugin for plugin in plugins if plugin.get("state", {}).get("status") != "active"]
        if failed:
            log.write("Plugin failures: " + json.dumps(failed) + "\n")
            names = ", ".join(str(plugin.get("id", "unnamed")) for plugin in failed)
            raise SafeError(f"OpenCode reports failed plugins: {names}. Inspect {filename}; no plugins were disabled.")
        log.write(f"Ready: {len(plugins)} active plugins.\n")
        if announce:
            print(f"OpenCode is ready: {len(plugins)} active plugins. Starting its own authentication command.\n", flush=True)
        if on_started is not None:
            on_started(process)
        yield url, child_env, filename
    except (OSError, subprocess.SubprocessError, ValueError) as error:
        log.write(f"Startup error: {type(error).__name__}: {error}\n")
        raise SafeError(f"OpenCode private startup failed ({type(error).__name__}). Inspect {filename}; existing data was preserved.") from None
    finally:
        if process is not None:
            if process.stdin:
                process.stdin.close()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.terminate()
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            if process.stdout:
                reader.join(timeout=1)
                process.stdout.close()
        log.close()


def _listed(result, filename=None):
    if result.returncode != 0:
        if filename:
            with open(filename, "a") as log:
                log.write("Authentication listing stderr:\n" + result.stderr + "\n")
        return "unverified", "OpenCode account listing failed; account state is unknown." + (f" Inspect {filename}." if filename else " Inspect it in the terminal.")
    try:
        rows = json.loads(result.stdout)
        if isinstance(rows, list) and all(isinstance(row, dict) and isinstance(row.get("connections"), list) for row in rows):
            configured = any(row["connections"] for row in rows)
            return ("configured_unverified" if configured else "missing",
                    "OpenCode lists configured integration connections (stored or environment). No model request was sent."
                    if configured else "OpenCode reports no authenticated integrations in this context. Existing account stores were preserved.")
    except ValueError:
        pass
    counts = re.findall(r"\b(\d+)\s+credentials?\b", result.stdout, flags=re.IGNORECASE)
    if counts:
        return ("configured_unverified" if int(counts[-1]) else "missing",
                "OpenCode lists stored credentials; model access was not tested." if int(counts[-1])
                else "OpenCode lists zero stored credentials; environment configuration may still apply.")
    return "unverified", "OpenCode returned an unrecognized account listing. No missing-login claim or data reset was made."


def status(path, env):
    try:
        if _v2(path, env):
            with server(path, env) as (url, child_env, filename):
                result = subprocess.run([path, "auth", "list", "--format", "json", "--server", url],
                                        env=child_env, cwd=Path.home(), capture_output=True, text=True, timeout=45)
                return _listed(result, filename)
        result = subprocess.run([path, "auth", "list"], env=env, cwd=Path.home(),
                                capture_output=True, text=True, timeout=45)
        return _listed(result)
    except SafeError as error:
        return "unverified", str(error)
    except (OSError, subprocess.TimeoutExpired):
        return "unverified", "OpenCode account listing could not finish. Existing plugins and account stores were preserved."


def terminal(path, action, env):
    if action not in ("login", "inspect"):
        raise SafeError("Unknown OpenCode terminal action.")
    command = [path, "auth", "login" if action == "login" else "list"]
    if _v2(path, env):
        with server(path, env, announce=True) as (url, child_env, filename):
            print("Sign-in stays in OpenCode's own store. Return to Tools and check status when finished.\n", flush=True)
            result = subprocess.call([*command, "--server", url], env=child_env, cwd=Path.home())
            if result:
                print(f"OpenCode exited with status {result}. Private startup log: {filename}", flush=True)
            return result
    return subprocess.call(command, env=env, cwd=Path.home())
