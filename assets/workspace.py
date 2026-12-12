"""Workspace operations. Input is one JSON request on stdin; output is one JSON value."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import stat
import tempfile
import time
import uuid
from contextlib import contextmanager


def run(args, cwd=None, accepted=(0,), input=None, env=None):
    result = subprocess.run(args, cwd=cwd, input=input, capture_output=True, env=env)
    if result.returncode not in accepted:
        raise RuntimeError(result.stderr.decode(errors="replace").strip() or result.stdout.decode(errors="replace").strip() or f"Command failed: {args[0]} ({result.returncode})")
    return result.stdout


def text(args, cwd=None, accepted=(0,)):
    return run(args, cwd, accepted).decode(errors="replace").strip()


def repository(path):
    return Path(text(["git", "-C", str(Path(path).expanduser()), "rev-parse", "--show-toplevel"]))


def relative(root, name):
    path = root / name
    if Path(name).is_absolute() or ".." in Path(name).parts or not path.resolve().is_relative_to(root.resolve()):
        raise ValueError("Select a path inside the current repository.")
    return path


def changes(root):
    raw = run(["git", "status", "--porcelain=v1", "-z", "--untracked-files=normal"], root).decode(errors="replace").split("\0")
    staged, unstaged = [], []
    index = 0
    while index < len(raw) and raw[index]:
        item = raw[index]
        index += 1
        code, name = item[:2], item[3:]
        paths = [name]
        if "R" in code or "C" in code:
            paths.append(raw[index])
            index += 1
        row = {"path": name, "paths": paths, "status": code}
        if code[0] not in (" ", "?"):
            staged.append(row)
        if code[1] != " ":
            unstaged.append(row)
    branch = text(["git", "symbolic-ref", "--short", "-q", "HEAD"], root, (0, 1))
    remotes = text(["git", "remote"], root).splitlines()
    return {"staged": staged, "unstaged": unstaged, "branch": branch or text(["git", "rev-parse", "--short", "HEAD"], root),
            "detached": not branch, "remotes": remotes, **remote_state(root, branch, remotes)}


def parse_ahead_behind(output):
    """`git rev-list --left-right --count @{upstream}...HEAD` prints "<behind> <ahead>"."""
    parts = output.split()
    if len(parts) != 2 or not all(part.isdigit() for part in parts):
        raise ValueError("Unexpected ahead/behind count: " + output.strip())
    return {"behind": int(parts[0]), "ahead": int(parts[1])}


def remote_state(root, branch, remotes):
    """Local tracking refs only; a refresh never contacts the remote."""
    state = {"upstream": "", "upstreamGone": False, "ahead": 0, "behind": 0, "remote": "", "remoteUrl": "", "remoteBranch": branch, "defaultBranch": ""}
    if branch:
        line = text(["git", "for-each-ref", "--format=%(upstream:short)%00%(upstream:remotename)%00%(upstream:remoteref)%00%(upstream:track)", "refs/heads/" + branch], root)
        upstream, remote, remote_ref, track = (line.split("\0") + [""] * 4)[:4]
        if upstream and remote in remotes:
            state.update(upstream=upstream, remote=remote, remoteBranch=remote_ref.removeprefix("refs/heads/") or branch)
            if track == "[gone]":
                state["upstreamGone"] = True
            else:
                state.update(parse_ahead_behind(text(["git", "rev-list", "--left-right", "--count", "@{upstream}...HEAD"], root)))
    if not state["remote"]:
        state["remote"] = "origin" if "origin" in remotes else remotes[0] if len(remotes) == 1 else ""
    if state["remote"]:
        state["remoteUrl"] = redact_url(text(["git", "remote", "get-url", "--push", "--", state["remote"]], root, (0, 2, 128)))
        head = text(["git", "symbolic-ref", "--short", "-q", "refs/remotes/" + state["remote"] + "/HEAD"], root, (0, 1, 128))
        state["defaultBranch"] = head.removeprefix(state["remote"] + "/") if head.startswith(state["remote"] + "/") else ""
    return state


def redact_url(url):
    """Show where a push goes without echoing tokens embedded in the remote URL."""
    match = re.match(r"([A-Za-z][A-Za-z0-9+.-]*://)([^/@]*)@(.*)", url, re.S)
    if not match:
        return url
    scheme, userinfo, rest = match.groups()
    if scheme.lower().startswith("http"):
        userinfo = "***"
    elif ":" in userinfo:
        userinfo = userinfo.split(":", 1)[0] + ":***"
    return scheme + userinfo + "@" + rest


NETWORK_ENV = {"GIT_TERMINAL_PROMPT": "0", "GIT_ASKPASS": "/bin/false", "SSH_ASKPASS": "/bin/false", "GCM_INTERACTIVE": "never"}


def git_network(root, args):
    """Non-interactive fetch/push. GitHub HTTPS falls back to GitHub CLI's credential helper after configured helpers."""
    helper = ["-c", "credential.https://github.com.helper=!gh auth git-credential"] if shutil.which("gh") else []
    return run(["git", *helper, *args], root, env=dict(os.environ, **NETWORK_ENV)).decode(errors="replace").strip()


