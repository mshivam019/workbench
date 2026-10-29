"""Prompt-free native conversation identity and text-only history.

OMP RPC get_state/get_messages, OpenCode v2 session.message.list, Codex
thread/read (plus paginated turns), and Claude's Agent SDK JSONL chain format.
Callers hold chat.conversation_lock for the entire operation and any writer.
"""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import selectors
import shutil
import subprocess
import tempfile
import time
import urllib.error
import urllib.parse
import uuid

from providers import ProviderError, engine_environment, omp_auth_arguments, omp_environment

MAX_PAYLOAD = 960 * 1024
MAX_NATIVE_BYTES = 32 * 1024 * 1024


class SessionError(ProviderError):
    def __init__(self, message, code="unsupported"):
        super().__init__(message)
        self.code = code


def _key(project):
    return hashlib.sha256(project.encode()).hexdigest()


def _binary(name, env):
    path = shutil.which(name, path=env.get("PATH"))
    if not path:
        raise SessionError(name + " is not installed. Install and sign in to the selected CLI in Tools.", "unavailable")
    return path


def pointer(path, key=None):
    if not path.exists():
        return None
    try:
        raw = path.read_text()
        value = json.loads(raw).get(key) if key else raw.strip()
    except (OSError, ValueError, AttributeError):
        raise SessionError("The selected CLI's saved session reference cannot be read; native history was preserved.", "identity") from None
    if not isinstance(value, str) or not value or value.startswith("-") or any(c.isspace() or ord(c) < 32 for c in value):
        raise SessionError("The selected CLI's saved session reference is invalid; native history was preserved.", "identity")
    return value


def _save(path, text):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    fd, temporary = tempfile.mkstemp(prefix=".session-", dir=path.parent)
    try:
        with os.fdopen(fd, "w") as stream:
            stream.write(text + "\n")
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _text(content):
    if isinstance(content, str):
        return content
    if not isinstance(content, list):
        raise SessionError("The native transcript uses an unsupported text format; no history was replaced.")
    return "\n".join(part["text"] for part in content if isinstance(part, dict)
                     and part.get("type") == "text" and isinstance(part.get("text"), str))


def _redact(text, env):
    # Only allowlisted user/assistant text reaches here; never tool inputs,
    # results, provider native metadata, signatures, reasoning or auth records.
    for name, value in env.items():
        if len(value) >= 8 and re.search(r"TOKEN|SECRET|PASSWORD|API_KEY|AUTHORIZATION", name, re.I):
            text = text.replace(value, "[redacted]")
    text = re.sub(r"\bsk-(?:ant-|proj-)?[A-Za-z0-9_-]{16,}", "[redacted]", text)
    return re.sub(r"(?i)\bBearer\s+[^\s\"']+", "Bearer [redacted]", text)


def _message(engine, session, ident, role, text, env):
    if not isinstance(ident, str) or not ident:
        raise SessionError("The native transcript omitted a stable message identifier; no history was replaced.")
    return {"id": engine + ":" + session + ":" + ident, "role": role,
            "text": _redact(text, env), "status": "complete", "engine": engine}


def _result(engine, project, session, messages):
    result = {"ok": True, "engine": engine, "project": project, "sessionId": session,
              "messages": messages, "authoritative": True}
    if len(json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) + 1 > MAX_PAYLOAD:
        raise SessionError("This native conversation exceeds Workbench's history transfer limit. No messages were truncated or replaced. Continue in the CLI.", "overflow")
    return result


