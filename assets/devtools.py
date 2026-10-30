"""Read-only local-development probes for the Run tab, run outside the command queue.

`python3 devtools.py ports [uid]` prints {"ok": true, "ports": [{"port": 5173, "address": "127.0.0.1"}]}
from /proc/net/tcp and /proc/net/tcp6, or {"ok": false} when Android denies /proc/net to the app;
the caller then falls back to probing common ports.
`python3 devtools.py scripts` (in the project directory) prints {"ok": true, "scripts": [...]} from
package.json, pyproject.toml, justfile, Taskfile.yml and Makefile.
`python3 devtools.py summary` (in the project directory) reads Run output on stdin and prints
{"ok": true, "summary": {...}} for vitest/jest, pytest, go test, cargo test and TAP output, or null.
"""
import json
import os
import re
import sys
from pathlib import Path

LISTEN = "0A"
# Workbench's own Tailscale proxy is not a dev server.
INTERNAL_PORTS = {1055}


def ipv4(hex_address):
    """/proc/net/tcp stores IPv4 addresses as one little-endian 32-bit word."""
    raw = bytes.fromhex(hex_address)[::-1]
    return ".".join(str(b) for b in raw)


def ipv6(hex_address):
    """/proc/net/tcp6 stores four little-endian 32-bit words."""
    raw = b"".join(bytes.fromhex(hex_address[i:i + 8])[::-1] for i in range(0, 32, 8))
    if raw[:12] == b"\0" * 10 + b"\xff\xff":
        return ".".join(str(b) for b in raw[12:])
    if raw == b"\0" * 16:
        return "::"
    if raw == b"\0" * 15 + b"\1":
        return "::1"
    return ":".join(raw[i:i + 2].hex() for i in range(0, 16, 2))


def reachable(address):
    """Listening on loopback or every interface, so the phone's browser can reach it."""
    return address in ("0.0.0.0", "::", "::1") or address.startswith("127.")


def listening(text, six, uid=None, ephemeral=None):
    """LISTEN sockets; `uid` keeps only this app's sockets, `ephemeral` drops OS-assigned ports (port 0 servers)."""
    found = []
    for line in text.splitlines()[1:]:
        fields = line.split()
        if len(fields) < 8 or fields[3] != LISTEN or ":" not in fields[1]:
            continue
        if uid is not None and fields[7] != str(uid):
            continue
        hex_address, hex_port = fields[1].rsplit(":", 1)
        try:
            address = ipv6(hex_address) if six else ipv4(hex_address)
            port = int(hex_port, 16)
        except ValueError:
            continue
        if ephemeral and ephemeral[0] <= port <= ephemeral[1]:
            continue
        if reachable(address) and port not in INTERNAL_PORTS:
            found.append((port, address))
    return found


def ephemeral_range():
    try:
        with open("/proc/sys/net/ipv4/ip_local_port_range", encoding="ascii") as source:
            low, high = (int(value) for value in source.read().split()[:2])
        return low, high
    except (OSError, ValueError):
        return 32768, 60999


def ports(uid=None):
    seen = {}
    readable = False
    ephemeral = ephemeral_range()
    for path, six in (("/proc/net/tcp", False), ("/proc/net/tcp6", True)):
        try:
            with open(path, encoding="ascii", errors="replace") as source:
                text = source.read()
        except OSError:
            continue
        readable = True
        for port, address in listening(text, six, uid, ephemeral):
            # Prefer an IPv4-reachable address, which 127.0.0.1 URLs can open.
            if port not in seen or seen[port] == "::1":
                seen[port] = "127.0.0.1" if address != "::1" else "::1"
    if not readable:
        return {"ok": False}
    return {"ok": True, "ports": [{"port": port, "address": seen[port]} for port in sorted(seen)]}


# ---- project scripts ----

SERVER_NAMES = re.compile(r"(?i)^(dev|start|serve|preview|watch|storybook)([:._-].*)?$")
SAFE_NAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9:._-]*$")
PER_SOURCE = 12


def script(label, command, name):
    return {"label": label, "command": command, "server": bool(SERVER_NAMES.match(name))}