def git_remote(root, request):
    state = changes(root)
    if state["detached"]:
        raise ValueError("Switch to a branch before fetching or pushing.")
    if not state["remote"]:
        raise ValueError("No remote to use. With several remotes and no upstream, use the terminal.")
    if request["op"] == "fetch":
        git_network(root, ["fetch", "--no-recurse-submodules", "--", state["remote"]])
        return {"output": "Fetched " + state["remote"] + ".", "changes": changes(root)}
    # The user confirmed one destination; never push elsewhere if the branch, remote or URL changed since.
    confirmed = tuple(request.get(key) for key in ("remote", "remoteUrl", "branch", "remoteBranch"))
    if confirmed != (state["remote"], state["remoteUrl"], state["branch"], state["remoteBranch"]):
        raise ValueError("The push destination changed. Review it again; nothing was pushed.")
    set_upstream = not state["upstream"] or state["upstreamGone"]
    refspec = "HEAD:refs/heads/" + git_ref_name(state["remoteBranch"], "branch")
    git_network(root, ["push", *(["--set-upstream"] if set_upstream else []), "--", state["remote"], refspec])
    return {"output": "Pushed " + state["branch"] + " to " + state["remote"] + "/" + state["remoteBranch"] + ".", "changes": changes(root)}


def gh(root, args, input=None):
    env = dict(os.environ, GH_PROMPT_DISABLED="1", GH_NO_UPDATE_NOTIFIER="1", NO_COLOR="1", **NETWORK_ENV)
    try:
        return subprocess.run(["gh", *args], cwd=root, input=input, capture_output=True, timeout=45, env=env)
    except (OSError, subprocess.TimeoutExpired):
        return None


def check_summary(rollup):
    summary = {"passed": 0, "failed": 0, "pending": 0}
    for item in rollup if isinstance(rollup, list) else []:
        if not isinstance(item, dict):
            continue
        result = (item.get("conclusion") or item.get("state") or "").upper()
        if item.get("status") and item["status"].upper() != "COMPLETED" or result in ("", "PENDING", "EXPECTED", "QUEUED", "IN_PROGRESS"):
            summary["pending"] += 1
        elif result in ("SUCCESS", "NEUTRAL", "SKIPPED"):
            summary["passed"] += 1
        else:
            summary["failed"] += 1
    return summary


def pr_status(root):
    branch = text(["git", "symbolic-ref", "--short", "-q", "HEAD"], root, (0, 1))
    result = {"branch": branch, "at": time.time(), "state": "unavailable", "message": "", "pr": None}
    if not branch:
        return {**result, "message": "Switch to a branch."}
    if not shutil.which("gh"):
        return {**result, "message": "Install GitHub CLI in Tools."}
    auth = gh(root, ["auth", "status", "--hostname", "github.com"])
    if auth is None or auth.returncode:
        return {**result, "state": "signed-out", "message": GITHUB_AUTH_HELP}
    view = gh(root, ["pr", "view", "--json", "number,title,state,url,statusCheckRollup"])
    if view is None:
        return {**result, "message": "GitHub could not be reached."}
    if view.returncode:
        # gh's diagnostics can echo remote URLs; report only the recognized case.
        if b"no pull requests found" in view.stderr.lower() or b"no open pull requests" in view.stderr.lower():
            subject = text(["git", "log", "-1", "--format=%s"], root, (0, 128))
            return {**result, "state": "none", "suggestedTitle": subject}
        return {**result, "message": "Pull request status is unavailable for this repository."}
    try:
        data = json.loads(view.stdout)
        pr = {"number": int(data["number"]), "title": str(data["title"]), "state": str(data["state"]), "url": str(data["url"]),
              "checks": check_summary(data.get("statusCheckRollup"))}
    except (ValueError, KeyError, TypeError):
        return {**result, "message": "GitHub returned an unreadable pull request."}
    return {**result, "state": "open" if pr["state"] == "OPEN" else pr["state"].lower(), "pr": pr}


