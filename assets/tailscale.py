"""Workbench's opt-in PRoot Tailscale userspace proxy, never an Android VPN.

Managed stdin accepts only {"op":"status"}; stdout contains sanitized metadata.
PTY commands: serve (foreground with bounded private logs), login, status, proxy-shell. Installation
is called only by tools.py's install-consented operation. State stays private;
no service, shell startup change, auth-key import or automatic start is created.
"""
import fcntl
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import socket
import stat
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

HOME = Path.home()
ROOT = HOME / ".local/share/workbench/tailscale"
# The translated Android pathname must fit sockaddr_un.sun_path (107 bytes).
SOCKET = Path("/run/wb/ts.sock")
STATE = ROOT / "tailscaled.state"
VERSION = "1.104.2"
ARCHIVE_SHA256 = "5776aaa901b5ef1916e66be5bb54b9f481cd399c9c28db123a8cab620efa237b"
URL = "https://pkgs.tailscale.com/stable/tailscale_" + VERSION + "_arm64.tgz"
MAX_DOWNLOAD = 100_000_000
PROXY = "127.0.0.1:1055"
HOSTNAME = "workbench-poco"
BACKEND_STATES = {"NoState", "InUseOtherUser", "NeedsLogin", "NeedsMachineAuth", "Stopped", "Starting", "Running"}


class SafeError(Exception):
    pass


def private_directory():
    ROOT.parent.mkdir(parents=True, exist_ok=True)
    if ROOT.is_symlink():
        raise SafeError("The private Tailscale directory is a symlink; it was preserved. Inspect it in a terminal.")
    ROOT.mkdir(mode=0o700, exist_ok=True)
    ROOT.chmod(0o700)


def binary(name):
    return shutil.which(name)


def stamp(path):
    info = Path(path).stat()
    return [info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns]


def installed_version(cli, daemon):
    try:
        receipt = json.loads((ROOT / "installation.json").read_text())
        if receipt["stamps"] == {"tailscale": stamp(cli), "tailscaled": stamp(daemon)}:
            return receipt["version"] if re.fullmatch(r"\d+\.\d+\.\d+", receipt["version"]) else ""
    except (OSError, ValueError, KeyError, TypeError):
        pass
    return ""


class LocalConnection(http.client.HTTPConnection):
    def connect(self):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(self.timeout)
        self.sock.connect(str(SOCKET))


def socket_status():
    connection = LocalConnection("local-tailscaled.sock", timeout=2)
    try:
        connection.request("GET", "/localapi/v0/status?peers=false", headers={"Sec-Tailscale": "localapi"})
        response = connection.getresponse()
        payload = response.read(1_048_577)
        if response.status != 200 or len(payload) > 1_048_576:
            raise ValueError()
        data = json.loads(payload)
        if not isinstance(data, dict):
            raise ValueError()
        # Never return AuthURL, keys, addresses, users, self identity or peers.
        state = data.get("BackendState", "")
        return state if state in BACKEND_STATES else "Unknown"
    finally:
        connection.close()


def status(check_version=False):
    cli, daemon = binary("tailscale"), binary("tailscaled")
    installed = bool(cli and daemon)
    version = installed_version(cli, daemon) if installed else ""
    if installed and check_version and not version:
        try:
            result = subprocess.run([cli, "version"], stdin=subprocess.DEVNULL, capture_output=True, timeout=8)
            match = re.match(rb"(\d+\.\d+\.\d+)(?:\s|$)", result.stdout)
            if result.returncode == 0 and match:
                version = match.group(1).decode("ascii")
        except (OSError, subprocess.TimeoutExpired):
            pass
    running, backend = False, "NotRunning"
    try:
        backend = socket_status()
        running = True
    except (ConnectionRefusedError, FileNotFoundError):
        pass  # A stale filesystem socket is not a running daemon.
    except (OSError, ValueError, http.client.HTTPException):
        if SOCKET.exists():
            backend = "Unavailable"
    login_needed = backend == "NeedsLogin"
    connection = "running" if backend == "Running" else "needs_login" if login_needed else "not_running" if not running and backend == "NotRunning" else "unknown"
    detail = {
        "Running": "Private userspace daemon is connected. Only applications explicitly using the loopback proxy use Tailscale; this is not a device VPN.",
        "NeedsLogin": "Private daemon is running. Sign in in its dedicated terminal to create this phone's own node.",
        "NeedsMachineAuth": "Private daemon is running; this node needs administrator approval.",
        "Stopped": "Private daemon is running but the tailnet connection is stopped. Sign in/connect in its terminal.",
        "Starting": "Private daemon is starting; check status again shortly.",
        "NotRunning": "Private daemon is off. Start it explicitly; no VPN or global proxy is enabled.",
        "Unavailable": "The private socket did not answer. No running or signed-in claim is made.",
    }.get(backend, "Private daemon answered, but its connection state is not verified.")
    return {"installed": installed, "version": version,
            "health": "ready" if installed else "missing", "backendState": backend,
            "running": running, "loginNeeded": login_needed, "connection": connection,
            "hostname": "", "configuredHostname": HOSTNAME, "connectionDetail": detail,
            "proxy": {"socks5": "socks5h://" + PROXY, "http": "http://" + PROXY},
            "endpoints": {"socket": str(SOCKET), "socks5": "socks5h://" + PROXY, "http": "http://" + PROXY}}