def read_text(root, *names):
    for name in names:
        try:
            return (root / name).read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
    return None


def package_scripts(root):
    raw = read_text(root, "package.json")
    if raw is None:
        return []
    try:
        scripts = json.loads(raw).get("scripts")
    except (ValueError, AttributeError):
        return []
    if not isinstance(scripts, dict):
        return []
    if (root / "pnpm-lock.yaml").is_file():
        manager = "pnpm"
    elif (root / "bun.lock").is_file() or (root / "bun.lockb").is_file():
        manager = "bun"
    elif (root / "yarn.lock").is_file():
        manager = "yarn"
    else:
        manager = "npm"
    return [script(name, f"{manager} run {name}", name) for name in scripts if SAFE_NAME.match(name)]


def pyproject_scripts(root):
    raw = read_text(root, "pyproject.toml")
    if raw is None:
        return []
    try:
        import tomllib
        data = tomllib.loads(raw)
    except (ImportError, ValueError):
        return []
    tool = data.get("tool") if isinstance(data.get("tool"), dict) else {}

    def table(value, *path):
        for key in path:
            value = value.get(key) if isinstance(value, dict) else None
        return value if isinstance(value, dict) else {}

    if (root / "uv.lock").is_file():
        runner = "uv run"
    elif (root / "poetry.lock").is_file():
        runner = "poetry run"
    elif (root / "pdm.lock").is_file():
        runner = "pdm run"
    else:
        runner = ""
    sources = (
        (table(data, "project", "scripts"), runner),
        (table(tool, "poetry", "scripts"), "poetry run"),
        (table(tool, "pdm", "scripts"), "pdm run"),
        (table(tool, "poe", "tasks"), "poe"),
        (table(tool, "hatch", "envs", "default", "scripts"), "hatch run"),
    )
    found = []
    for names, prefix in sources:
        for name in list(names)[:PER_SOURCE]:
            if SAFE_NAME.match(name) and not name.startswith("_"):
                found.append(script(name, f"{prefix} {name}".strip(), name))
    return found


JUST_RECIPE = re.compile(r"^@?([A-Za-z0-9][A-Za-z0-9_-]*)((?:\s+[^:]*)?):(?!=)")
JUST_KEYWORDS = {"set", "alias", "export", "import", "mod", "if", "else"}


def just_recipes(root):
    raw = read_text(root, "justfile", "Justfile", ".justfile")
    if raw is None:
        return []
    found = []
    private = False
    for line in raw.splitlines():
        if not line or line[0].isspace() or line.startswith("#"):
            continue
        if line.startswith("["):
            private = private or "private" in line
            continue
        match = JUST_RECIPE.match(line)
        if match and match.group(1) not in JUST_KEYWORDS and ":=" not in line.split(":", 1)[0]:
            name, params = match.group(1), match.group(2).split()
            # Recipes needing arguments cannot run from a tap.
            runnable = all("=" in p or p.startswith("*") for p in params)
            if runnable and not private and name not in [s["command"][5:] for s in found]:
                found.append(script(f"just {name}", f"just {name}", name))
        private = False
    return found[:PER_SOURCE]


TASK_KEY = re.compile(r"^(\s+)([A-Za-z0-9][A-Za-z0-9:_.-]*)\s*:")


def taskfile_tasks(root):
    raw = read_text(root, "Taskfile.yml", "Taskfile.yaml", "taskfile.yml", "taskfile.yaml")
    if raw is None:
        return []
    names, internal = [], set()
    inside = False
    indent = None
    current = None
    for line in raw.splitlines():
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if not line[0].isspace():
            inside = line.rstrip() == "tasks:"
            indent = current = None
            continue
        if not inside:
            continue
        match = TASK_KEY.match(line)
        width = len(line) - len(line.lstrip())
        if match and (indent is None or width == indent):
            indent = width
            current = match.group(2)
            names.append(current)
        elif current and width > (indent or 0) and re.match(r"^\s+internal:\s*true\s*$", line):
            internal.add(current)
    return [script(f"task {name}", f"task {name}", name) for name in names if name not in internal][:PER_SOURCE]