def pr_create(root, request):
    title, body = request.get("title"), request.get("body", "")
    if not isinstance(title, str) or not title.strip() or len(title) > 256 or any(ord(c) < 32 or ord(c) == 127 for c in title):
        raise ValueError("Enter a one-line pull request title.")
    if not isinstance(body, str) or len(body) > 65536 or "\0" in body:
        raise ValueError("The description must be text up to 64 KiB.")
    state = changes(root)
    if state["detached"]:
        raise ValueError("Switch to a branch before creating a pull request.")
    if not state["upstream"] or state["upstreamGone"] or state["ahead"]:
        raise ValueError("Push this branch before creating a pull request.")
    if not shutil.which("gh"):
        raise ValueError("Install GitHub CLI in Tools.")
    repo = gh(root, ["repo", "view", "--json", "defaultBranchRef", "--jq", ".defaultBranchRef.name"])
    base = repo.stdout.decode(errors="replace").strip() if repo is not None and not repo.returncode else ""
    if not base:
        raise RuntimeError("GitHub did not report this repository's default branch. " + GITHUB_AUTH_HELP)
    if state["remoteBranch"] == base:
        raise ValueError("This is the default branch. Create a branch for the pull request.")
    created = gh(root, ["pr", "create", "--base=" + base, "--head=" + state["remoteBranch"], "--title=" + title.strip(), "--body-file", "-"], body.encode())
    if created is None:
        raise RuntimeError("GitHub could not be reached. No pull request was created.")
    if created.returncode:
        detail = created.stderr.decode(errors="replace").lower()
        if "already exists" in detail:
            raise ValueError("A pull request already exists for this branch.")
        if "no commits between" in detail:
            raise ValueError("This branch has no commits that are not already on " + base + ".")
        raise RuntimeError("GitHub did not create the pull request. " + GITHUB_AUTH_HELP)
    url = created.stdout.decode(errors="replace").strip().splitlines()
    return {**pr_status(root), "output": "Created pull request " + (url[-1] if url else "") + "."}


def diff_command(root, name, staged):
    """Canonical bytes for both display and hunk patches, independent of prefix/textconv configuration."""
    return run(["git", "diff", "--no-ext-diff", "--no-color", "--no-textconv", "--src-prefix=a/", "--dst-prefix=b/",
                *(["--cached"] if staged else []), "--", name], root)


def split_hunks(diff):
    """(header, hunks) for a plain one-file modification; hunks is empty when partial staging is unsafe."""
    parts = diff.split(b"\n")
    lines = [line + b"\n" for line in parts[:-1]] + ([parts[-1]] if parts[-1] else [])
    start = next((n for n, line in enumerate(lines) if line.startswith(b"@@ -")), len(lines))
    header, hunks = lines[:start], []
    # Renames, mode changes, creations, deletions, binaries and conflicts carry meaning outside any one hunk.
    expected = (b"diff --git ", b"index ", b"--- ", b"+++ ")
    if start == len(lines) or len(header) != 4 or not all(line.startswith(prefix) for line, prefix in zip(header, expected)):
        return header, []
    for line in lines[start:]:
        if line.startswith(b"@@ -"):
            hunks.append([])
        hunks[-1].append(line)
    return header, [b"".join(hunk) for hunk in hunks]


def hunk_ids(diff):
    return [hashlib.sha256(hunk).hexdigest() for hunk in split_hunks(diff)[1]]


def apply_hunk(root, request):
    name, staged, index, ident = request.get("path"), request["op"] == "unstage-hunk", request.get("hunk"), request.get("id")
    if not isinstance(name, str) or type(index) is not int or not isinstance(ident, str):
        raise ValueError("Select a hunk in the diff.")
    relative(root, name)
    if subprocess.run(["git", "ls-files", "--error-unmatch", "--", name], cwd=root, capture_output=True).returncode:
        raise ValueError("Stage new files as a whole.")
    header, hunks = split_hunks(diff_command(root, name, staged))
    if not 0 <= index < len(hunks) or hashlib.sha256(hunks[index]).hexdigest() != ident:
        raise ValueError("This diff is out of date. Reload it and try again; nothing was " + ("unstaged." if staged else "staged."))
    try:
        run(["git", "apply", "--cached", "--whitespace=nowarn", *(["--reverse"] if staged else []), "-"], root, input=b"".join(header) + hunks[index])
    except RuntimeError:
        raise ValueError("This hunk no longer applies to the index. Reload the diff and try again.") from None
    return {"changes": changes(root), "fileDiff": file_diff(root, {"path": name, "staged": staged})}