def download(url, target, limit):
    request = urllib.request.Request(url, headers={"User-Agent": "Pocket-Workbench-Tailscale-Setup"})
    with urllib.request.urlopen(request, timeout=45) as response, target.open("xb") as output:
        if not response.url.startswith("https://pkgs.tailscale.com/"):
            raise SafeError("Unexpected release download host; installation stopped.")
        size = response.headers.get("Content-Length")
        if size and int(size) > limit:
            raise SafeError("Release download exceeds the approved size limit; installation stopped.")
        count = 0
        digest = hashlib.sha256()
        while True:
            chunk = response.read(min(262144, limit - count + 1))
            if not chunk:
                break
            count += len(chunk)
            if count > limit:
                raise SafeError("Release download exceeds the approved size limit; installation stopped.")
            output.write(chunk)
            digest.update(chunk)
    return count, digest.hexdigest()


def install():
    if binary("tailscale") or binary("tailscaled"):
        if binary("tailscale") and binary("tailscaled"):
            return "Existing Tailscale binaries and all configuration were kept. No daemon was started."
        raise SafeError("An existing Tailscale executable is present but the pair is incomplete. It was preserved; inspect it before installing.")
    launchers = HOME / ".local/bin"
    for name in ("tailscale", "tailscaled"):
        path = launchers / name
        if path.exists() or path.is_symlink():
            raise SafeError("An existing Tailscale launcher was preserved. Inspect it before installing.")
    private_directory()
    destination = ROOT / ("bin-" + VERSION)
    if destination.exists() or destination.is_symlink():
        raise SafeError("An existing private binary directory was preserved. Inspect it before installing.")
    with tempfile.TemporaryDirectory(prefix="install-", dir=ROOT) as temporary:
        temporary = Path(temporary)
        checksum = temporary / "publisher.sha256"
        download(URL + ".sha256", checksum, 4096)
        if checksum.read_text().strip() != ARCHIVE_SHA256:
            raise SafeError("The publisher checksum does not match the approved release. Nothing was installed.")
        archive = temporary / "release.tgz"
        size, digest = download(URL, archive, MAX_DOWNLOAD)
        if digest != ARCHIVE_SHA256:
            raise SafeError("The release failed its publisher SHA-256 check. Nothing was installed.")
        staged = temporary / "bin"
        staged.mkdir(mode=0o700)
        hashes = {}
        with tarfile.open(archive, "r:gz") as source:
            for name in ("tailscale", "tailscaled"):
                member = source.getmember("tailscale_" + VERSION + "_arm64/" + name)
                if not member.isfile() or member.size > 100_000_000:
                    raise SafeError("Unexpected release archive contents. Nothing was installed.")
                content = source.extractfile(member)
                with (staged / name).open("xb") as output:
                    shutil.copyfileobj(content, output, length=262144)
                (staged / name).chmod(0o700)
                with (staged / name).open("rb") as binary_file:
                    hashes[name] = hashlib.file_digest(binary_file, "sha256").hexdigest()
        os.rename(staged, destination)
        launchers.mkdir(parents=True, exist_ok=True)
        for name in ("tailscale", "tailscaled"):
            (launchers / name).symlink_to(destination / name)
        receipt = {"version": VERSION, "archiveBytes": size, "archiveSha256": digest,
                   "binarySha256": hashes, "binaryBytes": {name: (destination / name).stat().st_size for name in hashes},
                   "stamps": {name: stamp(destination / name) for name in hashes}}
        with (ROOT / "installation.json").open("x") as output:
            json.dump(receipt, output, separators=(",", ":"))
        (ROOT / "installation.json").chmod(0o600)
    return "Installed official ARM64 Tailscale " + VERSION + " with publisher SHA-256 verification. Daemon stays off; sign-in is separate."


