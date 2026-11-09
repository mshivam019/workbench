#!/usr/bin/env python3
"""Package manager for the private Debian runtime: Debian (apt), npm/Bun globals and Python apps (pipx).

`python3 packages.py` reads one JSON request on stdin and prints one JSON result:
  {"op": "installed"}                         installed packages from every source
  {"op": "search", "source": s, "query": q}   search one source
`python3 packages.py terminal install|remove SOURCE NAME` runs the change in a terminal so
the user sees apt/npm/pipx output and prompts. Names are validated before any command runs.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
import urllib.request

HOME = Path.home()
SOURCES = ("apt", "npm", "python")
NAME = {
    "apt": re.compile(r"[a-z0-9][a-z0-9+.-]{0,127}"),
    "npm": re.compile(r"(@[a-z0-9][a-z0-9._~-]{0,63}/)?[a-z0-9][a-z0-9._~-]{0,127}"),
    "bun": re.compile(r"(@[a-z0-9][a-z0-9._~-]{0,63}/)?[a-z0-9][a-z0-9._~-]{0,127}"),
    "python": re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]{0,127}"),
}
# Packages the runtime or Tools depends on. Removing them here would break Workbench itself.
PROTECTED = {
    "apt": {"apt", "bash", "ca-certificates", "coreutils", "curl", "dash", "dpkg", "git", "openssl",
            "openssh-client", "openssh-server", "procps", "python3", "python3-minimal", "libc6", "base-files"},
    "npm": set(),
    "bun": {"@oh-my-pi/pi-coding-agent", "@opencode/cli"},
    "python": set(),
}
MAX_RESULTS = 60
LIST_AGE = 24 * 3600


class Failure(Exception):
    """A message safe to show in the UI."""


def run(args, timeout=120, accepted=(0,)):
    try:
        result = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError:
        raise Failure(args[0] + " is not installed in the runtime.") from None
    except subprocess.TimeoutExpired:
        raise Failure(args[0] + " did not finish within " + str(timeout) + " seconds.") from None
    if result.returncode not in accepted:
        raise Failure((result.stderr.strip() or result.stdout.strip() or args[0] + " failed")[-600:])
    return result.stdout


def valid(source, name):
    pattern = NAME.get(source)
    if pattern is None or not isinstance(name, str) or not pattern.fullmatch(name):
        raise Failure("Invalid package name.")
    return name


def depended_on(field_text):
    """Package names listed in dpkg Depends/Pre-Depends text, ignoring versions, alternatives' order and arch qualifiers."""
    names = set()
    for clause in field_text.split(","):
        for option in clause.split("|"):
            name = option.strip().split(" ", 1)[0].split(":", 1)[0]
            if name:
                names.add(name)
    return names


def apt_installed():
    rows = {}
    needed = set()
    output = run(["dpkg-query", "-W", "-f", "${db:Status-Status}\t${Package}\t${Version}\t${Installed-Size}\t${Priority}\t${binary:Summary}\t${Depends}, ${Pre-Depends}\n"])
    for line in output.splitlines():
        status, name, version, size, priority, summary, depends = (line.split("\t") + [""] * 7)[:7]
        if status == "installed":
            rows[name] = {"name": name, "version": version, "size": int(size) * 1024 if size.isdigit() else 0,
                          "priority": priority, "summary": summary}
            needed |= depended_on(depends) - {name}
    manual = set(run(["apt-mark", "showmanual"]).split())
    # The Debian image marks its own base as manual too; required/important packages and
    # libraries are the system, not something the user asked for.
    picked = [row for name, row in rows.items() if name in manual and row["priority"] not in ("required", "important")
              and not name.startswith("lib")]
    for row in picked:
        # Pulled in by another installed package (for example node-* by npm): hidden until the user filters.
        row.update(source="apt", protected=row["name"] in PROTECTED["apt"], dependency=row["name"] in needed)
    return sorted(picked, key=lambda row: row["name"]), len(rows)


def npm_installed():
    rows = []
    if shutil.which("npm"):
        data = json.loads(run(["npm", "ls", "-g", "--depth=0", "--json"], accepted=(0, 1)) or "{}")
        for name, info in sorted((data.get("dependencies") or {}).items()):
            if name in ("npm", "corepack"):
                continue
            rows.append({"name": name, "version": info.get("version", ""), "source": "npm", "protected": False})
    manifest = HOME / ".bun/install/global/package.json"
    if manifest.is_file():
        for name, version in sorted((json.loads(manifest.read_text()).get("dependencies") or {}).items()):
            rows.append({"name": name, "version": str(version).lstrip("^~"), "source": "bun", "protected": name in PROTECTED["bun"]})
    return rows


def python_installed():
    if not shutil.which("pipx"):
        return [], False
    data = json.loads(run(["pipx", "list", "--json"]) or "{}")
    rows = []
    for name, venv in sorted((data.get("venvs") or {}).items()):
        main = (venv.get("metadata") or {}).get("main_package") or {}
        rows.append({"name": name, "version": main.get("package_version", ""), "source": "python", "protected": False,
                     "summary": ", ".join(main.get("apps") or [])})
    return rows, True


def installed():
    apt, total = apt_installed()
    npm = npm_installed()
    python, pipx = python_installed()
    return {"op": "installed", "apt": apt, "aptTotal": total, "npm": npm, "python": python,
            "pipx": pipx, "npmAvailable": bool(shutil.which("npm")), "at": time.time()}


def http_json(url):
    request = urllib.request.Request(url, headers={"Accept": "application/json", "User-Agent": "Workbench"})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        if error.code == 404:
            return None
        raise Failure("The package registry returned HTTP " + str(error.code) + ".") from None
    except (urllib.error.URLError, TimeoutError, ValueError):
        raise Failure("Could not reach the package registry. Check the connection.") from None


