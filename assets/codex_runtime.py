#!/usr/bin/env python3
"""Native Codex app-server bridge; never reads another CLI's accounts/history.

Protocol: https://developers.openai.com/codex/app-server/
Uses initialize, account/read, model/list, thread/start|resume and turn/start.
Only project-to-thread pointers live in Workbench; Codex owns durable rollouts.
Session retains one app-server/thread between turns; close reaps it for TTY handoff.
Text attachments use explicit private paths; images use native localImage inputs.
Command, file-change and permission approvals go to the app's approval prompt;
"all" permission mode runs the turn with approvalPolicy never and no sandbox.
"""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import selectors
import shutil
import signal
import subprocess
import tempfile
import time


class SafeError(Exception):
    """A credential-free explanation suitable for the Workbench UI."""


def _environment(source=None):
    env = dict(os.environ if source is None else source)
    extra = (".local/bin", ".bun/bin", ".npm-global/bin", "bin")
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(
        str(Path.home() / suffix) for suffix in extra)
    return env


def _project(value):
    project = Path(value or Path.home()).resolve(strict=True)
    if not project.is_dir():
        raise SafeError("The Codex project is not a directory.")
    return str(project)


class _Server:
    def __init__(self, project, env):
        executable = shutil.which("codex", path=env["PATH"])
        if not executable:
            raise SafeError("Codex is not installed. Install the official Codex CLI in Tools, then sign in with codex login. A version supporting app-server is required.")
        # Stdio keeps credentials off argv and does not expose a listening socket.
        self.process = subprocess.Popen(
            [executable, "app-server"], cwd=project, env=env,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, start_new_session=True)
        self.selector = selectors.DefaultSelector()
        self.selector.register(self.process.stdout, selectors.EVENT_READ)
        self.buffer = bytearray()
        self.serial = 0

    def __enter__(self):
        try:
            self.request("initialize", {"clientInfo": {"name": "pocket_workbench", "version": "1.0"}})
            self.send({"method": "initialized", "params": {}})
        except BaseException:
            self.close()
            raise
        return self

    def __exit__(self, *_):
        self.close()

    def close(self):
        self.selector.close()
        try:
            self.process.stdin.close()
        except OSError:
            pass
        try:
            self.process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(self.process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                self.process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(self.process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                self.process.wait()
        self.process.stdout.close()

    def send(self, frame):
        try:
            self.process.stdin.write((json.dumps(frame, ensure_ascii=False) + "\n").encode())
            self.process.stdin.flush()
        except (BrokenPipeError, OSError):
            raise SafeError("Codex app-server closed its connection. Check the Codex installation and configuration in Tools.") from None

    def receive(self, timeout=90):
        deadline = time.monotonic() + timeout
        while True:
            newline = self.buffer.find(b"\n")
            if newline >= 0:
                line = bytes(self.buffer[:newline])
                del self.buffer[:newline + 1]
                if not line.strip():
                    continue
                try:
                    frame = json.loads(line)
                except (ValueError, UnicodeError):
                    raise SafeError("Codex returned an unsupported app-server response. Update the Codex CLI in Tools.") from None
                if not isinstance(frame, dict):
                    raise SafeError("Codex returned an unsupported app-server response.")
                return frame
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not self.selector.select(remaining):
                raise SafeError("Codex app-server timed out. No account or session history was reset.")
            chunk = os.read(self.process.stdout.fileno(), 65536)
            if not chunk:
                raise SafeError("Codex exited before completing the request. Check its installation, account and sandbox support in Tools.")
            self.buffer.extend(chunk)
            if len(self.buffer) > 16777216:
                raise SafeError("Codex returned an app-server frame larger than Workbench supports.")

    def request(self, method, params, handle=None):
        self.serial += 1
        ident = self.serial
        self.send({"id": ident, "method": method, "params": params})
        deadline = time.monotonic() + 90
        while True:
            frame = self.receive(max(0, deadline - time.monotonic()))
            if frame.get("id") == ident and "method" not in frame:
                if "error" in frame:
                    # Do not relay upstream logs/HTTP bodies, which may contain tokens.
                    code = frame["error"].get("code") if isinstance(frame["error"], dict) else None
                    suffix = " (RPC " + str(code) + ")" if isinstance(code, int) else ""
                    raise SafeError("Codex rejected " + method + suffix + ". Check the selected model, native account and configuration in Tools; no fallback was used.")
                result = frame.get("result")
                if not isinstance(result, dict):
                    raise SafeError("Codex returned an unsupported " + method + " result.")
                return result
            if handle is not None:
                handle(frame)
            elif "method" in frame and "id" in frame:
                self.deny(frame)

    def deny(self, frame):
        method = frame.get("method", "")
        result = None
        if method in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval"):
            result = {"decision": "decline"}
        elif method == "item/permissions/requestApproval":
            result = {"permissions": {}, "scope": "turn"}
        elif method == "mcpServer/elicitation/request":
            result = {"action": "decline", "content": None}
        elif method == "item/tool/requestUserInput":
            result = {"answers": {}}
        if result is None:
            self.send({"id": frame["id"], "error": {"code": -32601, "message": "Workbench does not support this interactive request."}})
        else:
            self.send({"id": frame["id"], "result": result})


def _models(server):
    models = []
    default = ""
    cursor = None
    seen = set()
    ids = set()
    while True:
        params = {"limit": 100, "includeHidden": False}
        if cursor is not None:
            params["cursor"] = cursor
        result = server.request("model/list", params)
        data = result.get("data")
        if not isinstance(data, list):
            raise SafeError("Codex returned an unsupported native model catalog.")
        for entry in data:
            if not isinstance(entry, dict):
                raise SafeError("Codex returned an unsupported native model entry.")
            # `model`, not the catalog's opaque `id`, is the turn/start argument.
            ident, name = entry.get("model"), entry.get("displayName")
            if not isinstance(ident, str) or not ident or not isinstance(name, str) or not name:
                raise SafeError("Codex returned a model without its native model identifier or display name.")
            if entry.get("hidden") or ident in ids:
                continue
            ids.add(ident)
            efforts = entry.get("supportedReasoningEfforts")
            levels = [effort["reasoningEffort"] for effort in efforts
                      if isinstance(effort, dict) and isinstance(effort.get("reasoningEffort"), str) and effort["reasoningEffort"]] if isinstance(efforts, list) else []
            levels = list(dict.fromkeys(levels))
            default_effort = entry.get("defaultReasoningEffort")
            models.append({"id": ident, "name": name, "available": True,
                           "thinkingLevels": levels,
                           "defaultThinkingLevel": default_effort if default_effort in levels else None})
            if entry.get("isDefault") and not default:
                default = "codex/" + ident
        cursor = result.get("nextCursor")
        if cursor is None:
            return models, default
        if not isinstance(cursor, str) or not cursor or cursor in seen:
            raise SafeError("Codex returned an invalid model catalog cursor.")
        seen.add(cursor)


def catalog(request, env=None):
    project = _project(request.get("project"))
    with _Server(project, _environment(env)) as server:
        return _catalog_result(server)


def _catalog_result(server):
    account = server.request("account/read", {"refreshToken": False})
    models, default = _models(server)
    configured = isinstance(account.get("account"), dict)
    needs_login = bool(account.get("requiresOpenaiAuth")) and not configured
    return {"ok": True, "engine": "codex", "providers": [
        {"id": "codex", "name": "Codex", "available": not needs_login,
         "authState": "login_required" if needs_login else "configured_unverified" if configured else "not_required",
         "credentialSource": "codex_native", "models": models}],
        "defaultModel": default, "source": "codex_app_server_model_list",
        "detail": "Models come from Codex model/list using Codex's own account/configuration. Catalog visibility does not prove live entitlement. Sign in with codex login in Tools if needed."}


def _save_session(path, thread_id):
    descriptor, temporary = tempfile.mkstemp(prefix=".codex-session-", dir=path.parent)
    try:
        with os.fdopen(descriptor, "w") as stream:
            json.dump({"threadId": thread_id}, stream)
            stream.write("\n")
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _turn_error(error):
    info = error.get("codexErrorInfo") if isinstance(error, dict) else None
    if isinstance(info, dict):
        info = next(iter(info), None)
    reasons = {
        "contextWindowExceeded": "The Codex session reached its context limit.",
        "usageLimitExceeded": "The Codex account reached its usage limit.",
        "unauthorized": "Codex authentication failed. Sign in with codex login in Tools.",
        "sandboxError": "Codex could not use its configured sandbox. Workbench will not disable sandboxing automatically.",
        "httpConnectionFailed": "Codex could not connect to its native provider.",
        "responseStreamDisconnected": "The Codex provider stream disconnected.",
    }
    # Older servers used PascalCase error tags.
    key = info[:1].lower() + info[1:] if isinstance(info, str) else ""
    return reasons.get(key, "The native Codex turn failed. Inspect Codex in Tools; upstream logs are not exposed because they may contain credentials.")


class Session:
    """One warm app-server/thread; user receipts retain native item identities."""

    def __init__(self, project, model, thinking_level=""):
        self.project = _project(project)
        if not isinstance(model, str) or not model:
            raise SafeError("Choose an explicit Codex model before sending a message.")
        self.model = model
        self.native_model = model.removeprefix("codex/")
        self.thinking_level = thinking_level
        if not self.native_model:
            raise SafeError("Choose an explicit Codex model before sending a message.")
        self.server = None
        self.lock = None
        self.closed = False
        try:
            directory = Path.home() / ".local/share/workbench/codex"
            directory.mkdir(mode=0o700, parents=True, exist_ok=True)
            key = hashlib.sha256(self.project.encode()).hexdigest()
            state = directory / (key + ".json")
            descriptor = os.open(directory / (key + ".lock"), os.O_CREAT | os.O_RDWR, 0o600)
            self.lock = os.fdopen(descriptor, "w")
            try:
                fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise SafeError("A Codex session is already open for this project.") from None
            self.server = _Server(self.project, _environment())
            self.server.__enter__()
            available, _ = _models(self.server)
            selected = next((row for row in available if row["id"] == self.native_model), None)
            if selected is None:
                raise SafeError("The selected model is not in Codex's current model/list catalog. Refresh Models; no fallback model was used.")
            if not isinstance(thinking_level, str) or (thinking_level and thinking_level not in selected["thinkingLevels"]):
                raise SafeError("Codex does not advertise this reasoning effort for the selected model. Refresh Models or choose CLI default; no prompt was sent.")
            params = {"cwd": self.project, "model": self.native_model,
                      "approvalPolicy": "on-request", "sandbox": "workspace-write"}
            if state.exists():
                try:
                    thread_id = json.loads(state.read_text()).get("threadId")
                except (ValueError, AttributeError):
                    raise SafeError("The Workbench Codex session pointer is invalid; no native history was reset.") from None
                if not isinstance(thread_id, str) or not thread_id:
                    raise SafeError("The Workbench Codex session pointer is invalid; no native history was reset.")
                params.update(threadId=thread_id, excludeTurns=True)
                result = self.server.request("thread/resume", params)
            else:
                result = self.server.request("thread/start", params)
            thread = result.get("thread", {})
            self.thread_id = thread.get("id") if isinstance(thread, dict) else None
            if not isinstance(self.thread_id, str) or not self.thread_id:
                raise SafeError("Codex did not return a native session identifier.")
            if thread.get("cwd") != self.project or (state.exists() and self.thread_id != params.get("threadId")):
                raise SafeError("Codex returned a different conversation or project. No prompt was sent.")
            if result.get("model") not in (None, self.native_model):
                raise SafeError("Codex selected a different model than requested. The message was not sent.")
            _save_session(state, self.thread_id)
        except BaseException:
            self.close()
            raise

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    @property
    def pid(self):
        return self.server.process.pid if self.server is not None and not self.closed else None

    def catalog(self):
        """The catalog from this session's already-running app-server."""
        if self.closed or self.server is None:
            raise SafeError("The Codex session is closed.")
        return _catalog_result(self.server)

    def close(self):
        if self.closed:
            return
        self.closed = True
        try:
            if self.server is not None:
                self.server.close()
        finally:
            if self.lock is not None:
                self.lock.close()

    def turn(self, request, emit):
        if self.closed:
            raise SafeError("The Codex session is closed. Send again to resume its native conversation.")
        if request.get("model", self.model) != self.model or request.get("thinkingLevel", self.thinking_level) != self.thinking_level:
            raise SafeError("The Codex model or reasoning selection changed. Reopen this session before sending; no prompt was sent.")
        message = request.get("message", "")
        attachments = request.get("attachments", [])
        if not isinstance(message, str) or (not message.strip() and not attachments):
            raise SafeError("Enter a message or attach a supported file for Codex.")
        inputs = []
        if attachments:
            from chat_attachments import IMAGE_MIMES, text_context
            message += text_context(attachments)
            inputs.extend({"type": "localImage", "path": attachment["path"]}
                          for attachment in attachments if attachment["mime"] in IMAGE_MIMES)
        if message:
            inputs.insert(0, {"type": "text", "text": message})
        server, thread_id = self.server, self.thread_id
        approve = request.get("approve")
        allow_all = getattr(approve, "mode", "ask") == "all"
        completed = None
        errors = False
        turn_id = None
        pending_completed = {}
        user_ids = {}
        emitted_user_id = None
        proposed = {}
        declined = set()

        def ask(frame):
            """Answers one Codex server request; True when it was an approval Workbench handles."""
            method = frame.get("method")
            data = frame.get("params") if isinstance(frame.get("params"), dict) else {}
            if approve is None or method not in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval", "item/permissions/requestApproval"):
                return False
            reason = data.get("reason") if isinstance(data.get("reason"), str) else ""
            if method == "item/commandExecution/requestApproval":
                command = data.get("command")
                command = " ".join(command) if isinstance(command, list) else command if isinstance(command, str) else ""
                detail = "\n".join(part for part in ("$ " + command if command else "", "in " + data["cwd"] if isinstance(data.get("cwd"), str) else "", reason) if part)
                decision = approve("command", "Run a command", detail)
                result = {"decision": {"allow": "accept", "always": "acceptForSession"}.get(decision, "decline")}
            elif method == "item/fileChange/requestApproval":
                changes = proposed.get(data.get("itemId"), [])
                listing = "\n".join(str(change.get("kind", {}).get("type", "edit") if isinstance(change.get("kind"), dict) else change.get("kind", "edit")) + " " + str(change.get("path", ""))
                                    for change in changes if isinstance(change, dict))
                diffs = "\n".join(change["diff"] for change in changes if isinstance(change, dict) and isinstance(change.get("diff"), str))
                detail = "\n\n".join(part for part in (reason, "Outside the workspace: " + data["grantRoot"] if isinstance(data.get("grantRoot"), str) else "", listing, diffs) if part)
                decision = approve("edit", "Edit files", detail)
                result = {"decision": {"allow": "accept", "always": "acceptForSession"}.get(decision, "decline")}
            else:
                wanted = data.get("permissions") if isinstance(data.get("permissions"), dict) else {}
                detail = "\n".join(part for part in (reason, json.dumps(wanted, indent=2) if wanted else "") if part)
                decision = approve("permissions", "Grant extra permissions", detail)
                result = {"permissions": wanted, "scope": "session" if decision == "always" else "turn"} if decision != "deny" else {"permissions": {}}
            if decision == "deny" and isinstance(data.get("itemId"), str):
                declined.add(data["itemId"])
            server.send({"id": frame["id"], "result": result})
            return True

        def user_identity(item, native_turn):
            nonlocal emitted_user_id
            if (not isinstance(item, dict) or item.get("type") != "userMessage" or
                    not isinstance(native_turn, str) or not native_turn):
                return
            ident = item.get("id")
            if not isinstance(ident, str) or not ident:
                raise SafeError("Codex omitted the accepted user's native item identity. No guessed identity was used.")
            previous = user_ids.get(native_turn)
            if previous is not None and previous != ident:
                raise SafeError("Codex returned multiple user identities for one native turn. No guessed identity was used.")
            user_ids[native_turn] = ident
            # turn/start can deliver notifications before its response. Hold
            # those receipts until the response confirms this exact turn ID.
            if native_turn == turn_id and emitted_user_id is None:
                emit({"type": "user_identity", "nativeId": "codex:" + thread_id + ":" + ident})
                emitted_user_id = ident

        def turn_identity(native_turn):
            if not isinstance(native_turn, dict):
                return
            for item in native_turn.get("items", []):
                user_identity(item, native_turn.get("id"))

        def event(frame):
            nonlocal completed, errors
            method = frame.get("method")
            data = frame.get("params", {})
            if "id" in frame and method:
                if ask(frame):
                    return
                server.deny(frame)
                errors = True
                emit({"type": "error", "error": "Codex requested interactive input Workbench cannot show. It was declined without granting anything; use Codex in Tools for this action."})
                return
            if not isinstance(data, dict) or data.get("threadId", thread_id) != thread_id:
                return
            if turn_id is not None and data.get("turnId", turn_id) != turn_id:
                return
            if method == "item/agentMessage/delta":
                text = data.get("delta")
                if isinstance(text, str) and text:
                    emit({"type": "text_delta", "text": text, "sessionID": thread_id,
                          "messageID": data.get("itemId"), "partID": "text"})
            elif method in ("item/started", "item/completed"):
                item = data.get("item", {})
                kind = item.get("type")
                if data.get("threadId") == thread_id:
                    user_identity(item, data.get("turnId"))
                if method == "item/started" and kind in ("commandExecution", "fileChange", "mcpToolCall", "webSearch", "dynamicToolCall", "collabToolCall"):
                    command = item.get("command")
                    paths = [change.get("path") for change in item.get("changes", []) if isinstance(change, dict) and isinstance(change.get("path"), str)] if isinstance(item.get("changes"), list) else []
                    detail = (" ".join(command) if isinstance(command, list) else command if isinstance(command, str)
                              else ", ".join(paths) if paths else item.get("query") if isinstance(item.get("query"), str) else "")
                    emit({"type": "tool", "name": item.get("tool") or {"commandExecution": "shell", "fileChange": "edit", "webSearch": "web search"}.get(kind, kind), "detail": detail})
                if method == "item/started" and kind == "fileChange" and isinstance(item.get("id"), str):
                    proposed[item["id"]] = item.get("changes") if isinstance(item.get("changes"), list) else []
                if method == "item/completed" and kind == "agentMessage":
                    text = item.get("text", "")
                    if isinstance(text, str) and text:
                        emit({"type": "text", "part": {"text": text}, "sessionID": thread_id,
                              "messageID": item.get("id"), "partID": "text"})
                elif method == "item/completed" and item.get("id") not in declined and (item.get("status") in ("failed", "declined") or item.get("success") is False or item.get("error") or (kind == "commandExecution" and item.get("exitCode") not in (None, 0))):
                    errors = True
                    code = item.get("exitCode")
                    suffix = " (exit " + str(code) + ")" if isinstance(code, int) else ""
                    emit({"type": "error", "error": "Codex " + str(kind) + " failed or was declined" + suffix + "."})
            elif method == "error":
                if not data.get("willRetry"):
                    errors = True
                    emit({"type": "error", "error": _turn_error(data.get("error"))})
            elif method == "turn/completed":
                turn = data.get("turn", {})
                if data.get("threadId") == thread_id:
                    turn_identity(turn)
                if turn_id is None:
                    pending_completed[turn.get("id")] = turn
                elif turn.get("id") == turn_id:
                    completed = turn

        started = server.request("turn/start", {
            "threadId": thread_id, "model": self.native_model, "cwd": self.project,
            "approvalPolicy": "never" if allow_all else "on-request",
            **({"effort": self.thinking_level} if self.thinking_level else {}),
            "sandboxPolicy": {"type": "dangerFullAccess"} if allow_all else {
                "type": "workspaceWrite", "writableRoots": [self.project],
                "networkAccess": False, "excludeTmpdirEnvVar": True,
                "excludeSlashTmp": True},
            "input": inputs}, event)
        turn = started.get("turn", {})
        turn_id = turn.get("id")
        if not isinstance(turn_id, str) or not turn_id:
            raise SafeError("Codex did not identify the started turn; its conversation was preserved.")
        turn_identity(turn)
        if turn_id in user_ids:
            user_identity({"type": "userMessage", "id": user_ids[turn_id]}, turn_id)
        completed = pending_completed.get(turn_id)
        if turn.get("status") in ("completed", "failed", "interrupted"):
            completed = completed or turn
        while completed is None:
            event(server.receive(timeout=600))
        turn_identity(completed)
        if completed.get("status") != "completed":
            if not errors:
                emit({"type": "error", "error": _turn_error(completed.get("error")) if completed.get("status") == "failed" else "The Codex turn was interrupted."})
            return 1
        emit({"type": "done", "sessionID": thread_id})
        return 1 if errors else 0


def _run(project, model, message, emit, thinking_level=""):
    with Session(project, model, thinking_level) as session:
        return session.turn({"message": message}, emit)


def run(project, model, message, emit, thinking_level=""):
    try:
        return _run(project, model, message, emit, thinking_level)
    except SafeError as error:
        emit({"type": "error", "error": str(error)})
    except (OSError, ValueError, TypeError, KeyError):
        emit({"type": "error", "error": "Could not run the native Codex session. Check its installation and project access in Tools; accounts and history were preserved."})
    return 1