def serve():
    if not binary("tailscale") or not binary("tailscaled"):
        raise SafeError("Install both Tailscale binaries first.")
    private_directory()
    # The native terminal owns this supervisor and its daemon; Stop reaps its PRoot tree.
    if SOCKET.parent.is_symlink():
        raise SafeError("The private socket directory is a symlink; it was preserved.")
    SOCKET.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    SOCKET.parent.chmod(0o700)
    lock_path = ROOT / "daemon.lock"
    if lock_path.is_symlink():
        raise SafeError("The daemon lock is a symlink; it was preserved.")
    lock = os.open(lock_path, os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        os.close(lock)
        raise SafeError("Workbench's private daemon is already owned by another terminal.") from None
    os.umask(0o077)
    for path in (STATE, SOCKET):
        if path.is_symlink():
            raise SafeError("A private Tailscale state/socket path is a symlink; it was preserved.")
    if STATE.exists():
        if not STATE.is_file():
            raise SafeError("The private state path is not a regular file; it was preserved.")
        STATE.chmod(0o600)
    if SOCKET.exists():
        if not stat.S_ISSOCK(SOCKET.stat().st_mode):
            raise SafeError("The private socket path is not a socket; it was preserved.")
        try:
            probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            probe.settimeout(2)
            probe.connect(str(SOCKET))
        except ConnectionRefusedError:
            SOCKET.unlink()  # stale, no listener, and our exclusive lock is held
        except OSError:
            raise SafeError("The private socket could not be verified; it was preserved.") from None
        else:
            raise SafeError("A daemon already answers on Workbench's private socket.")
        finally:
            probe.close()
    probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        probe.bind(("127.0.0.1", 1055))
    except OSError:
        raise SafeError("Loopback proxy port 1055 is in use. The other process was not stopped.") from None
    finally:
        probe.close()
    print("Workbench Tailscale: foreground userspace proxy only (127.0.0.1:1055).\nBack keeps this native terminal running; Stop ends only this daemon. Sign-in is separate.", flush=True)
    args = [binary("tailscaled"), "--tun=userspace-networking", "--state=" + str(STATE), "--statedir=" + str(ROOT),
            "--socket=" + str(SOCKET), "--socks5-server=" + PROXY,
            "--outbound-http-proxy-listen=" + PROXY, "--no-logs-no-support"]
    log_path = ROOT / "daemon.log"
    rotated = ROOT / "daemon.log.1"
    for path in (log_path, rotated):
        if path.is_symlink() or (path.exists() and not path.is_file()):
            raise SafeError("A daemon log path is not a regular file; it was preserved.")
    child = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                             bufsize=0, env=dict(os.environ, GOTRACEBACK="none"))
    log = None
    try:
        log = log_path.open("ab")
        while chunk := child.stdout.read(4096):
            if log.tell() + len(chunk) > 524288:
                log.close()
                os.replace(log_path, rotated)
                log = log_path.open("ab")
            log.write(chunk)
            log.flush()
            sys.stdout.buffer.write(chunk)
            sys.stdout.buffer.flush()
        return child.wait()
    finally:
        if log is not None:
            log.close()
        if child.poll() is None:
            child.kill()
        child.wait()


def terminal(action):
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        raise SafeError("Tailscale terminal actions require a private native PTY.")
    if action == "serve":
        return serve()
    current = status()
    if not current["installed"]:
        raise SafeError("Install Tailscale first.")
    if not current["running"]:
        raise SafeError("Start Workbench's private daemon first.")
    if action == "login":
        args = [binary("tailscale"), "--socket=" + str(SOCKET), "up", "--hostname=" + HOSTNAME, "--accept-dns=false"]
    elif action == "status":
        args = [binary("tailscale"), "--socket=" + str(SOCKET), "status"]
    elif action == "proxy-shell":
        if current["backendState"] != "Running":
            raise SafeError("Connect this node before opening a proxy shell.")
        print("This shell alone uses the loopback Tailscale proxy. Exit to leave it; no global environment was changed.", flush=True)
        env = dict(os.environ, ALL_PROXY="socks5h://" + PROXY, all_proxy="socks5h://" + PROXY,
                   HTTP_PROXY="http://" + PROXY, http_proxy="http://" + PROXY,
                   HTTPS_PROXY="http://" + PROXY, https_proxy="http://" + PROXY)
        os.execve("/bin/bash", ["/bin/bash", "-i"], env)
    else:
        raise SafeError("Unknown Tailscale terminal action.")
    os.execv(args[0], args)


def main():
    try:
        if len(sys.argv) == 2:
            return terminal(sys.argv[1])
        if len(sys.argv) != 1:
            raise SafeError("Expected one terminal action or a managed status request.")
        request = json.loads(sys.stdin.buffer.read(4097))
        if request != {"op": "status"}:
            raise SafeError("Only sanitized status is available outside a private terminal.")
        print(json.dumps(dict(ok=True, **status(check_version=True)), separators=(",", ":")))
        return 0
    except SafeError as error:
        message = str(error)
    except (OSError, ValueError, TypeError, KeyError, tarfile.TarError):
        message = "Tailscale operation could not finish. Existing state was preserved; inspect the dedicated terminal."
    if len(sys.argv) > 1:
        print(message, file=sys.stderr)
    else:
        print(json.dumps({"ok": False, "error": message}, separators=(",", ":")))
    return 1


if __name__ == "__main__":
    sys.exit(main())