def lists_stale():
    lists = Path("/var/lib/apt/lists")
    newest = max((path.stat().st_mtime for path in lists.glob("*_Packages*")), default=0)
    return time.time() - newest > LIST_AGE


def search(source, query):
    query = query.strip() if isinstance(query, str) else ""
    if not query or len(query) > 100 or any(ch.isspace() or ord(ch) < 32 for ch in query.strip()):
        raise Failure("Enter one word to search.")
    rows = []
    if source == "apt":
        if not re.fullmatch(r"[A-Za-z0-9+._-]+", query):
            raise Failure("Debian package names use letters, digits and + . - only.")
        output = run(["apt-cache", "search", "--names-only", query.lower()])
        have = {row["name"]: row for row in apt_installed_all()}
        for line in output.splitlines():
            name, _, summary = line.partition(" - ")
            rows.append({"name": name, "summary": summary, "source": "apt", "installed": name in have,
                         "version": have.get(name, {}).get("version", ""), "protected": name in PROTECTED["apt"]})
        lowered = query.lower()
        rows.sort(key=lambda row: (row["name"] != lowered, not row["name"].startswith(lowered), len(row["name"]), row["name"]))
        return {"op": "search", "source": source, "query": query, "results": rows[:MAX_RESULTS],
                "count": len(rows), "listsStale": lists_stale()}
    if source == "npm":
        data = http_json("https://registry.npmjs.org/-/v1/search?size=30&text=" + urllib.parse.quote(query)) or {}
        have = {row["name"] for row in npm_installed()}
        for item in data.get("objects", []):
            package = item.get("package") or {}
            name = package.get("name")
            if isinstance(name, str) and NAME["npm"].fullmatch(name):
                rows.append({"name": name, "version": package.get("version", ""), "summary": package.get("description") or "",
                             "source": "npm", "installed": name in have, "protected": False})
        return {"op": "search", "source": source, "query": query, "results": rows, "count": len(rows)}
    if source == "python":
        # PyPI has no search API; look the exact project up instead.
        if not NAME["python"].fullmatch(query):
            raise Failure("Enter a PyPI project name.")
        data = http_json("https://pypi.org/pypi/" + urllib.parse.quote(query) + "/json")
        python, _ = python_installed()
        have = {row["name"].lower() for row in python}
        if data:
            info = data.get("info") or {}
            name = info.get("name") or query
            rows.append({"name": name, "version": info.get("version", ""), "summary": info.get("summary") or "",
                         "source": "python", "installed": name.lower() in have, "protected": False})
        return {"op": "search", "source": source, "query": query, "results": rows, "count": len(rows), "exact": True}
    raise Failure("Unknown package source.")


def apt_installed_all():
    output = run(["dpkg-query", "-W", "-f", "${db:Status-Status}\t${Package}\t${Version}\n"])
    return [{"name": parts[1], "version": parts[2]} for parts in (line.split("\t") for line in output.splitlines())
            if len(parts) == 3 and parts[0] == "installed"]


def command(action, source, name):
    """The argv that installs or removes one package. Raises for protected or unknown requests."""
    valid(source, name)
    if action not in ("install", "remove"):
        raise Failure("Unknown package action.")
    if action == "remove" and name in PROTECTED.get(source, ()):
        raise Failure(name + " is part of the Workbench runtime or Tools and cannot be removed here.")
    if source == "apt":
        steps = []
        if action == "install" and lists_stale():
            steps.append(["apt-get", "update"])
        steps.append(["apt-get", "install", "-y", "--no-install-recommends", name] if action == "install"
                     else ["apt-get", "remove", "-y", name])
        return steps
    if source == "npm":
        return [["npm", "install", "-g", name] if action == "install" else ["npm", "uninstall", "-g", name]]
    if source == "bun":
        if action == "install":
            raise Failure("Install npm packages from the npm source.")
        return [["bun", "remove", "-g", name]]
    if source == "python":
        steps = []
        if not shutil.which("pipx"):
            if action == "remove":
                raise Failure("pipx is not installed.")
            if lists_stale():
                steps.append(["apt-get", "update"])
            steps.append(["apt-get", "install", "-y", "--no-install-recommends", "pipx"])
        steps.append(["pipx", "install", name] if action == "install" else ["pipx", "uninstall", name])
        return steps
    raise Failure("Unknown package source.")


def terminal(action, source, name):
    try:
        steps = command(action, source, name)
    except Failure as error:
        print(error, flush=True)
        return 2
    env = dict(os.environ, DEBIAN_FRONTEND="noninteractive")
    for step in steps:
        print("$ " + " ".join(step), flush=True)
        code = subprocess.call(step, env=env)
        if code != 0:
            print("\nFailed with exit " + str(code) + ". Nothing else was run.", flush=True)
            return code
    print("\nDone. Close this terminal and refresh Packages.", flush=True)
    return 0


def main(request):
    op = request.get("op")
    if op == "installed":
        return installed()
    if op == "search":
        return search(request.get("source"), request.get("query"))
    raise Failure("Unknown packages operation.")


if __name__ == "__main__":
    if len(sys.argv) == 5 and sys.argv[1] == "terminal":
        sys.exit(terminal(sys.argv[2], sys.argv[3], sys.argv[4]))
    request = {}
    try:
        request = json.load(sys.stdin)
        print(json.dumps(main(request)))
    except Failure as error:
        print(json.dumps({"op": request.get("op", ""), "source": request.get("source", ""), "error": str(error)}))
    except (OSError, ValueError) as error:
        print(json.dumps({"op": request.get("op", ""), "source": request.get("source", ""),
                          "error": "Packages could not finish: " + type(error).__name__}))