MAKE_TARGET = re.compile(r"(?m)^([A-Za-z0-9][A-Za-z0-9_.-]*):(?!=)")


def make_targets(root):
    raw = read_text(root, "GNUmakefile", "makefile", "Makefile")
    if raw is None:
        return []
    names = list(dict.fromkeys(MAKE_TARGET.findall(raw)))[:PER_SOURCE]
    return [script(f"make {name}", f"make {name}", name) for name in names]


def scripts(root):
    found, commands = [], set()
    for source in (package_scripts, pyproject_scripts, just_recipes, taskfile_tasks, make_targets):
        for item in source(root):
            if item["command"] not in commands:
                commands.add(item["command"])
                found.append(item)
    return {"ok": True, "scripts": found}


# ---- test summaries ----

ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*\x07")
COUNT = re.compile(r"(\d+) (passed|failed|skipped|todo|errors?|xfailed|xpassed|ignored|pending)")
SOURCE_REF = re.compile(r"(?:^|[\s(\u276f>])((?:/|\./)?[\w@.+-]+(?:/[\w@.+-]+)*\.[A-Za-z]{1,5}):(\d+)(?::\d+)?")
MAX_FAILURES = 20


def counts(text):
    found = {}
    for number, kind in COUNT.findall(text):
        kind = {"error": "failed", "errors": "failed", "todo": "skipped", "ignored": "skipped",
                "pending": "skipped", "xfailed": "skipped", "xpassed": "passed"}.get(kind, kind)
        found[kind] = found.get(kind, 0) + int(number)
    return found


def add(total, more):
    for key, value in more.items():
        total[key] = total.get(key, 0) + value


def vitest_jest(lines):
    total, framework = {}, None
    for line in lines:
        vitest = re.match(r"^\s*Tests\s{2,}(.*\d.*)\(\d+\)\s*$", line)
        jest = re.match(r"^Tests:\s+(.*)\d+ total\s*$", line)
        if vitest:
            framework = framework or "vitest"
            add(total, counts(vitest.group(1)))
        elif jest:
            framework = framework or "jest"
            add(total, counts(jest.group(1)))
    if not framework:
        return None
    failing = []
    for line in lines:
        match = re.match(r"^\s*FAIL\s+(\S+)", line)
        if match:
            failing.append((match.group(1), None))
    return framework, total, failing + stack_refs(lines, {path for path, _ in failing})


PYTEST_TOTAL = re.compile(r"^(?:=+ )?((?:\d+ \w+(?:, )?)+) in [\d.]+s(?: \([^)]*\))?(?: =+)?$")


def pytest(lines):
    total = None
    for line in lines:
        match = PYTEST_TOTAL.match(line.strip())
        if match:
            total = counts(match.group(1))
    if total is None:
        return None
    failing = []
    for line in lines:
        match = re.match(r"^(?:FAILED|ERROR) ([^\s:]+\.py)(?:::|\s|$)", line)
        if match:
            failing.append((match.group(1), None))
    refs = []
    for line in lines:
        match = re.match(r"^([^\s:]+\.py):(\d+): ", line)
        if match and match.group(1) in {path for path, _ in failing}:
            refs.append((match.group(1), int(match.group(2))))
    return "pytest", total, failing + refs


def go_module(root):
    raw = read_text(root, "go.mod") or ""
    match = re.search(r"(?m)^module\s+(\S+)", raw)
    return match.group(1) if match else None


def go_test(lines, root):
    passed = failed = skipped = 0
    packages_ok = packages_failed = 0
    seen = False
    module = go_module(root)
    pending, failing = [], []
    for line in lines:
        if line.startswith("--- FAIL:"):
            failed += 1
            seen = True
        elif line.startswith("--- PASS:"):
            passed += 1
            seen = True
        elif line.startswith("--- SKIP:"):
            skipped += 1
            seen = True
        ref = re.match(r"^\s+([\w.-]+_test\.go):(\d+):", line)
        if ref:
            pending.append((ref.group(1), int(ref.group(2))))
        package = re.match(r"^(ok|FAIL)\s+(\S+)\s+(?:[\d.]+s|\(cached\)|\[)", line)
        if package:
            seen = True
            if package.group(1) == "ok":
                packages_ok += 1
            else:
                packages_failed += 1
                name = package.group(2)
                folder = name[len(module) + 1:] if module and name.startswith(module + "/") else ""
                failing += [((folder + "/" if folder else "") + file, number) for file, number in pending]
            pending = []
    if not seen:
        return None
    if passed or failed or skipped:
        total = {"passed": passed, "failed": failed, "skipped": skipped}
    else:
        total = {"passed": packages_ok, "failed": packages_failed, "unit": "packages"}
    return "go test", total, failing


