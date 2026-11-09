"""Claude Code's native model catalog, account environment and persisted chat.

The prompt-free initialize handshake and stream-json messages follow Anthropic's
Agent SDK, without installing an SDK or making a model request for discovery:
https://github.com/anthropics/claude-agent-sdk-python/blob/main/src/claude_agent_sdk/_internal/query.py
https://code.claude.com/docs/en/agent-sdk/typescript#sdkcontrolinitializeresponse

Claude owns authentication and transcripts. Workbench stores only a per-project
native session ID; it never reads OMP's account, model or conversation stores.
Session initializes once, keeps stdin open after each result and closes for TTY
handoff. Text attachments use explicit paths; images use native base64 blocks.
"""
import fcntl
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import shutil
import signal
import subprocess
import threading
import time
import uuid


class SafeError(Exception):
    pass


def _environment(source=None):
    env = dict(os.environ if source is None else source)
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(
        str(Path.home() / suffix) for suffix in (".local/bin", ".bun/bin"))
    selected = Path.home() / ".config/claude/oauth-token-cc"
    if selected.is_file():
        token = selected.read_text().strip()
        if not token:
            raise SafeError("The selected occ OAuth account token is empty. Reconnect that account in Tools; no other account was substituted.")
        # This is Claude Code's own supported OAuth variable, not OMP's.
        # No credential is passed in argv or copied into a CLI account store.
        for name in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL",
                     "ANTHROPIC_OAUTH_TOKEN", "ANTHROPIC_PROFILE",
                     "ANTHROPIC_FEDERATION_RULE_ID", "ANTHROPIC_ORGANIZATION_ID",
                     "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX",
                     "CLAUDE_CODE_USE_FOUNDRY", "CLAUDE_CODE_USE_ANTHROPIC_AWS",
                     "CLAUDE_CODE_OAUTH_REFRESH_TOKEN", "CLAUDE_CODE_OAUTH_SCOPES"):
            env.pop(name, None)
        env["CLAUDE_CODE_OAUTH_TOKEN"] = token
    return env


def _executable(env):
    executable = shutil.which("claude", path=env.get("PATH"))
    if not executable:
        raise SafeError("Claude Code is not installed. Install Claude Code in Tools and sign in with its own account before using Claude chat.")
    return executable


def _project(value):
    try:
        project = Path(value or Path.home()).resolve(strict=True)
    except (OSError, ValueError, TypeError):
        raise SafeError("The Claude Code project directory does not exist.") from None
    if not project.is_dir():
        raise SafeError("The Claude Code project is not a directory.")
    return str(project)


def _safe_text(value, env):
    text = str(value)
    for name, secret in env.items():
        if (len(secret) >= 8 and re.search(r"TOKEN|SECRET|PASSWORD|API_KEY|AUTHORIZATION", name, re.I)):
            text = text.replace(secret, "[redacted]")
    text = re.sub(r"\bsk-(?:ant-|proj-)?[A-Za-z0-9_-]{16,}", "[redacted]", text)
    text = re.sub(r"(?i)\bBearer\s+[^\s\"']+", "Bearer [redacted]", text)
    return text


def _command(executable):
    # Keep the native system prompt, account/config discovery and permission
    # rules. In particular, --bare would disable subscription OAuth entirely.
    # stdio prompts arrive as can_use_tool control requests answered by the app.
    return [executable, "--print", "--input-format", "stream-json",
            "--output-format", "stream-json", "--verbose", "--permission-prompt-tool", "stdio"]


def _initialize():
    return {"type": "control_request", "request_id": "workbench_initialize",
            "request": {"subtype": "initialize"}}


