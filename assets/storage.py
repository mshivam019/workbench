#!/usr/bin/env python3
"""Storage view for the private Debian runtime: what uses space, and safe one-tap cleanup.

`python3 storage.py` reads one JSON request on stdin and prints one JSON result:
  {"op": "scan"}                         disk totals, caches and per-project rebuildable folders
  {"op": "clean", "targets": [id, ...]}  removes targets returned by scan, then scans again

Only rebuildable data is offered: package-manager caches, ~/.cache entries, dependency and
build folders inside projects, and Workbench undo checkpoints. Every target ID is re-derived
and re-validated here, so a request can never name an arbitrary path.
"""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

HOME = Path.home()
PROJECTS = HOME / "GitHub"
# Folder names that package managers and builds recreate.
REBUILDABLE = ("node_modules", ".next", ".nuxt", ".svelte-kit", ".turbo", ".parcel-cache", ".vite",
               "dist", "build", "target", ".venv", "venv", ".gradle", ".pytest_cache", ".mypy_cache", "coverage")
CACHES = {
    "cache:apt": ("Debian package downloads", Path("/var/cache/apt/archives")),
    "cache:npm": ("npm cache", HOME / ".npm/_cacache"),
    "cache:bun": ("Bun install cache", HOME / ".bun/install/cache"),
    "cache:pnpm": ("pnpm store", HOME / ".local/share/pnpm/store"),
    "cache:pip": ("pip cache", HOME / ".cache/pip"),
}
MIN_SIZE = 1024 * 1024
DU_TIMEOUT = 300


class Failure(Exception):
    """A message safe to show in the UI."""


def size(path):
    """Bytes used on disk by `path`, not following symlinks; 0 when missing."""
    if not path.exists() or path.is_symlink():
        return 0
    try:
        output = subprocess.run(["du", "-sk", "-x", str(path)], capture_output=True, text=True, timeout=DU_TIMEOUT).stdout
        return int(output.split()[0]) * 1024 if output else 0
    except (subprocess.TimeoutExpired, ValueError, IndexError):
        return 0


def projects():
    if not PROJECTS.is_dir():
        return []
    return sorted(path for path in PROJECTS.iterdir() if path.is_dir() and not path.is_symlink())


def rebuildable(project):
    """Rebuildable folders in a project, at most four levels deep, not inside each other or .git."""
    found = []
    for root, folders, _ in os.walk(project):
        depth = Path(root).relative_to(project).parts
        keep = []
        for name in folders:
            path = Path(root) / name
            if name == ".git" or path.is_symlink():
                continue
            if name in REBUILDABLE:
                found.append(path)
            elif len(depth) < 3:
                keep.append(name)
        folders[:] = keep
    return found


def checkpoint_refs(project):
    if not (project / ".git").exists():
        return []
    result = subprocess.run(["git", "for-each-ref", "--format=%(refname)", "refs/workbench/checkpoints/"],
                            cwd=project, capture_output=True, text=True, timeout=60)
    return result.stdout.split() if result.returncode == 0 else []


def targets():
    """Every cleanable target as (id, label, path or None, kind, project)."""
    rows = [(key, label, path, "cache", "") for key, (label, path) in CACHES.items()]
    cache = HOME / ".cache"
    if cache.is_dir():
        for child in sorted(cache.iterdir()):
            if child.name != "pip" and not child.is_symlink():
                rows.append(("cache:dir:" + child.name, "~/.cache/" + child.name, child, "cache", ""))
    for project in projects():
        for path in rebuildable(project):
            relative = str(path.relative_to(project))
            rows.append(("project:" + project.name + ":" + relative, relative, path, "project", project.name))
        refs = checkpoint_refs(project)
        if refs:
            rows.append(("checkpoints:" + project.name, str(len(refs)) + " undo checkpoints", None, "checkpoints", project.name))
    return rows