def cargo_test(lines):
    total, seen = {}, False
    for line in lines:
        match = re.match(r"^test result: \w+\. (.*?); finished in", line)
        if match:
            seen = True
            add(total, counts(match.group(1)))
    if not seen:
        return None
    failing = []
    for line in lines:
        match = re.search(r"panicked at (?:'.*', )?([^\s:']+\.rs):(\d+):\d+", line)
        if match:
            failing.append((match.group(1), int(match.group(2))))
    return "cargo test", total, failing


def tap(lines):
    total = {}
    for line in lines:
        match = re.match(r"^# (pass|fail|skipped|todo) (\d+)$", line.strip())
        if match:
            kind = {"pass": "passed", "fail": "failed", "skipped": "skipped", "todo": "skipped"}[match.group(1)]
            total[kind] = total.get(kind, 0) + int(match.group(2))
    if not total:
        return None
    failing = []
    for line in lines:
        match = re.match(r"^\s*location: '(.+?):(\d+):\d+'", line)
        if match:
            failing.append((match.group(1), int(match.group(2))))
    return "node test", total, failing


def stack_refs(lines, paths):
    """Line numbers for files already known to fail, from stack frames like `❯ src/a.test.ts:5:13`."""
    refs = []
    for line in lines:
        for path, number in SOURCE_REF.findall(line):
            if path in paths or any(path.endswith("/" + known) for known in paths):
                refs.append((path, int(number)))
    return refs


def project_file(root, path):
    """A path relative to the project, only for existing files inside it."""
    try:
        resolved = (root / path).resolve()
        relative = resolved.relative_to(root.resolve())
    except (OSError, ValueError):
        return None
    return str(relative) if resolved.is_file() else None


def summarize(text, root):
    lines = ANSI.sub("", text).replace("\r\n", "\n").replace("\r", "\n").split("\n")
    for parser in (cargo_test, pytest, vitest_jest, lambda found: go_test(found, root), tap):
        result = parser(lines)
        if result:
            break
    else:
        return None
    framework, total, refs = result
    failures, index = [], {}
    for path, number in refs:
        relative = project_file(root, path)
        if relative is None:
            continue
        if relative in index:
            if number and not failures[index[relative]].get("line"):
                failures[index[relative]]["line"] = number
            continue
        if len(failures) >= MAX_FAILURES:
            continue
        index[relative] = len(failures)
        failures.append({"path": relative, **({"line": number} if number else {})})
    unit = total.pop("unit", "tests")
    parts = [f"{total[key]} {key}" for key in ("failed", "passed", "skipped") if total.get(key)]
    label = " · ".join(parts) or "No " + unit
    if unit != "tests":
        label += " " + unit
    return {"framework": framework, "passed": total.get("passed", 0), "failed": total.get("failed", 0),
            "skipped": total.get("skipped", 0), "unit": unit, "label": f"{framework}: {label}", "failures": failures}


def main():
    op = sys.argv[1] if len(sys.argv) > 1 else ""
    if op == "ports":
        uid = sys.argv[2] if len(sys.argv) > 2 and sys.argv[2].isdigit() else None
        print(json.dumps(ports(uid)))
        return 0
    if op == "scripts":
        print(json.dumps(scripts(Path(os.getcwd()))))
        return 0
    if op == "summary":
        text = sys.stdin.buffer.read().decode("utf-8", errors="replace")
        print(json.dumps({"ok": True, "summary": summarize(text, Path(os.getcwd()))}))
        return 0
    print(json.dumps({"ok": False, "error": "unknown operation"}))
    return 2


if __name__ == "__main__":
    sys.exit(main())