def _catalog_rows(data):
    models = data.get("models")
    if not isinstance(models, list):
        raise SafeError("Claude Code did not return its native model catalog. Update or inspect Claude Code in Tools; no fallback models were invented.")
    rows = []
    seen = set()
    for model in models:
        if not isinstance(model, dict):
            raise SafeError("Claude Code returned an unsupported model entry.")
        identifier, name = model.get("value"), model.get("displayName")
        if not isinstance(identifier, str) or not identifier or not isinstance(name, str) or not name:
            raise SafeError("Claude Code returned an unsupported model entry.")
        if identifier in seen:
            continue
        seen.add(identifier)
        native_levels = model.get("supportedEffortLevels")
        levels = list(dict.fromkeys(level for level in native_levels
                                   if isinstance(level, str) and level in ("low", "medium", "high", "xhigh", "max"))) if isinstance(native_levels, list) and model.get("supportsEffort") is not False else []
        row = {"id": identifier, "name": name, "available": True,
               "thinkingLevels": levels, "defaultThinkingLevel": None}
        if isinstance(model.get("description"), str):
            row["description"] = model["description"]
        if isinstance(model.get("resolvedModel"), str):
            row["resolvedModel"] = model["resolvedModel"]
        rows.append(row)
    return rows


def _check_account(data, env):
    selected = Path.home() / ".config/claude/oauth-token-cc"
    if not selected.is_file() or not env.get("CLAUDE_CODE_OAUTH_TOKEN"):
        return
    account = data.get("account", {}) if isinstance(data, dict) else {}
    # Native initialize reports credential source before a user message exists.
    # Helpers, configured API keys and enterprise gateways can outrank OAuth;
    # refusing is safer than silently charging or using a different account.
    if (account.get("tokenSource") != "CLAUDE_CODE_OAUTH_TOKEN"
            or account.get("apiProvider") not in (None, "firstParty")
            or account.get("apiKeySource") not in (None, "none")):
        raise SafeError("Claude Code did not select the requested occ OAuth account. A native API key/helper, provider or managed policy may take precedence. Review Claude Code authentication in Tools; no message was sent.")


def catalog(request, env):
    env = _environment(env)
    executable = _executable(env)
    project = _project(request.get("project"))
    process = subprocess.Popen([*_command(executable), "--no-session-persistence"],
                               cwd=project, env=env, stdin=subprocess.PIPE,
                               stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)
    try:
        output, _ = process.communicate(json.dumps(_initialize()) + "\n", timeout=90)
    except subprocess.TimeoutExpired:
        process.kill()
        process.communicate()
        raise SafeError("Claude Code model discovery timed out before any prompt was sent. Inspect Claude Code startup in Tools.") from None
    response = None
    for line in output.splitlines():
        if not line.strip().startswith("{"):
            continue
        try:
            frame = json.loads(line)
        except ValueError:
            raise SafeError("Claude Code returned invalid model discovery JSON.") from None
        if not isinstance(frame, dict):
            continue
        candidate = frame.get("response", {})
        if frame.get("type") == "control_response" and candidate.get("request_id") == "workbench_initialize":
            response = candidate
    if response is None or response.get("subtype") != "success" or process.returncode:
        detail = response.get("error") if response else None
        raise SafeError("Claude Code could not initialize its native model catalog. " +
                        (_safe_text(detail, env) if isinstance(detail, str) else "Inspect its setup and sign-in in Tools; no model request was sent."))
    data = response.get("response")
    if not isinstance(data, dict):
        raise SafeError("Claude Code returned an unsupported initialization response.")
    return _catalog_result(data, env)


def _catalog_result(data, env):
    _check_account(data, env)
    models = _catalog_rows(data)
    return {"ok": True, "engine": "claude", "providers": [
        {"id": "claude", "name": "Claude Code", "available": True,
         "authState": "native_configuration_unverified", "models": models}],
        "defaultModel": "claude/default" if any(row["id"] == "default" for row in models) else "",
        "source": "claude_code_initialize_models",
        "detail": "Claude Code's selectable models and native account configuration. No inference was requested; listing a model does not prove live account access."}


def _model(value):
    if isinstance(value, str) and value.startswith("claude/"):
        value = value[len("claude/"):]
    if not isinstance(value, str) or not value.strip():
        raise SafeError("Choose a model from Claude Code's native catalog before sending a message.")
    return value


