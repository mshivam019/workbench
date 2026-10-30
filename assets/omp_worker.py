"""Resident OMP RPC v2 with user receipts from the shared native snapshot IDs."""
from collections import deque
import json
import os
import signal
import subprocess
import uuid
from providers import ProviderError, omp_auth_arguments, omp_environment, omp_thinking, rpc_frames, validate_thinking
from chat_attachments import image_blocks, text_context


class Session:
    def __init__(self, project, model="", thinking_level=""):
        import cli_sessions
        self.process = None
        self.project = project
        self.model = model
        self.thinking_level = thinking_level
        self.default_thinking = {}
        self.saved = cli_sessions.omp_reference(project)
        self.pending_events = deque()
        if self.saved is None:
            with cli_sessions.omp_session(project, model=model, thinking_level=thinking_level) as (_, state, _, _):
                self.saved = state["sessionFile"]
        env = omp_environment()
        command = ["omp", "--mode", "rpc", "--no-ui", "--no-title", "--no-pty", "--resume", self.saved,
                   "--session-dir", str(cli_sessions.omp_directory(project)), "--cwd", project, *omp_auth_arguments(env)]
        try:
            self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=None,
                                            text=True, env=env, cwd=project, start_new_session=True)
            response = self._call("negotiate_protocol", protocolVersion=2)
            if response.get("protocolVersion") != 2:
                raise ProviderError("OMP does not support the required persistent RPC protocol.")
            self._state()
        except BaseException:
            self.close()
            raise

    def __enter__(self):
        return self

    def __exit__(self, *unused):
        self.close()

    @property
    def pid(self):
        return self.process.pid if self.process is not None else None

    def _send(self, value):
        if self.process is None or self.process.poll() is not None:
            raise ProviderError("OMP stopped. Send a new turn to reopen the same conversation; this turn was not replayed.")
        self.process.stdin.write(json.dumps(value, ensure_ascii=False) + "\n")
        self.process.stdin.flush()

    def _event(self):
        if self.pending_events:
            return self.pending_events.popleft()
        return self._read_event()

    def _read_event(self):
        line = self.process.stdout.readline(2 * 1024 * 1024 + 1)
        if not line or len(line) > 2 * 1024 * 1024:
            raise ProviderError("OMP stopped or exceeded the native event size limit. Partial output was preserved.")
        frame = json.loads(line)
        if frame.get("type") != "rpc_chunk":
            return frame
        if (frame.get("index") != 0 or type(frame.get("count")) is not int or not 0 < frame["count"] <= 4096
                or type(frame.get("byteLength")) is not int or not 0 < frame["byteLength"] <= 64 * 1024 * 1024):
            raise ProviderError("OMP returned an invalid chunked event.")
        frames = [line]
        transport_size = len(line)
        for _ in range(1, frame["count"]):
            part = self.process.stdout.readline(2 * 1024 * 1024 + 1)
            if not part or len(part) > 2 * 1024 * 1024:
                raise ProviderError("OMP returned an incomplete chunked event.")
            transport_size += len(part)
            if transport_size > 96 * 1024 * 1024:
                raise ProviderError("OMP exceeded the chunked event size limit.")
            frames.append(part)
        events = list(rpc_frames("".join(frames)))
        if len(events) != 1:
            raise ProviderError("OMP returned an invalid chunked event.")
        return events[0]

    def _call(self, command, preserve_events=False, **values):
        identity = uuid.uuid4().hex
        self._send({"id": identity, "type": command, **values})
        while True:
            event = self._read_event()
            if event.get("type") == "extension_error" and not preserve_events:
                raise ProviderError("OMP's configured extension failed. Inspect its setup in Tools; no prompt was sent.")
            if event.get("type") == "response" and event.get("id") == identity:
                if event.get("success") is not True:
                    raise ProviderError("OMP rejected " + command + ". Check its account/model setup in Tools; no prompt was sent.")
                return event.get("data", {})
            if preserve_events:
                self.pending_events.append(event)

    def _state(self):
        state = self._call("get_state")
        if state.get("sessionFile") != self.saved:
            raise ProviderError("OMP selected a different native conversation. No prompt was sent.")
        return state

    def _user_ids(self, preserve_events=False):
        from cli_sessions import omp_message_rows
        rows = self._call("get_messages", preserve_events=preserve_events).get("messages")
        return {ident for row, ident, _ in omp_message_rows(rows) if row["role"] == "user"}

    def catalog(self):
        """The selectable catalog from this already-running OMP process, without a new startup."""
        from providers import omp_catalog
        return omp_catalog(self._call("get_available_models"), self._call("get_state"), omp_environment())

    def turn(self, request, emit):
        model = request.get("model", "")
        thinking = request.get("thinkingLevel", "")
        attachments = request.get("attachments", [])
        message = request["message"] + text_context(attachments)
        images = image_blocks(attachments)
        state = self._state()
        selected = state.get("model")
        if model and (not isinstance(selected, dict) or selected.get("provider", "") + "/" + selected.get("id", "") != model):
            provider, separator, model_id = model.partition("/")
            if not separator or not provider or not model_id:
                raise ProviderError("Select an exact OMP provider/model before sending.")
            self._call("set_model", provider=provider, modelId=model_id)
            state = self._state()
            selected = state.get("model")
        if not isinstance(selected, dict) or (model and selected.get("provider", "") + "/" + selected.get("id", "") != model):
            raise ProviderError("OMP did not select the exact requested provider/model. No prompt was sent.")
        model_key = selected.get("provider", "") + "/" + selected.get("id", "")
        if model_key not in self.default_thinking:
            native = selected.get("thinking", {})
            default = native.get("defaultLevel") if isinstance(native, dict) else None
            self.default_thinking[model_key] = default or state.get("thinkingLevel")
        validate_thinking(omp_thinking(selected), thinking)
        level = thinking
        if not level and self.thinking_level:
            level = self.default_thinking[model_key]
        if level and state.get("thinkingLevel") != level:
            self._call("set_thinking_level", level=level)
            if self._state().get("thinkingLevel") != level:
                raise ProviderError("OMP did not apply the requested thinking level. No prompt was sent.")
        self.model, self.thinking_level = model, thinking
        session = state.get("sessionId")
        if not isinstance(session, str) or not session:
            raise ProviderError("OMP omitted its native conversation identity. No prompt was sent.")
        before = self._user_ids()
        recorded = False

        def receipt():
            nonlocal recorded
            if recorded:
                return
            committed = self._user_ids(preserve_events=True) - before
            if len(committed) == 1:
                recorded = True
                emit({"type": "user_identity", "nativeId": "omp:" + session + ":" + committed.pop()})

        identity = uuid.uuid4().hex
        try:
            self._send({"id": identity, "type": "prompt", "message": message, **({"images": images} if images else {})})
            code = self._stream(identity, emit, receipt)
        finally:
            if not recorded and self.process is not None and self.process.poll() is None:
                # A failed or interrupted assistant may still have committed its user.
                try:
                    receipt()
                except (ProviderError, OSError, ValueError, TypeError):
                    pass
        if not code:
            emit({"type": "done", "sessionID": self.saved})
        return code

    def _stream(self, identity, emit, receipt):
        completed, current_has_delta, result, failed = [], False, None, False
        while True:
            event = self._event()
            kind = event.get("type")
            if kind == "response" and event.get("id") == identity and not event.get("success"):
                emit({"type": "error", "error": event.get("error", "OMP rejected the prompt.")})
                return 1
            if kind == "message_start" and event.get("message", {}).get("role") == "assistant":
                current_has_delta = False
            elif kind == "message_update":
                delta = event.get("assistantMessageEvent", {})
                if delta.get("type") == "text_delta" and isinstance(delta.get("delta"), str):
                    if completed and not current_has_delta:
                        emit({"type": "text_delta", "text": "\n", "sessionID": self.saved})
                    current_has_delta = True
                    emit({"type": "text_delta", "text": delta["delta"], "sessionID": self.saved})
            elif kind == "message_end":
                native = event.get("message", {})
                if native.get("role") == "user":
                    receipt()
                if native.get("role") == "assistant":
                    text = "\n".join(part.get("text", "") for part in native.get("content", []) if part.get("type") == "text")
                    if text:
                        completed.append(text)
                        emit({"type": "text", "part": {"text": "\n".join(completed)}, "sessionID": self.saved})
                    if native.get("stopReason") in ("error", "aborted"):
                        failed = True
                        emit({"type": "error", "error": native.get("errorMessage", "OMP's assistant turn failed.")})
            elif kind == "tool_execution_start":
                emit({"type": "tool", "name": event.get("toolName", "tool")})
            elif kind == "extension_error":
                failed = True
                emit({"type": "error", "error": "OMP extension failed: " + str(event.get("error", event.get("message", "unknown error")))})
            elif kind == "prompt_result" and event.get("id") == identity:
                result = event
                if event.get("status") != "completed":
                    failed = True
                    emit({"type": "error", "error": event.get("error", {"message": event.get("status", "unknown status")})})
            if (result is not None and result.get("sessionSettled")) or (kind == "session_settled" and result is not None):
                return 1 if failed else 0

    def close(self):
        process, self.process = self.process, None
        if process is None:
            return
        try:
            process.stdin.close()
        except (OSError, ValueError):
            pass
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                process.wait()
        finally:
            process.stdout.close()