def file_diff(root, request):
    name = request["path"]
    paths = request.get("paths", [name])
    if not isinstance(paths, list) or not paths or name not in paths:
        raise ValueError("Select the changed file and both rename paths.")
    for endpoint in paths:
        relative(root, endpoint)
    path = relative(root, name)
    staged = bool(request.get("staged"))
    tracked = subprocess.run(["git", "ls-files", "--error-unmatch", "--", name], cwd=root, capture_output=True).returncode == 0
    ids = []
    if not staged and not tracked and path.is_file():
        diff = run(["git", "diff", "--no-index", "--no-ext-diff", "--no-color", "--", "/dev/null", str(path)], root, (0, 1))
    elif len(paths) == 1:
        diff = diff_command(root, name, staged)
        ids = hunk_ids(diff)
    else:
        diff = run(["git", "diff", "--no-ext-diff", "--no-color", *(["--cached"] if staged else []), "--", *paths], root)
        if b"\n@@" not in diff and b"similarity index 100%\n" in diff and b"rename from " in diff:
            # A pure rename has identical text on both sides, not additions/removals.
            baseline = name if staged else next(endpoint for endpoint in paths if endpoint != name)
            content = run(["git", "show", ":" + baseline], root)
            if content and b"\0" not in content:
                lines = content.split(b"\n")
                if not lines[-1]:
                    lines.pop()
                count = str(len(lines)).encode()
                diff += b"@@ -1," + count + b" +1," + count + b" @@\n"
                diff += b"".join(b" " + line + b"\n" for line in lines)
    return {"path": name, "paths": paths, "diff": diff.decode(errors="replace"), "staged": staged, "hunkIds": ids, "at": time.time()}


def git_ref_name(value, kind):
    if not isinstance(value, str) or not value or value.startswith("-") or value == "HEAD" or any(ord(c) < 32 or ord(c) == 127 for c in value):
        raise ValueError("Enter a valid " + kind + " name, not an option.")
    run(["git", "check-ref-format", "refs/" + ("heads/" if kind == "branch" else "tags/") + value])
    return value


def git_branches(root):
    current = text(["git", "symbolic-ref", "--short", "-q", "HEAD"], root, (0, 1))
    listing = text(["git", "for-each-ref", "--sort=refname", "--format=%(refname:strip=2)%00%(upstream:short)", "refs/heads/"], root)
    rows = []
    for line in listing.splitlines():
        name, upstream = line.split("\0", 1)
        rows.append({"name": name, "current": name == current, "upstream": upstream})
    tags = text(["git", "for-each-ref", "--sort=refname", "--format=%(refname:strip=2)", "refs/tags/"], root).splitlines()
    return {"branches": rows, "tags": tags, "branch": current, "detached": not bool(current)}


def require_clean_git_tree(root):
    # Do not carry work to another branch or rely on a user's auto-stash config.
    if run(["git", "status", "--porcelain=v1", "-z", "--untracked-files=all"], root):
        raise ValueError("Commit or move uncommitted, staged and untracked files before this action. Nothing was stashed, discarded or reset.")


def git_shortcut(root, request):
    op = request["op"]
    require_clean_git_tree(root)
    if op == "switch":
        branch = git_ref_name(request.get("branch"), "branch")
        create = request.get("create")
        if type(create) is not bool:
            raise ValueError("Choose explicitly whether to switch to an existing branch or create a new branch.")
        if create:
            args = ["git", "switch", "--no-guess", "--create", branch]
        else:
            run(["git", "show-ref", "--verify", "--quiet", "refs/heads/" + branch], root)
            args = ["git", "switch", "--no-guess", "--", branch]
        run(args, root)
        output = ("Created and switched to " if create else "Switched to ") + branch + "."
    elif op == "checkout":
        if request.get("detached") is not True:
            raise ValueError("Confirm detached HEAD checkout explicitly.")
        revision = request.get("revision")
        if not isinstance(revision, str) or not revision or revision.startswith("-") or any(ord(c) < 32 or ord(c) == 127 for c in revision):
            raise ValueError("Enter a commit ID or an existing tag, not an option.")
        tag = "refs/tags/" + git_ref_name(revision, "tag")
        commit = text(["git", "rev-parse", "--verify", "--quiet", "--end-of-options", tag + "^{commit}"], root, (0, 1))
        if not commit:
            if not re.fullmatch(r"[0-9a-fA-F]{4,64}", revision):
                raise ValueError("Choose an existing tag or a commit ID. Branch names and revision expressions are not detached-checkout targets.")
            commit = text(["git", "rev-parse", "--verify", "--end-of-options", revision + "^{commit}"], root)
        run(["git", "switch", "--detach", "--", commit], root)
        output = "Checked out " + revision + " in detached HEAD. Switch to or create a branch before committing."
    else:
        if not text(["git", "symbolic-ref", "--short", "-q", "HEAD"], root, (0, 1)):
            raise ValueError("Switch to a branch before pulling its configured upstream.")
        env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GIT_ASKPASS="/bin/false", SSH_ASKPASS="/bin/false", GCM_INTERACTIVE="never")
        args = ["git", "-c", "merge.autoStash=false", "-c", "rebase.autoStash=false", "pull", "--ff-only", "--no-rebase", "--no-autostash", "--no-recurse-submodules"]
        output = run(args, root, env=env).decode(errors="replace").strip() or "Fast-forward-only pull completed."
    return {"output": output, "changes": changes(root)}