def scan():
    rows = targets()
    with ThreadPoolExecutor(max_workers=4) as pool:
        sizes = list(pool.map(lambda row: size(row[2]) if row[2] is not None else 0, rows))
        project_sizes = dict(zip(projects(), pool.map(size, projects())))
    caches, by_project = [], {}
    for (key, label, path, kind, project), used in zip(rows, sizes):
        if kind == "checkpoints":
            by_project.setdefault(project, []).append({"id": key, "label": label, "size": None})
        elif used >= MIN_SIZE:
            entry = {"id": key, "label": label, "size": used}
            (caches if kind == "cache" else by_project.setdefault(project, [])).append(entry)
    disk = os.statvfs(str(HOME))
    listed = [{"name": path.name, "size": project_sizes.get(path, 0),
               "items": sorted(by_project.get(path.name, []), key=lambda item: -(item["size"] or 0))}
              for path in projects()]
    return {"op": "scan", "at": time.time(),
            "disk": {"total": disk.f_blocks * disk.f_frsize, "free": disk.f_bavail * disk.f_frsize},
            "home": size(HOME), "caches": sorted(caches, key=lambda item: -item["size"]),
            "projects": sorted(listed, key=lambda item: -item["size"])}


def clean_one(key, known):
    if key not in known:
        raise Failure("That item is no longer present. Scan again.")
    label, path, kind, project = known[key]
    if key == "cache:apt":
        subprocess.run(["apt-get", "clean"], check=True, capture_output=True, timeout=300)
    elif key == "cache:npm" and shutil.which("npm"):
        subprocess.run(["npm", "cache", "clean", "--force"], check=True, capture_output=True, timeout=300)
    elif key == "cache:pnpm" and shutil.which("pnpm"):
        subprocess.run(["pnpm", "store", "prune"], check=True, capture_output=True, timeout=600)
    elif kind == "checkpoints":
        root = PROJECTS / project
        for ref in checkpoint_refs(root):
            subprocess.run(["git", "update-ref", "-d", ref], cwd=root, check=True, capture_output=True, timeout=60)
        # Only objects nothing else references are dropped; commits, branches, stashes and reflogs keep theirs.
        subprocess.run(["git", "prune", "--expire=now"], cwd=root, check=True, capture_output=True, timeout=600)
    else:
        allowed = (HOME, Path("/var/cache/apt"))
        resolved = path.resolve()
        if path.is_symlink() or not any(resolved != base and base in resolved.parents for base in allowed):
            raise Failure(label + " is outside the runtime's cleanable folders.")
        shutil.rmtree(path)
    return label


def clean(keys):
    if not isinstance(keys, list) or not keys or not all(isinstance(key, str) for key in keys):
        raise Failure("Choose something to clean.")
    known = {key: (label, path, kind, project) for key, label, path, kind, project in targets()}
    before = os.statvfs(str(HOME))
    cleaned, failed = [], []
    for key in dict.fromkeys(keys):
        try:
            cleaned.append(clean_one(key, known))
        except (Failure, OSError, subprocess.SubprocessError) as error:
            failed.append(known.get(key, (key,))[0] + ": " + (str(error) if isinstance(error, Failure) else type(error).__name__))
    result = scan()
    freed = (result["disk"]["free"] - before.f_bavail * before.f_frsize)
    result.update(cleaned=cleaned, failed=failed, freed=max(freed, 0))
    return result


def main(request):
    op = request.get("op")
    if op == "scan":
        return scan()
    if op == "clean":
        result = clean(request.get("targets"))
        result["op"] = "scan"
        return result
    raise Failure("Unknown storage operation.")


if __name__ == "__main__":
    request = {}
    try:
        request = json.load(sys.stdin)
        print(json.dumps(main(request)))
    except Failure as error:
        print(json.dumps({"op": "scan", "error": str(error)}))
    except (OSError, ValueError) as error:
        print(json.dumps({"op": "scan", "error": "Storage could not finish: " + type(error).__name__}))
