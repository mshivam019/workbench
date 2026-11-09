"""Persistent authenticated OpenCode v2.2.2 execution, using its native API.

The worker owns the conversation lock. A Session leases one private loopback
server until close; each turn subscribes before admitting its unique native
message ID. The durable admission acknowledges the exact history identity,
including failed/interrupted turns. No `run` subprocess, permission override,
or account reset is used.
Protocol: anomalyco/opencode v2.2.2 packages/protocol/openapi.json and
packages/cli/src/run/noninteractive.ts.
"""
import http.client
import json
import os
from pathlib import Path
import queue
import shutil
import socket
import tempfile
import threading
import urllib.error
import urllib.parse
import uuid

import opencode_runtime
from opencode_runtime import SafeError


def _save_session(path, session):
    fd, temporary = tempfile.mkstemp(prefix=".session-", dir=path.parent)
    try:
        with os.fdopen(fd, "w") as stream:
            stream.write(session + "\n")
        os.replace(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def _catalog(url, env, project):
    response = opencode_runtime.api(url, env, "/api/model", project)
    rows = response.get("data") if isinstance(response, dict) else None
    if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
        raise opencode_runtime.SafeError("OpenCode could not validate its native model catalog. No prompt was sent.")
    return rows


def _validate_model(url, env, project, selected, thinking_level="", rows=None):
    from opencode_provider import thinking_metadata
    if not isinstance(selected, str) or not isinstance(thinking_level, str):
        raise opencode_runtime.SafeError("Choose an OpenCode model variant or CLI default.")
    if not selected:
        if thinking_level:
            raise opencode_runtime.SafeError("Choose an explicit OpenCode model before choosing its variant.")
        return selected
    provider, separator, rest = selected.partition("/")
    model, variant_separator, variant = rest.partition("#")
    if (not separator or not provider or "#" in provider or not model
            or (variant_separator and (not variant or "#" in variant))):
        raise opencode_runtime.SafeError("Choose an OpenCode provider/model ID from its own catalog.")
    rows = _catalog(url, env, project) if rows is None else rows
    found = next((row for row in rows if row.get("providerID") == provider and row.get("id") == model), None)
    if found is None or found.get("enabled") is not True:
        raise opencode_runtime.SafeError("The selected OpenCode model is not enabled in this project's native catalog. Refresh models or sign in using OpenCode in Tools. Enabled does not mean free or included in your account.")
    levels = thinking_metadata(found)["thinkingLevels"]
    if variant_separator and variant not in levels:
        raise opencode_runtime.SafeError("The selected variant is not present in OpenCode's native model catalog.")
    if thinking_level and (thinking_level not in levels or (variant_separator and variant != thinking_level)):
        raise opencode_runtime.SafeError("OpenCode does not advertise the selected variant for this model. Refresh Models or choose CLI default; no prompt was sent.")
    return selected if not thinking_level or variant_separator else selected + "#" + thinking_level


def _applied_matches(applied, provider, model, variant):
    """Whether OpenCode applied the requested model. Without an explicit variant it reports its own default."""
    return (isinstance(applied, dict) and applied.get("providerID") == provider and applied.get("id") == model
            and (applied.get("variant") == variant if variant else applied.get("variant") in (None, "", "default")))


def _tool_summary(data):
    """The one argument that says what a tool call does: its command, path, pattern or URL."""
    if not isinstance(data, dict):
        return ""
    for key in ("command", "filePath", "file_path", "path", "pattern", "url", "query", "description"):
        value = data.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    return ""


class _Events:
    """One live-only subscription; never reconnect or replay an admitted prompt."""
    def __init__(self, url, env, project):
        self.response = opencode_runtime.open_api(url, env, "/api/event", project, timeout=45)
        self.socket = self.response.fp.raw._sock
        self.socket.settimeout(None)
        self.events = queue.Queue()
        self.stop = threading.Event()
        self.thread = threading.Thread(target=self._read, daemon=True)
        self.thread.start()
        try:
            connected = self.next(timeout=45)
            if connected.get("type") != "server.connected":
                raise opencode_runtime.SafeError("OpenCode's event stream omitted its connection boundary. No prompt was sent.")
        except BaseException:
            self.close()
            raise

    def _read(self):
        try:
            data = []
            for raw in self.response:
                if self.stop.is_set():
                    return
                line = raw.decode("utf-8").rstrip("\r\n")
                if line.startswith("data:"):
                    data.append(line[5:].lstrip())
                elif not line and data:
                    event = json.loads("\n".join(data))
                    data = []
                    if not isinstance(event, dict):
                        raise ValueError("Unsupported native event")
                    self.events.put(event)
            if not self.stop.is_set():
                self.events.put(None)
        except (OSError, ValueError, TypeError, http.client.HTTPException):
            if not self.stop.is_set():
                self.events.put(None)

    def next(self, timeout=None):
        try:
            event = self.events.get(timeout=timeout)
        except queue.Empty:
            raise opencode_runtime.SafeError("OpenCode's live event stream stopped responding. The prompt was not replayed; inspect its native conversation in Tools.") from None
        if event is None:
            raise opencode_runtime.SafeError("OpenCode's live event stream disconnected. The prompt was not replayed; inspect its native conversation in Tools.")
        return event

    def close(self):
        self.stop.set()
        # Closing a buffered HTTPResponse while its reader is blocked can wait
        # on that reader's lock. Shut down the socket first to release it.
        try:
            self.socket.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.thread.join(timeout=2)
        self.response.close()


class Session:
    def __init__(self, project, model="", thinking_level=""):
        self.lease = None
        self.closed = False
        self.active = False
        try:
            self.project = str(Path(project).resolve(strict=True))
            if not Path(self.project).is_dir():
                raise opencode_runtime.SafeError("The OpenCode project is not a directory.")
            env = opencode_runtime.environment()
            env["PWD"] = self.project
            executable = shutil.which("opencode", path=env["PATH"])
            if not executable:
                raise opencode_runtime.SafeError("Install OpenCode in Tools before sending a prompt.")
            self.lease = opencode_runtime.server(executable, env, project=self.project,
                                                  on_started=self._started)
            self.url, self.env, self.filename = self.lease.__enter__()
            selected = _validate_model(self.url, self.env, self.project, model, thinking_level)
            import cli_sessions
            info = cli_sessions.opencode_session(self.url, self.env, self.project)
            self.session = info["id"]
            self.route = "/api/session/" + urllib.parse.quote(self.session, safe="")
            timing = info.get("time", {})
            if timing.get("busy", 0) > timing.get("idle", 0):
                raise opencode_runtime.SafeError("OpenCode's native conversation is still active. Stop or finish it in Tools before sending another message.")
            if selected:
                provider, _, rest = selected.partition("/")
                ident, _, variant = rest.partition("#")
                reference = {"providerID": provider, "id": ident}
                if variant:
                    reference["variant"] = variant
                self._post("/model", {"model": reference})
                applied = self._info().get("model")
                if not _applied_matches(applied, provider, ident, variant):
                    raise opencode_runtime.SafeError("OpenCode did not select the exact requested model and variant. No prompt was sent.")
        except BaseException:
            self.close()
            raise

    def _started(self, process):
        self.pid = process.pid

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def catalog(self):
        """The catalog from this session's already-running OpenCode server."""
        import opencode_provider
        return opencode_provider.catalog_from_server(self.url, self.env, self.project)

    def _info(self):
        response = opencode_runtime.api(self.url, self.env, self.route, self.project)
        info = response.get("data") if isinstance(response, dict) else None
        if (not isinstance(info, dict) or info.get("id") != self.session
                or info.get("location", {}).get("directory") != self.project):
            raise opencode_runtime.SafeError("OpenCode returned a different native conversation or project. No replacement was accepted.")
        return info

    def _post(self, suffix, payload):
        with opencode_runtime.open_api(self.url, self.env, self.route + suffix,
                                       self.project, payload=payload) as response:
            body = response.read()
        return json.loads(body) if body else None

    def _files(self, attachments):
        if not attachments:
            return []
        from chat_attachments import is_text
        reference = self._info().get("model")
        if not reference:
            default = opencode_runtime.api(self.url, self.env, "/api/model/default", self.project)
            reference = default.get("data") if isinstance(default, dict) else None
        rows = _catalog(self.url, self.env, self.project)
        selected = next((row for row in rows if isinstance(reference, dict)
                         and row.get("providerID") == reference.get("providerID")
                         and row.get("id") == reference.get("id")), None)
        if selected is None or selected.get("enabled") is not True:
            raise opencode_runtime.SafeError("OpenCode cannot verify attachment support for its selected model. Choose an enabled model before sending; no prompt was sent.")
        inputs = selected.get("capabilities", {}).get("input", [])
        files = []
        for attachment in attachments:
            mime = attachment["mime"]
            modality = ("text" if is_text(attachment) else
                        "image" if mime.startswith("image/") else
                        "pdf" if mime == "application/pdf" else
                        "audio" if mime.startswith("audio/") else
                        "video" if mime.startswith("video/") else None)
            if modality is None or modality not in inputs:
                raise opencode_runtime.SafeError("OpenCode's selected model does not advertise support for attachment "
                                                 + attachment["name"] + " (" + mime + "). No prompt was sent.")
            # The common worker has already validated the private import path.
            # Native file parts retain the bytes and name in this same session.
            files.append({"uri": Path(attachment["path"]).as_uri(), "name": attachment["name"]})
        return files

    def _owns(self, ident, owned):
        while ident and ident not in owned:
            if ident == "global":
                return False
            response = opencode_runtime.api(self.url, self.env,
                "/api/session/" + urllib.parse.quote(ident, safe=""), self.project)
            info = response.get("data", {}) if isinstance(response, dict) else {}
            parent = info.get("parentID")
            if not parent or parent == ident:
                return False
            if self._owns(parent, owned):
                owned.add(ident)
                return True
            return False
        return ident in owned

    def _user_identity(self, item, message_id, emit):
        if (not isinstance(item, dict) or item.get("type") != "user"
                or item.get("id") != message_id or item.get("sessionID") != self.session):
            return False
        emit({"type": "user_identity", "nativeId": "opencode:" + self.session + ":" + item["id"]})
        return True

    def _admission_identity(self, event, message_id, emit):
        if not isinstance(event, dict):
            return False
        body = event.get("data", {})
        if (not isinstance(body, dict) or body.get("sessionID") != self.session
                or body.get("inboxID") != message_id):
            return False
        if event.get("type") == "session.inbox.enqueued":
            item = body.get("item", {})
            if not isinstance(item, dict) or item.get("type") != "user":
                return False
        elif event.get("type") != "session.inbox.delivered":
            return False
        # OpenCode promotes the admitted inbox row using this same message ID.
        return self._user_identity({"id": body["inboxID"], "sessionID": self.session,
                                    "type": "user"}, message_id, emit)


    def _permission(self, asked, approve):
        """Answers one OpenCode permission request with the user's decision."""
        ident, session = asked.get("id"), asked.get("sessionID")
        if not isinstance(ident, str) or not ident or not isinstance(session, str) or not session:
            raise opencode_runtime.SafeError("OpenCode sent a permission request without an identity. Nothing was approved.")
        action = asked.get("action") if isinstance(asked.get("action"), str) else "tool"
        resources = [value for value in asked.get("resources", []) if isinstance(value, str)] if isinstance(asked.get("resources"), list) else []
        metadata = asked.get("metadata") if isinstance(asked.get("metadata"), dict) else {}
        lines = []
        if isinstance(asked.get("message"), str) and asked["message"]:
            lines.append(asked["message"])
        lines.extend(resources)
        for key in ("command", "filepath", "path", "url", "diff"):
            value = metadata.get(key)
            if isinstance(value, str) and value and value not in lines:
                lines.append(value)
        decision = approve(action, {"bash": "Run a command", "shell": "Run a command", "edit": "Edit files", "write": "Write files",
                                    "webfetch": "Fetch a web page", "external_directory": "Use a folder outside the project"}.get(action, "Allow " + action),
                           "\n".join(lines))
        route = ("/api/session/" + urllib.parse.quote(session, safe="") + "/permission/"
                 + urllib.parse.quote(ident, safe="") + "/reply")
        reply = {"allow": "once", "always": "always"}.get(decision, "reject")
        payload = {"decision": reply}
        if reply == "reject":
            payload["message"] = "The user declined this action in Workbench."
        with opencode_runtime.open_api(self.url, self.env, route, self.project, payload=payload) as response:
            response.read()

    def turn(self, request, emit):
        events = None
        admitted = False
        recorded = False
        message_id = None
        try:
            if self.closed:
                raise opencode_runtime.SafeError("OpenCode's resident session is closed. Send again to start its native server; no prompt was sent.")
            files = self._files(request.get("attachments", []))
            events = _Events(self.url, self.env, self.project)
            message_id = "msg_" + uuid.uuid4().hex
            self.active = True
            # Admission is not retried even if the HTTP response is lost.
            admitted = True
            response = self._post("/prompt", {"id": message_id, "text": request["message"],
                                               "files": files, "delivery": "steer"})
            item = response.get("data") if isinstance(response, dict) else None
            if not self._user_identity(item, message_id, emit):
                raise opencode_runtime.SafeError("OpenCode did not acknowledge the exact native user message. It was not replayed; inspect the conversation in Tools.")
            recorded = True
            promoted = False
            failed = False
            owned = {self.session}
            tool_names = {}
            while True:
                event = events.next()
                kind = event.get("type")
                body = event.get("data", {})
                if not isinstance(body, dict):
                    raise opencode_runtime.SafeError("OpenCode returned an unsupported event body.")
                blocker = body.get("form", {}) if kind == "form.created" else body
                if kind in ("permission.asked", "form.created") and isinstance(blocker, dict):
                    global_form = (kind == "form.created" and blocker.get("sessionID") == "global"
                                   and event.get("location", {}).get("directory") == self.project)
                    if global_form or self._owns(blocker.get("sessionID"), owned):
                        if kind == "permission.asked" and request.get("approve") is not None:
                            self._permission(blocker, request["approve"])
                            continue
                        raise opencode_runtime.SafeError("OpenCode needs " + ("permission approval" if kind == "permission.asked" else "an interactive answer")
                            + ". This execution was stopped without approving or changing permissions. Open this same conversation in Tools to continue interactively.")
                if body.get("sessionID") != self.session:
                    continue
                if kind == "session.inbox.delivered" and body.get("inboxID") == message_id:
                    promoted = True
                    continue
                if kind in ("session.execution.failed", "session.execution.interrupted"):
                    error = body.get("error", {})
                    detail = error.get("message") if isinstance(error, dict) else None
                    raise opencode_runtime.SafeError(detail or "OpenCode's native execution was interrupted (" + str(body.get("reason", "unknown")) + "). The prompt was not replayed.")
                if kind == "session.execution.succeeded":
                    self.active = False
                    if not promoted:
                        raise opencode_runtime.SafeError("OpenCode finished without promoting this message. Inspect its native inbox in Tools; no replacement or replay was made.")
                    if failed:
                        return 1
                    emit({"type": "done", "sessionID": self.session})
                    return 0
                if not promoted:
                    continue
                identity = {"sessionID": self.session, "messageID": body.get("assistantMessageID"),
                            "partID": "text-" + str(body.get("ordinal"))}
                if kind == "session.text.delta":
                    if not isinstance(body.get("delta"), str):
                        raise opencode_runtime.SafeError("OpenCode returned an unsupported text delta.")
                    emit({"type": "text_delta", "text": body["delta"], **identity})
                elif kind == "session.text.ended":
                    if not isinstance(body.get("text"), str):
                        raise opencode_runtime.SafeError("OpenCode returned an unsupported text snapshot.")
                    emit({"type": "text", "part": {"text": body["text"]}, **identity})
                elif kind == "session.tool.input.started" and isinstance(body.get("id"), str):
                    tool_names[body["id"]] = body.get("name") if isinstance(body.get("name"), str) else "tool"
                elif kind == "session.tool.called":
                    emit({"type": "tool", "name": tool_names.get(body.get("id"), body.get("name", "tool")),
                          "detail": _tool_summary(body.get("input")), "sessionID": self.session})
                elif kind == "session.step.failed":
                    error = body.get("error", {})
                    emit({"type": "error", "error": error.get("message", "OpenCode's native step failed."), "sessionID": self.session})
                    failed = True
        except opencode_runtime.SafeError as error:
            emit({"type": "error", "error": str(error)})
            return 1
        except urllib.error.HTTPError as error:
            emit({"type": "error", "error": "OpenCode's native API returned HTTP " + str(error.code)
                  + ". Check account/model access in Tools; a free Console account is not a Go subscription and enabled models are not necessarily free. No alternate model or prompt replay was used."})
            return 1
        except (OSError, ValueError, KeyError, TypeError, AttributeError, http.client.HTTPException):
            emit({"type": "error", "error": "OpenCode's native execution could not finish. Inspect its private log in Tools; no alternate engine or prompt replay was used."})
            return 1
        finally:
            if admitted and self.active:
                try:
                    self._post("/interrupt", {})
                except (OSError, ValueError, http.client.HTTPException):
                    pass
                self.active = False
            if events is not None:
                events.close()
                if not recorded and message_id is not None:
                    # A lost HTTP response can still leave a durable admission
                    # on the already-subscribed stream. Never infer from a reply.
                    while True:
                        try:
                            event = events.events.get_nowait()
                        except queue.Empty:
                            break
                        if self._admission_identity(event, message_id, emit):
                            break

    def close(self):
        if self.closed:
            return
        self.closed = True
        if self.lease is not None:
            lease, self.lease = self.lease, None
            lease.__exit__(None, None, None)


def run(project, model, message, emit, thinking_level="", attachments=None):
    try:
        import chat_attachments
        files = chat_attachments.validate(attachments or [])
        with Session(project, model, thinking_level) as session:
            return session.turn({"message": message, "attachments": files}, emit)
    except opencode_runtime.SafeError as error:
        emit({"type": "error", "error": str(error)})
        return 1
    except (OSError, ValueError, http.client.HTTPException):
        emit({"type": "error", "error": "OpenCode's private native server could not start. Inspect its log in Tools; existing account and session data were preserved."})
        return 1