class _OmpRpc:
    def __init__(self, command, env, project):
        self.process = subprocess.Popen([*command, "--mode", "rpc", "--no-ui", "--no-title", "--no-pty"],
                                        cwd=project, env=env, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        self.selector = selectors.DefaultSelector()
        self.selector.register(self.process.stdout, selectors.EVENT_READ)
        self.buffer = bytearray()
        self.serial = 0

    def request(self, kind):
        self.serial += 1
        ident = "history-" + str(self.serial)
        self.process.stdin.write((json.dumps({"id": ident, "type": kind}) + "\n").encode())
        self.process.stdin.flush()
        deadline = time.monotonic() + 90
        while True:
            newline = self.buffer.find(b"\n")
            if newline < 0:
                remaining = deadline - time.monotonic()
                if remaining <= 0 or not self.selector.select(remaining):
                    raise SessionError("OMP's native history request timed out; history was preserved.", "unavailable")
                chunk = os.read(self.process.stdout.fileno(), 65536)
                if not chunk:
                    raise SessionError("OMP exited before returning its native history; no replacement session was accepted.")
                self.buffer.extend(chunk)
                if len(self.buffer) > MAX_NATIVE_BYTES:
                    raise SessionError("OMP's native history exceeds the supported transfer limit; no history was truncated.", "overflow")
                continue
            line = bytes(self.buffer[:newline])
            del self.buffer[:newline + 1]
            if not line.strip():
                continue
            frame = json.loads(line)
            if isinstance(frame, dict) and frame.get("type") == "response" and frame.get("id") == ident:
                if not frame.get("success") or not isinstance(frame.get("data"), dict):
                    raise SessionError("OMP does not support the required native " + kind + " response. Update or inspect OMP in Tools.")
                return frame["data"]

    def close(self):
        self.selector.close()
        self.process.stdin.close()
        try:
            self.process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.process.terminate()
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        self.process.stdout.close()


def omp_directory(project):
    return Path.home() / ".local/share/workbench/sessions" / _key(project)


def omp_reference(project):
    directory = omp_directory(project)
    saved = pointer(directory / "omp-session.json", "sessionFile")
    if saved and not Path(saved).is_file():
        raise SessionError("OMP's saved native session no longer exists. No replacement conversation was created.", "identity")
    return saved


@contextmanager
def omp_session(project, env=None, model="", thinking_level="", *, session_file=None, new=False, publish=True):
    env = omp_environment(engine_environment() if env is None else env)
    directory = omp_directory(project)
    directory.mkdir(parents=True, exist_ok=True, mode=0o700)
    saved = session_file if session_file is not None else omp_reference(project)
    existing = {str(path.resolve()) for path in directory.glob("*.jsonl")}
    command = [_binary("omp", env), "--session-dir", str(directory), "--cwd", project,
               *omp_auth_arguments(env)]
    command += ["--resume", saved] if saved else ["--continue"]
    if model:
        command += ["--model", model]
    if thinking_level:
        command += ["--thinking", thinking_level]
    rpc = _OmpRpc(command, env, project)
    try:
        state = rpc.request("get_state")
        previous_id = state.get("sessionId")
        if new or (not saved and not existing):
            created = rpc.request("new_session")
            if created.get("cancelled"):
                raise SessionError("OMP cancelled empty conversation creation; no prompt was sent.")
            state = rpc.request("get_state")
        session_file, session_id = state.get("sessionFile"), state.get("sessionId")
        if not isinstance(session_file, str) or not isinstance(session_id, str) or not session_id:
            raise SessionError("OMP did not return a durable native conversation identity.", "identity")
        if new and (session_id == previous_id or (saved and Path(session_file).resolve() == Path(saved).resolve())):
            raise SessionError("OMP did not create a distinct native conversation.", "identity")
        path = Path(session_file).resolve(strict=True)
        if ((new and path.parent != directory.resolve()) or
                (not new and saved and path != Path(saved).resolve()) or
                (not new and not saved and existing and str(path) not in existing)):
            raise SessionError("OMP selected a different conversation; no history was replaced.", "identity")
        with path.open() as stream:
            header = json.loads(stream.readline(MAX_NATIVE_BYTES + 1))
            # OMP v3 may prefix its session header with a mutable title slot.
            if isinstance(header, dict) and header.get("type") == "title":
                header = json.loads(stream.readline(MAX_NATIVE_BYTES + 1))
        if header.get("type") != "session" or header.get("id") != session_id or header.get("cwd") != project:
            raise SessionError("OMP's native session identity/project does not match this Chat.", "identity")
        if state.get("isSettled") is False or state.get("isStreaming") or state.get("isCompacting") or state.get("hasPendingAsyncWork") or state.get("queuedMessageCount", 0):
            raise SessionError("OMP's conversation is still active. Wait for it to settle before switching views.", "busy")
        if model:
            selected = state.get("model", {})
            if not isinstance(selected, dict) or selected.get("provider", "") + "/" + selected.get("id", "") != model:
                raise SessionError("OMP did not select the exact requested model. No prompt was sent.")
        if thinking_level and state.get("thinkingLevel") != thinking_level:
            raise SessionError("OMP did not apply the selected thinking level. No prompt was sent.")
        if publish:
            _save(directory / "omp-session.json", json.dumps({"sessionFile": str(path), "sessionId": session_id}))
        yield rpc, state, command, env
    finally:
        rpc.close()


def omp_message_rows(rows):
    if not isinstance(rows, list):
        raise SessionError("OMP returned unsupported native messages.")
    counts = {}
    for row in rows:
        if not isinstance(row, dict) or row.get("role") not in ("user", "assistant"):
            continue
        if row.get("role") == "assistant" and row.get("stopReason") in ("error", "aborted"):
            continue
        content = row.get("content", [])
        text = _text(content)
        media = isinstance(content, list) and any(isinstance(part, dict) and part.get("type") == "image" for part in content)
        if not text and not (row["role"] == "user" and media):
            continue
        # Share the native snapshot identity with committed attachment receipts.
        digest = hashlib.sha256(json.dumps([row.get("role"), row.get("timestamp"), text], ensure_ascii=False).encode()).hexdigest()
        counts[digest] = counts.get(digest, 0) + 1
        yield row, digest + ":" + str(counts[digest]), text


def _omp_snapshot(project, session_file=None, new=False, publish=True):
    with omp_session(project, session_file=session_file, new=new, publish=False) as (rpc, state, _, env):
        rows = rpc.request("get_messages").get("messages")
        session = state["sessionId"]
        messages = [_message("omp", session, ident, row["role"], text, env)
                    for row, ident, text in omp_message_rows(rows)]
        result = _result("omp", project, session, messages)
        if new and messages:
            raise SessionError("OMP did not create an empty conversation; the previous selection was preserved.", "identity")
        selected = json.dumps({"sessionFile": state["sessionFile"], "sessionId": session})
    if publish:
        _save(omp_directory(project) / "omp-session.json", selected)
    return result


def _opencode_api(url, env, route, project, payload=None):
    import opencode_runtime
    with opencode_runtime.open_api(url, env, route, project, payload=payload) as response:
        data = response.read(MAX_NATIVE_BYTES + 1)
    if len(data) > MAX_NATIVE_BYTES:
        raise SessionError("OpenCode's native transcript exceeds the supported transfer limit; no history was truncated.", "overflow")
    return json.loads(data)


def opencode_session(url, env, project, create=True, *, selected=None, new=False, publish=True):
    import opencode_chat
    import opencode_runtime
    path = Path.home() / ".local/share/workbench/sessions/opencode" / _key(project) / "session-id"
    session = None if new else selected if selected is not None else pointer(path)
    if session:
        try:
            response = _opencode_api(url, env, "/api/session/" + urllib.parse.quote(session, safe=""), project)
        except urllib.error.HTTPError as error:
            if error.code == 404:
                raise SessionError("OpenCode's saved native session no longer exists; no replacement was created.", "identity") from None
            raise
    elif create:
        response = _opencode_api(url, env, "/api/session", project, payload={"location": {"directory": project}})
    else:
        raise SessionError("OpenCode has no selected conversation.", "identity")
    info = response.get("data") if isinstance(response, dict) else None
    if not isinstance(info, dict) or not isinstance(info.get("id"), str) or not info["id"] or (session and info["id"] != session) or info.get("location", {}).get("directory") != project:
        raise SessionError("OpenCode returned a different native session or project.", "identity")
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    if not session and publish:
        opencode_chat._save_session(path, info["id"])
    return info


def _opencode_snapshot(project, selected=None, new=False, publish=True):
    import opencode_runtime
    env = opencode_runtime.environment()
    env["PWD"] = project
    with opencode_runtime.server(_binary("opencode", env), env, project=project) as (url, child_env, _):
        info = opencode_session(url, child_env, project, selected=selected, new=new, publish=False)
        session = info["id"]
        timing = info.get("time", {})
        if timing.get("busy", 0) > timing.get("idle", 0):
            raise SessionError("OpenCode's native conversation is still active. Wait or stop it before switching views.", "busy")
        messages, seen, cursors = [], set(), set()
        query = "limit=200&order=asc"
        while True:
            response = _opencode_api(url, child_env, "/api/session/" + urllib.parse.quote(session, safe="") + "/message?" + query, project)
            rows = response.get("data") if isinstance(response, dict) else None
            if not isinstance(rows, list) or not isinstance(response.get("cursor"), dict):
                raise SessionError("OpenCode does not support its complete native session messages API.")
            for row in rows:
                if not isinstance(row, dict) or row.get("type") not in ("user", "assistant"):
                    continue
                ident = row.get("id")
                if not isinstance(ident, str) or ident in seen:
                    raise SessionError("OpenCode returned missing or repeated message identities.")
                seen.add(ident)
                role = row["type"]
                if role == "assistant" and (row.get("error") or not row.get("time", {}).get("completed")):
                    continue
                text = row.get("text") if role == "user" else _text(row.get("content", []))
                if not isinstance(text, str):
                    raise SessionError("OpenCode returned an unsupported user message.")
                if text or (role == "user" and row.get("files")):
                    messages.append(_message("opencode", session, ident, role, text, child_env))
            _result("opencode", project, session, messages)
            cursor = response["cursor"].get("next")
            if cursor is None:
                break
            if not isinstance(cursor, str) or not cursor or cursor in cursors:
                raise SessionError("OpenCode returned an invalid history cursor.")
            cursors.add(cursor)
            query = "limit=200&cursor=" + urllib.parse.quote(cursor, safe="")
        final = opencode_session(url, child_env, project, create=False, selected=session, publish=False)
        if final.get("time") != info.get("time"):
            raise SessionError("OpenCode's conversation changed during synchronization. Retry after it settles.", "busy")
        result = _result("opencode", project, session, messages)
        if new and messages:
            raise SessionError("OpenCode did not create an empty conversation; the previous selection was preserved.", "identity")
    if publish:
        _save(opencode_pointer(project), session)
    return result


def opencode_pointer(project):
    return Path.home() / ".local/share/workbench/sessions/opencode" / _key(project) / "session-id"


def codex_pointer(project):
    return Path.home() / ".local/share/workbench/codex" / (_key(project) + ".json")


def codex_session(project, env=None, model=""):
    import codex_runtime
    env = codex_runtime._environment(env)
    state = codex_pointer(project)
    session = pointer(state, "threadId")
    if not session:
        with codex_runtime._Server(project, env) as server:
            params = {"cwd": project, "ephemeral": False}
            if model:
                params["model"] = model
            thread = server.request("thread/start", params).get("thread", {})
            session = thread.get("id")
            if not isinstance(session, str) or not session or thread.get("cwd") != project or thread.get("ephemeral"):
                raise SessionError("Codex did not create a durable native project thread.", "identity")
            state.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
            codex_runtime._save_session(state, session)
    return session, env


def _codex_snapshot(project, selected=None, publish=True):
    import codex_runtime
    if selected is None:
        session, env = codex_session(project)
    else:
        session, env = selected, codex_runtime._environment()
    with codex_runtime._Server(project, env) as server:
        thread = server.request("thread/read", {"threadId": session, "includeTurns": True}).get("thread", {})
        if thread.get("id") != session or thread.get("cwd") != project:
            raise SessionError("Codex returned a different native conversation or project.", "identity")
        if thread.get("status", {}).get("type") == "active":
            raise SessionError("Codex is still answering in this conversation.", "busy")
        if thread.get("historyMode", "legacy") == "paginated":
            turns, cursors, cursor = [], set(), None
            while True:
                params = {"threadId": session, "limit": 100, "sortDirection": "asc", "itemsView": "full"}
                if cursor is not None:
                    params["cursor"] = cursor
                page = server.request("thread/turns/list", params)
                if not isinstance(page.get("data"), list):
                    raise SessionError("Codex returned an unsupported native turn page.")
                turns.extend(page["data"])
                cursor = page.get("nextCursor")
                if cursor is None:
                    break
                if not isinstance(cursor, str) or not cursor or cursor in cursors:
                    raise SessionError("Codex returned an invalid native turn cursor.")
                cursors.add(cursor)
        else:
            turns = thread.get("turns")
        if not isinstance(turns, list):
            raise SessionError("Codex did not return complete native turns.")
        messages, seen = [], set()
        for turn in turns:
            if not isinstance(turn, dict) or turn.get("itemsView", "full") != "full" or not isinstance(turn.get("items"), list):
                raise SessionError("Codex returned partial native turn history; no history was replaced.")
            if turn.get("status") == "inProgress":
                raise SessionError("Codex's native turn has not settled.", "busy")
            for item in turn["items"]:
                kind = item.get("type")
                if kind not in ("userMessage", "agentMessage"):
                    continue
                if kind == "agentMessage" and turn.get("status") != "completed":
                    continue
                ident = item.get("id")
                if not isinstance(ident, str) or ident in seen:
                    raise SessionError("Codex returned missing or repeated native message identities.")
                seen.add(ident)
                text = _text(item.get("content", [])) if kind == "userMessage" else item.get("text")
                if not isinstance(text, str):
                    raise SessionError("Codex returned an unsupported native message.")
                if text or (kind == "userMessage" and any(isinstance(part, dict) and part.get("type") in ("image", "localImage") for part in item.get("content", []))):
                    messages.append(_message("codex", session, ident, "user" if kind == "userMessage" else "assistant", text, env))
        result = _result("codex", project, session, messages)
    if selected is not None and publish:
        _save(codex_pointer(project), json.dumps({"threadId": session}))
    return result


def _claude_paths(project, env):
    config = env.get("CLAUDE_CONFIG_DIR", str(Path.home() / ".claude"))
    key = hashlib.sha256((project + "\0" + config).encode()).hexdigest()
    config_path = Path(config)
    if not config_path.is_absolute():
        config_path = Path(project) / config_path
    return Path.home() / ".local/state/workbench/claude" / (key + ".session"), config_path / "projects"


def _claude_transcript(project, env, session):
    _, projects = _claude_paths(project, env)
    sanitized = re.sub(r"[^a-zA-Z0-9]", "-", project)
    # Official SDK tolerates Bun/Node long-path hash differences by prefix.
    directories = [projects / sanitized] if len(sanitized) <= 200 else list(projects.glob(sanitized[:200] + "-*"))
    matches = [directory / (session + ".jsonl") for directory in directories if (directory / (session + ".jsonl")).is_file()]
    if len(matches) > 1:
        raise SessionError("Claude's session appears in multiple project directories; history was preserved.", "identity")
    return matches[0] if matches else None


def claude_session(project, env=None):
    import claude_runtime
    env = claude_runtime._environment(env)
    _binary("claude", env)
    path, _ = _claude_paths(project, env)
    session = pointer(path)
    pending = path.with_suffix(".pending")
    if session:
        try:
            if str(uuid.UUID(session)) != session:
                raise ValueError()
        except ValueError:
            raise SessionError("Claude's saved session UUID is invalid; history was preserved.", "identity") from None
    else:
        session = str(uuid.uuid4())
        _save(pending, session)
        _save(path, session)
    transcript = _claude_transcript(project, env, session)
    if transcript:
        pending.unlink(missing_ok=True)
    elif pointer(pending) != session:
        raise SessionError("Claude's existing native transcript is missing. No replacement conversation was created.", "identity")
    return session, transcript, env


def _claude_snapshot(project, selected=None):
    if selected is None:
        session, transcript, env = claude_session(project)
    else:
        import claude_runtime
        session, env = selected, claude_runtime._environment()
        transcript = _claude_transcript(project, env, session)
        if transcript is None:
            raise SessionError("Claude's selected native transcript is missing; the previous conversation was preserved.", "identity")
    if transcript is None:
        return _result("claude", project, session, [])
    before = transcript.stat()
    if before.st_size > MAX_NATIVE_BYTES:
        raise SessionError("Claude's native transcript exceeds the supported transfer limit; no history was truncated.", "overflow")
    entries = []
    with transcript.open() as stream:
        for line in stream:
            if not line.strip():
                continue
            row = json.loads(line)
            if not isinstance(row, dict):
                raise SessionError("Claude returned an unsupported transcript entry.")
            if row.get("type") in ("user", "assistant", "progress", "system", "attachment") and isinstance(row.get("uuid"), str):
                if row.get("sessionId") != session or row.get("cwd") != project:
                    raise SessionError("Claude's transcript identity/project does not match this Chat.", "identity")
                entries.append(row)
    after = transcript.stat()
    if (before.st_size, before.st_mtime_ns) != (after.st_size, after.st_mtime_ns):
        raise SessionError("Claude's native transcript changed during synchronization. Wait for its writer to exit.", "busy")
    by_id = {row["uuid"]: row for row in entries}
    parents = {row.get("parentUuid") for row in entries}
    leaves = []
    for terminal in entries:
        if terminal["uuid"] in parents:
            continue
        current, visited = terminal, set()
        while current is not None and current["uuid"] not in visited:
            visited.add(current["uuid"])
            if current.get("type") in ("user", "assistant"):
                if not any(current.get(k) for k in ("isSidechain", "teamName", "isMeta")):
                    leaves.append(current)
                break
            current = by_id.get(current.get("parentUuid"))
    positions = {row["uuid"]: index for index, row in enumerate(entries)}
    current = max(leaves, key=lambda row: positions[row["uuid"]]) if leaves else None
    chain, visited = [], set()
    while current is not None:
        if current["uuid"] in visited:
            raise SessionError("Claude's native transcript contains a cyclic conversation chain.")
        visited.add(current["uuid"])
        chain.append(current)
        current = by_id.get(current.get("parentUuid"))
    chain.reverse()
    # SDK restores parallel assistant blocks sharing an API message.id. Tool
    # blocks/results are deliberately not imported; restore only visible text.
    assistant_ids = {row.get("message", {}).get("id") for row in chain if row.get("type") == "assistant"}
    assistant_ids.discard(None)
    selected = visited | {row["uuid"] for row in entries if row.get("type") == "assistant" and row.get("message", {}).get("id") in assistant_ids and not row.get("isSidechain")}
    messages = []
    for row in sorted(by_id.values(), key=lambda entry: positions[entry["uuid"]]):
        if row["uuid"] not in selected or row.get("type") not in ("user", "assistant") or any(row.get(k) for k in ("isSidechain", "teamName", "isMeta", "isApiErrorMessage")) or row.get("error"):
            continue
        body = row.get("message")
        if not isinstance(body, dict):
            raise SessionError("Claude returned an unsupported native message.")
        text = _text(body.get("content", []))
        if text or (row["type"] == "user" and isinstance(body.get("content"), list) and any(isinstance(part, dict) and part.get("type") == "image" for part in body["content"])):
            messages.append(_message("claude", session, row["uuid"], row["type"], text, env))
    return _result("claude", project, session, messages)


def snapshot(engine, project):
    project = str(Path(project).resolve(strict=True))
    if not Path(project).is_dir():
        raise SessionError("The selected Chat project is not a directory.", "request")
    implementation = {"omp": _omp_snapshot, "opencode": _opencode_snapshot,
                      "codex": _codex_snapshot, "claude": _claude_snapshot}.get(engine)
    if implementation is None:
        raise SessionError("This CLI does not expose a supported native history reader.")
    return implementation(project)


MAX_SESSIONS = 4000
MAX_METADATA_BYTES = 65536


def _identity(value):
    if not isinstance(value, str) or not value or len(value) > 512 or value.startswith("-") or any(c.isspace() or ord(c) < 32 for c in value):
        raise SessionError("Choose a valid native conversation identity.", "identity")
    return value


def _listing(rows, current):
    if len(rows) > MAX_SESSIONS:
        raise SessionError("This project has too many native sessions to list safely. Use the CLI's session picker.", "overflow")
    sessions = []
    seen = set()
    for row in rows:
        ident = _identity(row["id"])
        if ident in seen:
            continue
        seen.add(ident)
        title = row.get("title")
        updated = row.get("updatedAt", 0)
        sessions.append({"id": ident, "title": _redact(title, os.environ)[:200] if isinstance(title, str) and title else ident,
                         "updatedAt": updated if isinstance(updated, (int, float)) else 0,
                         "current": ident == current})
    sessions.sort(key=lambda row: (row["updatedAt"], row["id"]), reverse=True)
    result = {"sessionId": current, "sessions": sessions}
    if len(json.dumps(result, ensure_ascii=False).encode()) > MAX_PAYLOAD - 4096:
        raise SessionError("The native session list exceeds the transfer limit. Use the CLI's picker.", "overflow")
    return result


def _metadata_rows(path):
    """Bounded head/tail records, never full transcripts or tool payloads."""
    with path.open("rb") as stream:
        head = stream.read(MAX_METADATA_BYTES)
        size = stream.seek(0, os.SEEK_END)
        if size > MAX_METADATA_BYTES:
            stream.seek(max(MAX_METADATA_BYTES, size - MAX_METADATA_BYTES))
            tail = stream.read(MAX_METADATA_BYTES)
            tail = tail.split(b"\n", 1)[1] if b"\n" in tail else b""
        else:
            tail = b""
    for raw in (head, tail):
        for line in raw.splitlines():
            try:
                row = json.loads(line)
            except (ValueError, UnicodeError):
                continue
            if isinstance(row, dict):
                yield row


def _omp_roots():
    env = omp_environment(engine_environment())
    profile = env.get("OMP_PROFILE", env.get("PI_PROFILE", ""))
    config = Path.home() / env.get("PI_CONFIG_DIR", ".omp")
    if profile and profile != "default":
        root = config / "profiles" / profile / "agent"
    else:
        root = Path(env["PI_CODING_AGENT_DIR"]) if env.get("PI_CODING_AGENT_DIR") else config / "agent"
    roots = [root / "sessions"]
    if env.get("XDG_DATA_HOME") and not env.get("PI_CODING_AGENT_DIR"):
        data = Path(env["XDG_DATA_HOME"]) / "omp"
        roots.insert(0, data / "profiles" / profile / "sessions" if profile and profile != "default" else data / "sessions")
    return roots


def _omp_entries(project):
    paths = set(omp_directory(project).glob("*.jsonl"))
    saved = omp_reference(project)
    if saved:
        paths.add(Path(saved))
    for root in _omp_roots():
        paths.update(root.glob("*/*.jsonl"))
    if len(paths) > MAX_SESSIONS:
        raise SessionError("OMP has too many native sessions to scan safely. Use its session picker.", "overflow")
    entries = []
    for path in paths:
        try:
            with path.open() as stream:
                first = json.loads(stream.readline(MAX_METADATA_BYTES + 1))
                title = first.get("title", "") if isinstance(first, dict) else ""
                header = json.loads(stream.readline(MAX_METADATA_BYTES + 1)) if first.get("type") == "title" else first
            if header.get("type") != "session" or header.get("cwd") != project:
                continue
            ident = _identity(header.get("id"))
            entries.append({"id": ident, "title": title, "updatedAt": path.stat().st_mtime_ns // 1000000,
                            "path": str(path.resolve())})
        except (OSError, ValueError, AttributeError, SessionError):
            continue
    return entries


def _claude_entries(project):
    import claude_runtime
    env = claude_runtime._environment()
    _, projects = _claude_paths(project, env)
    sanitized = re.sub(r"[^a-zA-Z0-9]", "-", project)
    directories = [projects / sanitized] if len(sanitized) <= 200 else projects.glob(sanitized[:200] + "-*")
    entries = []
    scanned = 0
    for directory in directories:
        for path in directory.glob("*.jsonl"):
            scanned += 1
            if scanned > MAX_SESSIONS:
                raise SessionError("Claude has too many native sessions to list safely. Use its session picker.", "overflow")
            try:
                ident = str(uuid.UUID(path.stem))
                if ident != path.stem:
                    continue
                rows = list(_metadata_rows(path))
                identities = [row for row in rows if row.get("cwd") is not None]
                if not identities or any(row.get("cwd") != project or row.get("sessionId", ident) != ident for row in identities):
                    # Empty sessions persisted by native rename have no cwd
                    # record; their native project-directory placement is exact.
                    if identities or not any(row.get("type") == "custom-title" and row.get("sessionId") == ident for row in rows):
                        continue
                title = next((row.get("customTitle") for row in reversed(rows) if row.get("type") == "custom-title"), "")
                entries.append({"id": ident, "title": title, "updatedAt": path.stat().st_mtime_ns // 1000000})
            except (OSError, ValueError):
                continue
    return entries


def list_sessions(engine, project):
    """Native metadata only: no selection changes and no conversation lock."""
    if engine == "omp":
        entries = _omp_entries(project)
        saved = omp_reference(project)
        current = next((row["id"] for row in entries if row["path"] == saved), None)
        return _listing(entries, current)
    if engine == "claude":
        import claude_runtime
        path, _ = _claude_paths(project, claude_runtime._environment())
        return _listing(_claude_entries(project), pointer(path))
    if engine == "opencode":
        import opencode_runtime
        env = opencode_runtime.environment()
        rows, cursors = [], set()
        query = urllib.parse.urlencode({"limit": 200, "order": "desc", "directory": project})
        with opencode_runtime.server(_binary("opencode", env), env, project=project) as (url, child_env, _):
            while True:
                page = _opencode_api(url, child_env, "/api/session?" + query, project)
                if not isinstance(page.get("data"), list) or not isinstance(page.get("cursor"), dict):
                    raise SessionError("OpenCode returned an unsupported native session list.")
                for info in page["data"]:
                    if isinstance(info, dict) and info.get("location", {}).get("directory") == project:
                        rows.append({"id": info.get("id"), "title": info.get("title"), "updatedAt": info.get("time", {}).get("updated", 0)})
                if len(rows) > MAX_SESSIONS:
                    raise SessionError("OpenCode has too many project sessions to list safely.", "overflow")
                cursor = page["cursor"].get("next")
                if cursor is None:
                    break
                if not isinstance(cursor, str) or not cursor or cursor in cursors:
                    raise SessionError("OpenCode returned an invalid native session cursor.")
                cursors.add(cursor)
                query = urllib.parse.urlencode({"cursor": cursor, "limit": 200})
        return _listing(rows, pointer(opencode_pointer(project)))
    if engine == "codex":
        import codex_runtime
        rows = []
        with codex_runtime._Server(project, codex_runtime._environment()) as server:
            for archived in (False, True):
                cursor, cursors = None, set()
                while True:
                    params = {"cwd": project, "limit": 100, "sortKey": "updated_at",
                              "modelProviders": [], "archived": archived, "useStateDbOnly": True}
                    if cursor is not None:
                        params["cursor"] = cursor
                    page = server.request("thread/list", params)
                    if not isinstance(page.get("data"), list):
                        raise SessionError("Codex returned an unsupported native thread list.")
                    for thread in page["data"]:
                        if isinstance(thread, dict) and thread.get("cwd") == project:
                            rows.append({"id": thread.get("id"), "title": thread.get("name") or thread.get("preview"),
                                         "updatedAt": thread.get("updatedAt", 0) * 1000})
                    if len(rows) > MAX_SESSIONS:
                        raise SessionError("Codex has too many project threads to list safely.", "overflow")
                    cursor = page.get("nextCursor")
                    if cursor is None:
                        break
                    if not isinstance(cursor, str) or not cursor or cursor in cursors:
                        raise SessionError("Codex returned an invalid native thread cursor.")
                    cursors.add(cursor)
        return _listing(rows, pointer(codex_pointer(project), "threadId"))
    raise SessionError("This CLI does not expose a supported native session list.")


def _claude_new(project):
    import claude_runtime
    env = claude_runtime._environment()
    session = str(uuid.uuid4())
    # Both controls are local native operations. Rename makes the empty
    # conversation durable without fabricating a transcript or sending a user.
    controls = [claude_runtime._initialize(), {"type": "control_request", "request_id": "workbench_new_title",
                "request": {"subtype": "rename_session", "title": "New chat", "source": "host"}}]
    process = subprocess.Popen([*claude_runtime._command(claude_runtime._executable(env)), "--session-id", session],
                               cwd=project, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, text=True)
    try:
        output, _ = process.communicate("".join(json.dumps(row) + "\n" for row in controls), timeout=90)
    except subprocess.TimeoutExpired:
        process.kill()
        process.communicate()
        raise SessionError("Claude's prompt-free new conversation initialization timed out; the previous selection was preserved.", "unavailable") from None
    if process.returncode or len(output.encode()) > MAX_NATIVE_BYTES:
        raise SessionError("Claude could not create a durable empty native conversation without a prompt.")
    responses = {}
    for line in output.splitlines():
        if not line.strip().startswith("{"):
            continue
        frame = json.loads(line)
        if not isinstance(frame, dict):
            continue
        if frame.get("session_id") not in (None, session) or frame.get("cwd") not in (None, project):
            raise SessionError("Claude returned a different new conversation or project.", "identity")
        response = frame.get("response", {})
        if frame.get("type") == "control_response":
            responses[response.get("request_id")] = response
    for ident in ("workbench_initialize", "workbench_new_title"):
        if responses.get(ident, {}).get("subtype") != "success":
            raise SessionError("Claude does not support prompt-free durable session creation. Update Claude in Tools; no prompt was sent.")
    initialized = responses["workbench_initialize"].get("response")
    if not isinstance(initialized, dict):
        raise SessionError("Claude returned an unsupported native initialization response.")
    claude_runtime._check_account(initialized, env)
    transcript = _claude_transcript(project, env, session)
    if transcript is None or not any(row.get("type") == "custom-title" and row.get("sessionId") == session
                                     for row in _metadata_rows(transcript)):
        raise SessionError("Claude did not persist the initialized native conversation in this project.", "identity")
    return _claude_snapshot(project, selected=session), env


def new_session(engine, project):
    """Validate the complete empty native conversation before atomic selection."""
    if engine == "omp":
        return _omp_snapshot(project, new=True)
    elif engine == "opencode":
        previous = pointer(opencode_pointer(project))
        result = _opencode_snapshot(project, new=True, publish=False)
        if result["sessionId"] == previous:
            raise SessionError("OpenCode did not create a distinct native conversation.", "identity")
        path, text = opencode_pointer(project), result["sessionId"]
    elif engine == "codex":
        import codex_runtime
        previous = pointer(codex_pointer(project), "threadId")
        with codex_runtime._Server(project, codex_runtime._environment()) as server:
            thread = server.request("thread/start", {"cwd": project, "ephemeral": False}).get("thread", {})
            session = _identity(thread.get("id"))
            if session == previous or thread.get("cwd") != project or thread.get("ephemeral"):
                raise SessionError("Codex did not create a distinct durable native project thread.", "identity")
        result = _codex_snapshot(project, selected=session, publish=False)
        path, text = codex_pointer(project), json.dumps({"threadId": session})
    elif engine == "claude":
        result, env = _claude_new(project)
        path, _ = _claude_paths(project, env)
        text = result["sessionId"]
        if pointer(path) == text:
            raise SessionError("Claude did not create a distinct native conversation.", "identity")
    else:
        raise SessionError("This CLI does not expose supported prompt-free session creation.")
    if result["messages"]:
        raise SessionError("The new native conversation was not empty; the previous selection was preserved.", "identity")
    _save(path, text)
    return result


def resume_session(engine, project, session):
    session = _identity(session)
    if engine == "omp":
        matches = [row for row in _omp_entries(project) if row["id"] == session]
        if len(matches) != 1:
            raise SessionError("OMP's selected session is missing, ambiguous or belongs to another project.", "identity")
        return _omp_snapshot(project, session_file=matches[0]["path"])
    if engine == "opencode":
        return _opencode_snapshot(project, selected=session)
    if engine == "codex":
        return _codex_snapshot(project, selected=session)
    if engine == "claude":
        import claude_runtime
        if not any(row["id"] == session for row in _claude_entries(project)):
            raise SessionError("Claude's selected native session does not belong to this project.", "identity")
        result = _claude_snapshot(project, selected=session)
        path, _ = _claude_paths(project, claude_runtime._environment())
        _save(path, session)
        return result
    raise SessionError("This CLI does not expose supported native session resumption.")