def _tool_title(tool):
    return {"Bash": "Run a command", "Edit": "Edit a file", "MultiEdit": "Edit a file", "Write": "Write a file",
            "NotebookEdit": "Edit a notebook", "WebFetch": "Fetch a web page", "WebSearch": "Search the web"}.get(tool, "Use " + tool)


def _tool_detail(tool, data, request):
    if tool == "Bash" and isinstance(data.get("command"), str):
        lines = ["$ " + data["command"]]
        if isinstance(data.get("description"), str):
            lines.append(data["description"])
    elif tool in ("Edit", "MultiEdit", "Write", "NotebookEdit"):
        path = data.get("file_path") or data.get("notebook_path") or ""
        lines = [str(path)]
        if isinstance(data.get("old_string"), str) and isinstance(data.get("new_string"), str):
            lines += ["", "- " + data["old_string"].replace("\n", "\n- "), "+ " + data["new_string"].replace("\n", "\n+ ")]
        elif isinstance(data.get("content"), str):
            lines += ["", data["content"]]
        elif isinstance(data.get("edits"), list):
            lines.append(str(len(data["edits"])) + " edits")
    elif isinstance(data.get("url"), str):
        lines = [data["url"]]
    else:
        lines = [json.dumps(data, ensure_ascii=False, indent=2)]
    if isinstance(request.get("blocked_path"), str) and request["blocked_path"] not in lines[0]:
        lines.append("Path: " + request["blocked_path"])
    if isinstance(request.get("decision_reason"), str):
        lines.append(request["decision_reason"])
    return "\n".join(lines)



class _Output:
    def __init__(self, emit):
        self.emit = emit
        self.session = None
        self.texts = []
        self.deltas = []
        self.message_streamed = False
        self.failed = False
        self.approval = False
        self.declined = False
        self.result = None

    def event(self, frame, env):
        kind = frame.get("type")
        session = frame.get("session_id")
        if kind in ("system", "result") and isinstance(session, str):
            try:
                self.session = str(uuid.UUID(session))
            except ValueError:
                pass
        if kind == "stream_event" and not frame.get("parent_tool_use_id"):
            event = frame.get("event", {})
            if event.get("type") == "message_start":
                self.message_streamed = False
            delta = event.get("delta", {})
            if event.get("type") == "content_block_delta" and delta.get("type") == "text_delta":
                text = delta.get("text")
                if isinstance(text, str) and text:
                    if not self.message_streamed and self.texts:
                        self.emit({"type": "text_delta", "text": "\n\n"})
                    self.message_streamed = True
                    self.deltas.append(text)
                    self.emit({"type": "text_delta", "text": text})
        elif kind == "assistant" and not frame.get("parent_tool_use_id"):
            if frame.get("error"):
                # API failures can arrive as an assistant frame before result.
                # Do not render their prose as a successful answer.
                self.failed = True
                return
            content = frame.get("message", {}).get("content", [])
            text = "".join(part["text"] for part in content
                           if isinstance(part, dict) and part.get("type") == "text"
                           and isinstance(part.get("text"), str))
            if text:
                if not self.message_streamed:
                    self.emit({"type": "text_delta", "text": ("\n\n" if self.texts else "") + text})
                self.texts.append(text)
            for part in content:
                if isinstance(part, dict) and part.get("type") == "tool_use" and isinstance(part.get("name"), str):
                    data = part.get("input") if isinstance(part.get("input"), dict) else {}
                    detail = next((data[key] for key in ("command", "file_path", "notebook_path", "pattern", "url", "query", "description")
                                   if isinstance(data.get(key), str) and data[key].strip()), "")
                    self.emit({"type": "tool", "name": part["name"], "detail": detail})
            self.message_streamed = False
        elif kind == "system" and frame.get("subtype") == "permission_denied":
            self.approval = True
        elif kind == "result":
            self.result = frame
            self.failed = self.failed or bool(frame.get("is_error")) or frame.get("subtype") != "success"
            # A user's own Deny is a normal outcome, not a failed turn.
            self.approval = self.approval or (bool(frame.get("permission_denials")) and not self.declined)

    def finish(self, env, returncode):
        result = self.result or {}
        final = result.get("result") if not self.failed else None
        if not isinstance(final, str) or not final:
            final = "\n\n".join(self.texts) or "".join(self.deltas)
        if final:
            self.emit({"type": "text", "part": {"text": final}, "sessionID": self.session})
        if self.approval:
            self.failed = True
            self.emit({"type": "error", "error": "Claude Code denied a tool or needs interactive approval. Open Claude Code in this project's terminal to review its permission rules and approve the operation; Workbench did not bypass them.", "sessionID": self.session})
        elif self.failed or returncode or self.result is None:
            self.failed = True
            errors = result.get("errors")
            detail = "; ".join(item for item in errors if isinstance(item, str)) if isinstance(errors, list) else ""
            if not detail and isinstance(result.get("result"), str) and result.get("is_error"):
                detail = result["result"]
            if not detail:
                subtype = result.get("subtype")
                detail = subtype if isinstance(subtype, str) and subtype != "success" else "The native process ended without a successful result. Inspect Claude Code in Tools."
            self.emit({"type": "error", "error": "Claude Code: " + _safe_text(detail, env), "sessionID": self.session})
        self.emit({"type": "done", "sessionID": self.session})
        return 1 if self.failed else 0


