"""Persistent official agy stream-json transport.

Protocol: https://antigravity.google/docs/cli/headless.md
One init per process, one result per user turn, EOF only when closing. Only
text content blocks are supported by this protocol; terminal media paste is
not an image-input API for headless consumers.
User receipts resolve the stream's DONE user_input step_index against the exact
conversation/project database, using the same ID formatter as history snapshots.
"""
import json
import os
from pathlib import Path
import subprocess


class Session:
    def __init__(self, project, model="", thinking_level=""):
        # Imported lazily so gemini_provider can expose this class without an
        # import cycle, and the metadata/catalog path stays prompt-free.
        from gemini_provider import SafeError, executable
        self._error = SafeError
        self.project = str(Path(project).resolve(strict=True))
        self.model = model
        self.thinking_level = thinking_level
        self.env = dict(os.environ, NO_COLOR="1")
        self.binary = executable(self.env)
        self.process = None
        self.session_id = None
        self._start()

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def _start(self):
        from antigravity_sessions import ensure_session
        from gemini_provider import thinking_metadata
        if not isinstance(self.model, str) or (self.model and
                (not self.model.startswith("agy/") or not self.model[4:])):
            raise self._error("Choose a model from the Antigravity catalog; OMP and OpenCode model IDs cannot be used here.")
        if not isinstance(self.thinking_level, str):
            raise self._error("Choose an Antigravity effort level or CLI default.")
        command = [self.binary, "--input-format", "stream-json", "--output-format", "stream-json"]
        if self.model:
            command.extend(["--model", self.model[4:]])
        if self.thinking_level:
            if not self.model or self.thinking_level not in thinking_metadata(
                    self.binary, self.model[4:], self.project, self.env)["thinkingLevels"]:
                raise self._error("Antigravity does not advertise this effort level for the selected model. Refresh Models or choose CLI default; no prompt was sent.")
            command.extend(["--effort", self.thinking_level])
        session = ensure_session(self.project, self.env, self.binary)
        self.session_id = session
        command.extend(["--conversation", session])
        self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                        stderr=subprocess.DEVNULL, text=True, bufsize=1,
                                        cwd=self.project, env=self.env)
        try:
            event = self._read()
            if (event.get("event") != "init" or event.get("conversation_id") != session or
                    not isinstance(event.get("init"), dict) or
                    event["init"].get("cwd") != self.project):
                raise self._error("Antigravity did not resume the selected conversation/project. No prompt was sent.")
        except BaseException:
            self.close()
            raise

    def _read(self):
        line = self.process.stdout.readline()
        if not line:
            raise self._error("Antigravity closed its native stream before completing the requested operation. Existing conversation and credentials were preserved; send again to start a new native process, not replay this turn.")
        try:
            event = json.loads(line)
            if not isinstance(event, dict):
                raise ValueError()
            return event
        except (ValueError, TypeError):
            raise self._error("Antigravity returned an invalid native stream event. This turn was not retried and existing history was preserved.") from None

    def turn(self, request, emit):
        from chat_attachments import text_context
        from antigravity_sessions import committed_user_identity
        attachments = request.get("attachments", [])
        context = text_context(attachments)
        if any(item.get("mime", "").startswith("image/") for item in attachments):
            raise self._error("Antigravity's official stream-json protocol accepts text only, not native images or file-data blocks. Remove the image or choose an engine with native image input; no prompt was sent. Image paths were not substituted for image data.")
        if self.process is None:
            raise self._error("Antigravity's native session is closed. No prompt was sent.")
        message = request.get("message")
        if not isinstance(message, str):
            raise self._error("Antigravity requires a text message. No prompt was sent.")
        content = message + context
        user_index = None
        try:
            self.process.stdin.write(json.dumps({"event": "user", "message": {"content": content}}) + "\n")
            self.process.stdin.flush()
            while True:
                event = self._read()
                kind = event.get("event")
                if kind == "step_update":
                    step = event.get("step_update")
                    if not isinstance(step, dict) or step.get("conversation_id") != self.session_id:
                        raise self._error("Antigravity returned a step for a different conversation. This turn was not retried and native history was preserved.")
                    if step.get("step_type") == "user_input" and step.get("state") == "DONE":
                        index = step.get("step_index")
                        if type(index) is not int or index < 0 or (user_index is not None and index != user_index):
                            raise self._error("Antigravity did not identify exactly one accepted user step for this turn. No guessed identity was used.")
                        user_index = index
                    if step.get("step_type") == "agent_response" and isinstance(step.get("text_delta"), str):
                        emit({"type": "text_delta", "text": step["text_delta"], "sessionID": self.session_id})
                    elif step.get("step_type") == "tool" and step.get("state") == "ACTIVE":
                        emit({"type": "tool", "name": step.get("tool_name", "tool")})
                elif kind == "result":
                    result = event.get("result")
                    if not isinstance(result, dict) or result.get("conversation_id") != self.session_id:
                        raise self._error("Antigravity returned a different conversation ID. This turn was not retried and native history was preserved.")
                    if user_index is not None:
                        emit({"type": "user_identity", "nativeId": committed_user_identity(
                            self.project, self.session_id, user_index)})
                    elif result.get("status") == "SUCCESS":
                        raise self._error("Antigravity completed this turn without identifying its accepted native user step. Native history was preserved and no guessed identity was used.")
                    if result.get("status") != "SUCCESS":
                        self.close()
                        emit({"type": "error", "error": "Antigravity did not complete the turn. Inspect its private Tools terminal for sign-in, quota or permission errors. Existing conversations and credentials were preserved; this turn was not retried."})
                        return 1
                    if isinstance(result.get("response"), str) and result["response"]:
                        emit({"type": "text", "part": {"text": result["response"]}, "sessionID": self.session_id})
                    emit({"type": "done", "sessionID": self.session_id})
                    # Never wait for EOF here: agy stays alive for the next send.
                    return 0
                elif kind == "init":
                    raise self._error("Antigravity unexpectedly reinitialized its native conversation. This turn was not retried.")
        except (OSError, ValueError) as error:
            self.close()
            raise self._error("Antigravity's native stream could not complete this turn. Existing history was preserved and the prompt was not replayed.") from error
        except Exception:
            self.close()
            raise

    def close(self):
        process, self.process = self.process, None
        if process is None:
            return
        try:
            if process.stdin is not None and not process.stdin.closed:
                try:
                    process.stdin.close()
                except OSError:
                    pass
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
        finally:
            if process.stdout is not None:
                process.stdout.close()
