#!/usr/bin/env python3
"""Working-tree checkpoints around agent turns, for "Undo this turn".

A checkpoint is a Git tree of the whole working tree: tracked and untracked
files, honoring .gitignore. It is built with a private copy of the index, so
the user's index, stash, branches and HEAD never change. Each tree is kept
alive by a ref under refs/workbench/checkpoints/; only the newest KEEP refs
survive. Projects that are not Git repositories get no checkpoints.
"""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
import uuid

REF_PREFIX = "refs/workbench/checkpoints/"
KEEP = 80
MAX_LISTED = 200
TIMEOUT = 60


def _git(root, *args, env=None, accepted=(0,)):
    result = subprocess.run(["git", *args], cwd=root, env=env, capture_output=True, timeout=TIMEOUT)
    if result.returncode not in accepted:
        raise subprocess.SubprocessError(result.stderr.decode(errors="replace").strip() or "git " + args[0] + " failed")
    return result.stdout


def _root(project):
    result = subprocess.run(["git", "rev-parse", "--show-toplevel"], cwd=project, capture_output=True, timeout=TIMEOUT)
    if result.returncode != 0:
        return None
    return Path(result.stdout.decode().strip())


def _tree(root):
    """The current working tree as a Git tree ID, without touching the real index."""
    git_dir = Path(_git(root, "rev-parse", "--absolute-git-dir").decode().strip())
    descriptor, index = tempfile.mkstemp(prefix="workbench-checkpoint-", dir=git_dir)
    os.close(descriptor)
    try:
        real = git_dir / "index"
        if real.exists():
            # Starting from the real index reuses its stat cache, so unchanged files are not rehashed.
            shutil.copyfile(real, index)
        else:
            os.unlink(index)
        env = dict(os.environ, GIT_INDEX_FILE=index)
        _git(root, "add", "--all", "--", ".", env=env)
        return _git(root, "write-tree", env=env).decode().strip()
    finally:
        if os.path.exists(index):
            os.unlink(index)


def snapshot(project):
    """Saves a checkpoint of the project's working tree. None when unavailable; never raises."""
    try:
        root = _root(project)
        if root is None:
            return None
        tree = _tree(root)
        _git(root, "update-ref", REF_PREFIX + "%013d-%s" % (int(time.time() * 1000), uuid.uuid4().hex[:8]), tree)
        _prune(root)
        return tree
    except (OSError, subprocess.SubprocessError, ValueError):
        return None


def _prune(root):
    refs = _git(root, "for-each-ref", "--format=%(refname)", REF_PREFIX).decode().split()
    for ref in sorted(refs)[:-KEEP]:
        _git(root, "update-ref", "-d", ref)


def _diff(root, old, new, paths=()):
    output = _git(root, "diff-tree", "-r", "-z", "--no-renames", "--name-status", old, new, "--", *paths)
    fields = output.decode(errors="surrogateescape").split("\0")
    return [{"status": fields[i], "path": fields[i + 1]} for i in range(0, len(fields) - 1, 2)]


def changed(project, before, after):
    root = _root(project)
    if root is None or before == after:
        return []
    return _diff(root, before, after)


def _entries(root, tree, paths):
    """Mode and blob ID for each of `paths` present in `tree`."""
    found = {}
    for start in range(0, len(paths), 200):
        output = _git(root, "ls-tree", "-r", "-z", "--full-tree", tree, "--", *paths[start:start + 200])
        for row in output.decode(errors="surrogateescape").split("\0"):
            if row:
                meta, name = row.split("\t", 1)
                mode, kind, blob = meta.split()
                if kind == "blob":
                    found[name] = (mode, blob)
    return found


def _inside(root, name):
    path = (root / name)
    parent = path.parent.resolve()
    if parent != root and root not in parent.parents:
        raise ValueError("Checkpoint path escapes the project: " + name)
    return path


def undo(project, before, after):
    """Restores the files a turn changed (before → after), skipping files edited since.

    Returns (restored paths, skipped paths). Commits and the index are left alone.
    """
    root = _root(project)
    if root is None:
        raise ValueError("Undo needs a Git project.")
    root = root.resolve()
    for value in (before, after):
        if not isinstance(value, str) or len(value) not in (40, 64) or any(c not in "0123456789abcdef" for c in value):
            raise ValueError("The turn checkpoint is invalid.")
        if subprocess.run(["git", "cat-file", "-e", value + "^{tree}"], cwd=root, capture_output=True, timeout=TIMEOUT).returncode != 0:
            raise ValueError("This turn's checkpoint was removed (Storage cleanup), so it cannot be undone.")
    turn = [row["path"] for row in _diff(root, before, after)]
    if not turn:
        return [], []
    current = _tree(root)
    edited = {row["path"] for row in _diff(root, after, current, turn)}
    targets = [name for name in turn if name not in edited]
    original = _entries(root, before, targets)
    restored = []
    for name in targets:
        path = _inside(root, name)
        if path.is_symlink() or path.is_file():
            path.unlink()
        elif path.is_dir():
            # A directory replaced the file during the turn; leave it for the user.
            edited.add(name)
            continue
        entry = original.get(name)
        if entry is not None:
            mode, blob = entry
            path.parent.mkdir(parents=True, exist_ok=True)
            data = _git(root, "cat-file", "blob", blob)
            if mode == "120000":
                os.symlink(data.decode(errors="surrogateescape"), path)
            else:
                path.write_bytes(data)
                os.chmod(path, 0o755 if mode == "100755" else 0o644)
        else:
            parent = path.parent
            while parent != root and parent.is_dir() and not any(parent.iterdir()):
                parent.rmdir()
                parent = parent.parent
        restored.append(name)
    return restored, sorted(edited)