def _read_frames(process, frames):
    try:
        for line in process.stdout:
            if not line.strip().startswith("{"):
                continue
            try:
                frame = json.loads(line)
                if not isinstance(frame, dict):
                    raise ValueError()
            except ValueError:
                frames.put(SafeError("Claude Code emitted invalid stream JSON."))
                return
            frames.put(frame)
    except (OSError, ValueError):
        frames.put(SafeError("Could not read Claude Code's response stream."))
    finally:
        frames.put(None)


def _stop(process):
    try:
        if process.stdin and not process.stdin.closed:
            process.stdin.close()
    except OSError:
        pass
    if process.poll() is None:
        try:
            process.wait(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.wait()
    if process.stdout:
        process.stdout.close()


class Session:
    """One initialized stream; accepted user receipts use committed SDK UUIDs."""

    def __init__(self, project, model, thinking_level=""):
        self.env = _environment()
        executable = _executable(self.env)
        self.project = _project(project)
        self.model = model
        self.native_model = _model(model)
        self.thinking_level = thinking_level
        if not isinstance(thinking_level, str):
            raise SafeError("Choose a native Claude effort level or CLI default.")
        self.allowed_models = None
        self.process = None
        self.reader = None
        self.lock = None
        self.closed = False
        try:
            state = Path.home() / ".local/state/workbench/claude"
            state.mkdir(parents=True, exist_ok=True, mode=0o700)
            config = self.env.get("CLAUDE_CONFIG_DIR", str(Path.home() / ".claude"))
            key = hashlib.sha256((self.project + "\0" + config).encode()).hexdigest()
            self.session_file = state / (key + ".session")
            descriptor = os.open(state / (key + ".lock"), os.O_CREAT | os.O_RDWR, 0o600)
            self.lock = os.fdopen(descriptor, "w")
            try:
                fcntl.flock(self.lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise SafeError("A Claude Code session is already open in this project.") from None
            import cli_sessions
            self.session, transcript, self.env = cli_sessions.claude_session(self.project, self.env)
            command = [*_command(executable), "--include-partial-messages", "--model", self.native_model]
            if thinking_level:
                command += ["--effort", thinking_level]
            command += ["--resume", self.session] if transcript else ["--session-id", self.session]
            self.process = subprocess.Popen(command, cwd=self.project, env=self.env, stdin=subprocess.PIPE,
                                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                                            bufsize=1, start_new_session=True)
            self.frames = queue.Queue()
            self.reader = threading.Thread(target=_read_frames, args=(self.process, self.frames), daemon=True)
            self.reader.start()
            self._send(_initialize())
            deadline = time.monotonic() + 90
            while True:
                frame = self._receive(deadline, "initialization")
                response = frame.get("response", {})
                if frame.get("type") == "control_response" and response.get("request_id") == "workbench_initialize":
                    if response.get("subtype") != "success":
                        raise SafeError("Claude Code initialization failed: " + _safe_text(response.get("error", "Inspect its setup in Tools."), self.env))
                    initialized = response.get("response")
                    if not isinstance(initialized, dict):
                        raise SafeError("Claude Code returned an unsupported initialization response.")
                    _check_account(initialized, self.env)
                    self.initialized = initialized
                    selected = next((row for row in _catalog_rows(initialized) if row["id"] == self.native_model), None)
                    if selected is None:
                        raise SafeError("The selected model is not in Claude Code's native catalog. Refresh Models; no prompt was sent and no fallback was used.")
                    if thinking_level and thinking_level not in selected["thinkingLevels"]:
                        raise SafeError("Claude Code does not advertise this effort level for the selected model. Refresh Models or choose CLI default; no prompt was sent.")
                    resolved = selected.get("resolvedModel")
                    if isinstance(resolved, str) and resolved:
                        self.allowed_models = {self.native_model, resolved}
                    elif self.native_model.startswith("claude-"):
                        self.allowed_models = {self.native_model}
                    break
                self._check_session(frame)
                if frame.get("type") == "control_request":
                    self._control(frame, None, _Output(lambda event: None))
        except BaseException:
            self.close()
            raise

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def catalog(self):
        """Claude Code reports its catalog at initialization; reuse this session's copy."""
        return _catalog_result(self.initialized, self.env)

    def close(self):
        if self.closed:
            return
        self.closed = True
        try:
            if self.process is not None:
                _stop(self.process)
            if self.reader is not None:
                self.reader.join(timeout=1)
        finally:
            if self.lock is not None:
                self.lock.close()

    def _send(self, frame):
        try:
            self.process.stdin.write(json.dumps(frame, ensure_ascii=False) + "\n")
            self.process.stdin.flush()
        except (OSError, ValueError):
            raise SafeError("Claude Code closed its input stream. Send again to resume the saved conversation; this message was not replayed.") from None

    def _receive(self, deadline, operation):
        try:
            frame = self.frames.get(timeout=max(0.01, deadline - time.monotonic()))
        except queue.Empty:
            raise SafeError("Claude Code " + operation + " timed out. Its native account and conversation were preserved; no message was replayed.") from None
        if frame is None:
            raise SafeError("Claude Code exited before completing " + operation + ". Inspect its setup and native session in Tools.")
        if isinstance(frame, SafeError):
            raise frame
        return frame

    def _check_session(self, frame):
        session = frame.get("session_id")
        if session is not None and session != self.session:
            raise SafeError("Claude returned a different native session. The saved conversation was not replaced.")
        if frame.get("type") == "system" and frame.get("subtype") == "init":
            actual = frame.get("model")
            # Native aliases are passed unchanged in --model. Only compare the
            # resolved wire ID when the catalog actually provides that mapping.
            if isinstance(actual, str) and self.allowed_models is not None and actual not in self.allowed_models:
                raise SafeError("Claude Code selected a different model. Stop this session and inspect its native model configuration in Tools.")

    def _control(self, frame, approve, output):
        request = frame.get("request", {})
        response = {"request_id": frame.get("request_id")}
        if request.get("subtype") == "can_use_tool" and approve is not None:
            tool = request.get("tool_name") if isinstance(request.get("tool_name"), str) else "tool"
            data = request.get("input") if isinstance(request.get("input"), dict) else {}
            decision = approve("tool", _tool_title(tool), _tool_detail(tool, data, request))
            if decision == "deny":
                output.declined = True
                response.update(subtype="success", response={"behavior": "deny", "message": "The user declined this action in Workbench."})
            else:
                allowed = {"behavior": "allow", "updatedInput": data}
                suggestions = request.get("permission_suggestions")
                if decision == "always" and isinstance(suggestions, list) and suggestions:
                    allowed["updatedPermissions"] = suggestions
                response.update(subtype="success", response=allowed)
        elif request.get("subtype") == "can_use_tool":
            output.approval = True
            response.update(subtype="success", response={
                "behavior": "deny", "message": "Workbench cannot approve interactive permissions. Review this operation in Claude Code in Tools."})
        else:
            output.approval = True
            response.update(subtype="error", error="Workbench does not support this interactive control request.")
        self._send({"type": "control_response", "response": response})

    def _user_identity(self, ident):
        # A caller-supplied SDK UUID becomes the transcript UUID, but sending it
        # alone is not an acceptance receipt (hooks can reject the prompt).
        import cli_sessions
        transcript = cli_sessions._claude_transcript(self.project, self.env, self.session)
        if transcript is None:
            return None
        if transcript.stat().st_size > cli_sessions.MAX_NATIVE_BYTES:
            raise SafeError("Claude's native transcript exceeds the supported identity transfer limit.")
        with transcript.open() as stream:
            for line in stream:
                if not line.strip():
                    continue
                row = json.loads(line)
                if not isinstance(row, dict) or row.get("uuid") != ident:
                    continue
                if (row.get("type") != "user" or row.get("sessionId") != self.session or
                        row.get("cwd") != self.project or
                        any(row.get(key) for key in ("isSidechain", "teamName", "isMeta", "error")) or
                        not isinstance(row.get("message"), dict) or
                        row["message"].get("role") != "user"):
                    raise SafeError("Claude's accepted user identity does not match this conversation/project. Native history was preserved.")
                return "claude:" + self.session + ":" + ident
        return None

    def turn(self, request, emit):
        if self.closed:
            raise SafeError("The Claude Code session is closed. Send again to resume its native conversation.")
        if request.get("model", self.model) != self.model or request.get("thinkingLevel", self.thinking_level) != self.thinking_level:
            raise SafeError("The Claude model or effort selection changed. Reopen this session before sending; no prompt was sent.")
        # A selected occ account may change while this CLI remains resident.
        # Refuse before writing the next message rather than using stale OAuth.
        current = _environment()
        if current.get("CLAUDE_CODE_OAUTH_TOKEN") != self.env.get("CLAUDE_CODE_OAUTH_TOKEN"):
            raise SafeError("The selected Claude account changed. Reopen this session before sending; no prompt was sent.")
        message = request.get("message", "")
        attachments = request.get("attachments", [])
        if not isinstance(message, str) or (not message.strip() and not attachments):
            raise SafeError("Enter a message or attach a supported file for Claude Code.")
        content = message
        if attachments:
            from chat_attachments import image_blocks, text_context
            context = text_context(attachments)
            content = [{"type": "text", "text": message + context}]
            content.extend({"type": "image", "source": {
                "type": "base64", "media_type": image["mimeType"], "data": image["data"]}}
                for image in image_blocks(attachments))
        user_id = str(uuid.uuid4())
        self._send({"type": "user", "session_id": self.session, "uuid": user_id,
                    "message": {"role": "user", "content": content},
                    "parent_tool_use_id": None})
        output = _Output(emit)
        output.session = self.session
        import cli_sessions
        while output.result is None:
            frame = self._receive(time.monotonic() + 600, "turn")
            self._check_session(frame)
            if frame.get("type") == "control_request":
                self._control(frame, request.get("approve"), output)
                continue
            output.event(frame, self.env)
            if cli_sessions._claude_transcript(self.project, self.env, self.session):
                self.session_file.with_suffix(".pending").unlink(missing_ok=True)
        native_id = self._user_identity(user_id)
        if native_id is not None:
            emit({"type": "user_identity", "nativeId": native_id})
        return output.finish(self.env, self.process.poll() or 0)


def _run(project, model, message, emit, thinking_level=""):
    with Session(project, model, thinking_level) as session:
        return session.turn({"message": message}, emit)

def run(project, model, message, emit, thinking_level=""):
    try:
        return _run(project, model, message, emit, thinking_level)
    except (SafeError, OSError, ValueError, subprocess.SubprocessError) as error:
        emit({"type": "error", "error": str(error) if isinstance(error, SafeError)
              else "Claude Code could not run in this project. Inspect its installation, account and native session in Tools."})
        emit({"type": "done"})
        return 1