@contextmanager
def editor_parent(root, name, create=False):
    """Resolve legitimate internal links, then anchor every directory without following links."""
    root = Path(os.path.abspath(root))
    selected = relative(root, name)
    path = selected.parent.resolve(strict=True) / selected.name if create else selected.resolve(strict=True)
    if not path.is_relative_to(root):
        raise ValueError("Select a path inside the current repository.")
    directory = os.open("/", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        for part in path.parent.parts[1:]:
            child = os.open(part, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=directory)
            os.close(directory)
            directory = child
        yield directory, path.name
    finally:
        os.close(directory)


@contextmanager
def editor_source(directory, name):
    descriptor = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
    try:
        if not stat.S_ISREG(os.fstat(descriptor).st_mode):
            raise ValueError("Open an ordinary text file, not a device, socket or pipe.")
        yield descriptor
    finally:
        os.close(descriptor)


def editor_bytes(descriptor):
    os.lseek(descriptor, 0, os.SEEK_SET)
    data = bytearray()
    while len(data) <= 262144:
        chunk = os.read(descriptor, 262145 - len(data))
        if not chunk:
            break
        data.extend(chunk)
    if len(data) > 262144:
        raise ValueError("File exceeds the 256 KiB editor limit. Open it in the terminal.")
    if b"\0" in data:
        raise ValueError("This is a binary file, not a text file.")
    data.decode("utf-8")
    return bytes(data)


def file_result(name, data, **extra):
    return {"path": name, "content": data.decode("utf-8"), "revision": hashlib.sha256(data).hexdigest(), **extra}


def well_formed_project_path(value):
    """Absolute plain spelling. Relative or JSON-escaped text (\\/root\\/...) would otherwise resolve under the cwd."""
    if not isinstance(value, str) or not value.startswith("/") or "\\" in value or any(ord(c) < 32 or ord(c) == 127 for c in value):
        return False
    parts = value.rstrip("/")[1:].split("/")
    return value.rstrip("/") != "" and all(part not in ("", ".", "..") for part in parts)


def require_project_directory(path):
    home = Path.home().resolve()
    system = ("/bin", "/boot", "/dev", "/etc", "/lib", "/lib64", "/proc", "/run", "/sbin", "/sys", "/usr", "/var")
    private = any(path.is_relative_to(base) and path.relative_to(base).parts and path.relative_to(base).parts[0].startswith(".") for base in (home, Path("/root")))
    if path in (Path("/"), Path("/root"), home) or any(path == Path(p) or path.is_relative_to(p) for p in system) or private or ".git" in path.parts:
        raise ValueError("Choose a dedicated project folder, not the runtime root, home, system or configuration directories.")


GITHUB_AUTH_HELP = "Sign in to GitHub CLI on this phone with gh auth login --hostname github.com. For private or organization repositories, grant this account repository access and authorize organization SSO if required."


def github_api(endpoint):
    """Keep credentials and untrusted CLI diagnostics out of workspace responses."""
    try:
        result = subprocess.run(
            ["gh", "api", "--hostname", "github.com", "--include", "--method", "GET", endpoint],
            capture_output=True, timeout=45,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise RuntimeError("GitHub could not be reached. Check the phone's connection and GitHub CLI installation. " + GITHUB_AUTH_HELP) from None
    if result.returncode:
        raise RuntimeError("GitHub did not accept the repository request. " + GITHUB_AUTH_HELP)
    try:
        headers, body = result.stdout.decode("utf-8").replace("\r\n", "\n").split("\n\n", 1)
        return json.loads(body), headers
    except (UnicodeError, ValueError):
        raise RuntimeError("GitHub returned an unreadable repository response. Try again after checking the phone's connection.") from None


def github_repos(page):
    if type(page) is not int or page < 1:
        raise ValueError("Choose a positive repository page number.")
    data, headers = github_api(
        "/user/repos?affiliation=owner,collaborator,organization_member&sort=updated&direction=desc&per_page=50&page=" + str(page)
    )
    if not isinstance(data, list):
        raise RuntimeError("GitHub returned an unreadable repository list.")
    repositories = []
    for item in data:
        if not isinstance(item, dict) or not isinstance(item.get("full_name"), str) or not isinstance(item.get("name"), str):
            raise RuntimeError("GitHub returned an unreadable repository list.")
        repositories.append({
            "fullName": item["full_name"], "name": item["name"],
            "description": item.get("description") or "", "private": bool(item.get("private")),
            "defaultBranch": item.get("default_branch") or "",
        })
    has_more = any(line.lower().startswith("link:") and re.search(r'rel="next"', line) for line in headers.splitlines())
    return {"ok": True, "repositories": repositories, "page": page, "hasMore": has_more}


def github_clone(full_name, folder, home):
    if not isinstance(full_name, str) or not re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?/[A-Za-z0-9_.][A-Za-z0-9_.-]{0,99}", full_name) or full_name.split("/")[-1] in (".", ".."):
        raise ValueError("Choose a GitHub repository in owner/repository form, not a URL or path.")
    if not isinstance(folder, str) or not folder.strip() or folder in (".", "..", ".git") or folder.startswith(("-", ".workbench-clone-")) or any(c in folder for c in ("/", "\\", "\0")) or any(ord(c) < 32 or ord(c) == 127 for c in folder):
        raise ValueError("Enter a local folder name without path separators or a leading dash; .git and .workbench-clone-* are reserved.")
    managed = home.resolve() / "GitHub"
    if managed.is_symlink() or not managed.is_dir():
        raise ValueError("Create the GitHub project folder in this phone's runtime first; it must be an ordinary directory.")
    destination = managed / folder
    if os.path.lexists(destination):
        raise ValueError("That project folder already exists. Choose another name; nothing was overwritten.")
    info, _ = github_api("/repos/" + full_name)
    if not isinstance(info, dict) or not isinstance(info.get("full_name"), str) or info["full_name"].casefold() != full_name.casefold():
        raise ValueError("GitHub did not confirm the selected repository. Refresh the repository list and select it again.")
    if isinstance(info.get("permissions"), dict) and info["permissions"].get("pull") is False:
        raise ValueError("This GitHub account cannot read the selected repository. " + GITHUB_AUTH_HELP)
    # A failed or forcibly killed clone is never listed as a usable Home project.
    # HTTPS credentials come directly from gh's supported credential helper.
    handlers = {}
    def cancelled(signum, frame):
        raise InterruptedError("GitHub clone cancelled. No existing project was changed.")
    try:
        for signum in (signal.SIGTERM, signal.SIGINT):
            handlers[signum] = signal.signal(signum, cancelled)
        with tempfile.TemporaryDirectory(prefix=".workbench-clone-", dir=managed) as staging:
            staged = Path(staging) / "repository"
            args = [
                "git", "-c", "credential.helper=", "-c", "credential.https://github.com.helper=!gh auth git-credential",
                "-c", "core.askPass=", "clone", "--", "https://github.com/" + info["full_name"] + ".git", str(staged),
            ]
            env = dict(os.environ, GIT_TERMINAL_PROMPT="0", GIT_ASKPASS="/bin/false", SSH_ASKPASS="/bin/false", GCM_INTERACTIVE="never")
            try:
                process = subprocess.Popen(args, cwd=managed, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
            except OSError:
                raise RuntimeError("Git could not start. Install Git in this phone's runtime.") from None
            try:
                process.communicate()
            except BaseException:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.communicate()
                raise
            if process.returncode:
                raise RuntimeError("GitHub clone failed; the incomplete clone was removed. Check connectivity and repository access. " + GITHUB_AUTH_HELP)
            # Reserve exclusively at publication time, including against concurrent clones.
            try:
                destination.mkdir()
            except FileExistsError:
                raise ValueError("That project folder already exists. Choose another name; nothing was overwritten.") from None
            try:
                staged.rename(destination)
            except BaseException:
                try:
                    destination.rmdir()
                except OSError:
                    pass
                raise
    finally:
        for signum, handler in handlers.items():
            signal.signal(signum, handler)
    return {"state": "repository", "path": str(destination)}


def main(request):
    op = request["op"]
    home = Path.home()
    if op == "github-repos":
        return github_repos(request.get("page"))
    if op == "github-clone":
        return github_clone(request.get("fullName"), request.get("folder"), home)
    if op in ("browse", "runtime-mkdir"):
        spelling = request["path"]
        path = Path(spelling)
        if not path.is_absolute() or ".." in path.parts:
            raise ValueError("Choose an absolute path inside the runtime.")
        if op == "runtime-mkdir":
            name = request["name"]
            if not isinstance(name, str) or not name or not name.strip() or name in (".", "..") or any(c in name for c in ("/", "\\", "\0")):
                raise ValueError("Enter a folder name without folder separators.")
            with editor_parent(Path("/"), str(Path(spelling.lstrip("/")) / name), create=True) as (directory, leaf):
                try:
                    os.mkdir(leaf, dir_fd=directory)
                except FileExistsError:
                    raise ValueError(f"'{name}' already exists. Choose a different folder name; nothing was overwritten.") from None
        entries = [{"path": str(child), "name": child.name, "directory": child.is_dir()} for child in path.iterdir()]
        entries.sort(key=lambda entry: (not entry["directory"], entry["name"].casefold()))
        return {"path": spelling, "parent": str(path.parent) if path != Path("/") else None, "entries": entries}
    if op == "projects":
        projects = []
        if shutil.which("zoxide"):
            for name in text(["zoxide", "query", "--list"], accepted=(0, 1)).splitlines():
                # A relative or escaped entry would otherwise resolve against this helper's cwd.
                if not well_formed_project_path(name):
                    continue
                try:
                    root = str(repository(name))
                    if well_formed_project_path(root) and root not in projects:
                        projects.append(root)
                except (RuntimeError, OSError):
                    pass
        for path, dirs, files in os.walk(home / "GitHub"):
            if ".git" in dirs or ".git" in files:
                root = str(Path(path).resolve())
                if well_formed_project_path(root) and root not in projects:
                    projects.append(root)
                dirs[:] = []
            elif len(Path(path).relative_to(home / "GitHub").parts) >= 4:
                dirs[:] = []
            else:
                dirs[:] = sorted(d for d in dirs if d not in ("node_modules", ".pnpm", ".git") and not d.startswith(".workbench-clone-"))
        return projects
    if op in ("open", "create", "init"):
        if not well_formed_project_path(request.get("path")):
            raise ValueError("Choose an absolute folder path without backslashes.")
        path = Path(request["path"]).expanduser().resolve()
        require_project_directory(path)
        if op == "create":
            path.mkdir(parents=True, exist_ok=False)
            run(["git", "init", "--initial-branch=main", str(path)])
        elif op == "init":
            if not path.is_dir():
                raise ValueError("Choose an existing folder.")
            run(["git", "init", "--initial-branch=main", str(path)])
        if not path.exists():
            return {"state": "missing", "path": str(path)}
        if not path.is_dir():
            raise ValueError("This path is a file, not a folder.")
        try:
            root = repository(path)
        except RuntimeError:
            return {"state": "folder", "path": str(path)}
        require_project_directory(root.resolve())
        if shutil.which("zoxide"):
            run(["zoxide", "add", str(root)])
        return {"state": "repository", "path": str(root)}
    if op == "delete":
        path = Path(request["path"]).expanduser().resolve()
        managed = (home / "GitHub").resolve()
        if path == managed or not path.is_relative_to(managed):
            raise ValueError("Only project folders inside GitHub can be deleted here. Remove external projects from Home to keep their files.")
        root = repository(path)
        if root != path:
            raise ValueError("Select the repository root, not a folder inside it.")
        if request.get("confirm") != root.name:
            raise ValueError("The confirmation does not match the project folder name.")
        git_dir = Path(text(["git", "rev-parse", "--path-format=absolute", "--git-dir"], root))
        common = Path(text(["git", "rev-parse", "--path-format=absolute", "--git-common-dir"], root))
        if git_dir != common:
            run(["git", "--git-dir", str(common), "worktree", "remove", "--force", "--", str(root)], home)
        else:
            shutil.rmtree(root)
        return {"deleted": str(root), "output": "Local project folder deleted. Remote repositories were not changed."}
    runtime_file = op in ("runtime-file", "runtime-save", "runtime-newfile")
    if runtime_file:
        if not Path(request["path"]).is_absolute():
            raise ValueError("Choose an absolute runtime file path.")
        root = Path("/")
        op = {"runtime-file": "file", "runtime-save": "save", "runtime-newfile": "newfile"}[op]
    else:
        root = repository(request["project"])
    if op == "changes":
        return changes(root)
    if op == "branches":
        return git_branches(root)
    if op in ("switch", "checkout", "pull"):
        return git_shortcut(root, request)
    if op in ("stage", "unstage"):
        paths = request["paths"]
        if not paths:
            raise ValueError("No files selected.")
        for name in paths:
            relative(root, name)
        if op == "stage":
            run(["git", "add", "--", *paths], root)
        elif subprocess.run(["git", "rev-parse", "--verify", "HEAD"], cwd=root, capture_output=True).returncode == 0:
            run(["git", "restore", "--staged", "--", *paths], root)
        else:
            run(["git", "rm", "--cached", "--force", "--ignore-unmatch", "--", *paths], root)
        return changes(root)
    if op in ("stage-hunk", "unstage-hunk"):
        return apply_hunk(root, request)
    if op == "diff":
        return file_diff(root, request)
    if op == "review-turn":
        import checkpoints
        return checkpoints.review(root, request["before"], request["after"], request["index"])
    if op == "undo-turn":
        import checkpoints
        restored, skipped = checkpoints.undo(root, request["before"], request["after"])
        lines = ["Reverted " + str(len(restored)) + " file" + ("" if len(restored) == 1 else "s") + " from this agent turn."]
        if skipped:
            lines.append("Kept " + str(len(skipped)) + " file" + ("" if len(skipped) == 1 else "s") + " changed after the turn: " + ", ".join(skipped[:10]) + ("…" if len(skipped) > 10 else ""))
        lines.append("Commits and staged files were not changed.")
        return {"output": "\n".join(lines), "messageId": request.get("messageId"), "before": request["before"],
                "after": request["after"], "restored": restored, "skipped": skipped, "changes": changes(root)}
    if op in ("fetch", "push"):
        return git_remote(root, request)
    if op == "pr-status":
        return pr_status(root)
    if op == "pr-create":
        return pr_create(root, request)
    if op == "files":
        query = request.get("query", "")
        if query:
            candidates = run(["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], root)
            if not shutil.which("fzf"):
                raise RuntimeError("Install fzf in the runtime to use fuzzy file search.")
            matches = run(["fzf", "--read0", "--print0", "--filter=" + query], root, (0, 1), input=candidates).decode(errors="replace").split("\0")
            return [{"path": name, "directory": False} for name in matches if name][:100]
        folder = relative(root, request.get("folder", ""))
        return [{"path": str(p.relative_to(root)), "directory": p.is_dir()} for p in sorted(folder.iterdir(), key=lambda p: (not p.is_dir(), p.name.casefold())) if p.name not in (".git", "node_modules")]
    if op == "newfile":
        name = request["name"]
        if not isinstance(name, str) or not name or not name.strip() or name in (".", "..") or any(c in name for c in ("/", "\\", "\0")):
            raise ValueError("Enter a file name without folder separators.")
        folder = request["path"].lstrip("/") if runtime_file else request.get("folder", "")
        relative_name = str(Path(folder) / name)
        with editor_parent(root, relative_name, create=True) as (directory, leaf):
            try:
                descriptor = os.open(leaf, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_NONBLOCK, 0o666, dir_fd=directory)
            except FileExistsError:
                raise ValueError(f"'{name}' already exists. Choose a different file name; nothing was overwritten.") from None
            os.close(descriptor)
        result_name = str(Path("/") / relative_name) if runtime_file else relative_name
        return file_result(result_name, b"", created=True)
    if op in ("file", "save"):
        name = request["path"]
        relative_name = name.lstrip("/") if runtime_file else name
        with editor_parent(root, relative_name) as (directory, leaf):
            with editor_source(directory, leaf) as descriptor:
                data = editor_bytes(descriptor)
                original = os.fstat(descriptor)
            revision = hashlib.sha256(data).hexdigest()
            if op == "file":
                return file_result(name, data)
            replacement = request["content"].encode("utf-8")
            if len(replacement) > 262144 or b"\0" in replacement:
                raise ValueError("The editor accepts UTF-8 text up to 256 KiB.")
            if request.get("revision") != revision:
                raise ValueError("This file changed outside the editor. Your draft is preserved; reload the file before saving.")
            temporary = ".workbench-" + uuid.uuid4().hex
            temporary_created = False
            try:
                output = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600, dir_fd=directory)
                temporary_created = True
                with os.fdopen(output, "wb") as stream:
                    stream.write(replacement)
                    stream.flush()
                    os.fchmod(stream.fileno(), stat.S_IMODE(original.st_mode))
                    os.fsync(stream.fileno())
                with editor_source(directory, leaf) as current:
                    current_stat = os.fstat(current)
                    if (current_stat.st_dev, current_stat.st_ino) != (original.st_dev, original.st_ino) or hashlib.sha256(editor_bytes(current)).hexdigest() != revision:
                        raise ValueError("This file changed while saving. Your draft is preserved.")
                os.replace(temporary, leaf, src_dir_fd=directory, dst_dir_fd=directory)
                temporary_created = False
            finally:
                if temporary_created:
                    os.unlink(temporary, dir_fd=directory)
        return file_result(name, replacement, saved=True, previousRevision=revision)
    if op == "commit":
        message = request["message"].strip()
        if not message:
            raise ValueError("Enter a commit message.")
        return {"output": text(["git", "commit", "-m", message], root), "changes": changes(root)}
    if op == "publish":
        if request["visibility"] not in ("private", "public"):
            raise ValueError("Choose private or public.")
        if text(["git", "remote"], root):
            raise ValueError("A remote already exists. This action will not replace it.")
        run(["git", "rev-parse", "--verify", "HEAD"], root)
        run(["gh", "auth", "status", "--hostname", "github.com"], root)
        name = request["name"].strip()
        if not name or name.startswith("-"):
            raise ValueError("Enter a repository name.")
        created = text(["gh", "repo", "create", name, "--" + request["visibility"], "--source", str(root), "--remote", "origin"], root)
        # A failed/ambiguous creation is never retried. A push failure leaves origin visible for inspection.
        pushed = text(["git", "push", "--set-upstream", "origin", "HEAD"], root)
        return {"output": created + "\n" + pushed, "changes": changes(root)}
    raise ValueError("Unknown workspace operation: " + op)


if __name__ == "__main__":
    try:
        print(json.dumps(main(json.load(sys.stdin))))
    except Exception as error:
        print(str(error), file=sys.stderr)
        sys.exit(1)
