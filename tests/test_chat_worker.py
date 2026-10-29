import io
import json
from contextlib import contextmanager, nullcontext
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

ASSETS = Path(__file__).resolve().parents[1] / "assets"
sys.path.insert(0, str(ASSETS))
import chat
import chat_attachments
import omp_worker
import cli_sessions
from providers import ProviderError


class ChatWorkerTest(unittest.TestCase):
    def run_worker(self, engine="omp", models=("provider/model", "provider/model"), exits=(0, 0)):
        instances = []
        calls = []
        lock_state = {"held": False}

        @contextmanager
        def locked():
            lock_state["held"] = True
            try:
                yield
            finally:
                self.assertTrue(all(instance.closed for instance in instances))
                lock_state["held"] = False

        class Session:
            pid = 4321

            def __init__(self, project, model, thinking):
                self.closed = False
                instances.append(self)

            def turn(self, request, emit):
                calls.append((self, request["id"]))
                emit({"type": "text_delta", "text": request["message"]})
                return exits[len(calls) - 1]

            def close(self):
                if not lock_state["held"]:
                    raise AssertionError("Native process must be reaped before releasing conversation_lock")
                self.closed = True

        with tempfile.TemporaryDirectory() as directory:
            requests = [{"id": str(index), "engine": engine, "project": directory,
                         "model": model, "thinkingLevel": "", "message": "turn"}
                        for index, model in enumerate(models)]
            output = io.StringIO()
            with mock.patch.object(chat.sys, "stdin", io.StringIO("".join(json.dumps(value) + "\n" for value in requests))), \
                    mock.patch.object(chat.sys, "stdout", output), \
                    mock.patch.object(chat, "conversation_lock", return_value=locked()), \
                    mock.patch.object(chat.importlib, "import_module", return_value=SimpleNamespace(Session=Session)):
                self.assertEqual(chat.worker(engine, directory), 0)
        return instances, calls, [json.loads(line) for line in output.getvalue().splitlines()]

    def test_two_turns_keep_same_native_session_and_correlate_end_frames(self):
        instances, calls, events = self.run_worker()
        self.assertEqual(len(instances), 1)
        self.assertIs(calls[0][0], calls[1][0])
        self.assertTrue(instances[0].closed)
        self.assertEqual([value for value in events if value["type"] == "turn_end"],
                         [{"type": "turn_end", "turnId": "0", "exit": 0},
                          {"type": "turn_end", "turnId": "1", "exit": 0}])
        deltas = [value for value in events if value["type"] == "text_delta"]
        self.assertNotEqual(deltas[0]["messageID"], deltas[1]["messageID"])
        self.assertEqual([value["turnId"] for value in deltas], ["0", "1"])
        self.assertTrue(all("argv" not in value for value in events))

    def test_failed_turn_is_never_replayed_and_next_send_can_reopen(self):
        instances, calls, events = self.run_worker(exits=(1, 0))
        self.assertEqual(len(instances), 2)
        self.assertEqual([identity for _, identity in calls], ["0", "1"])
        self.assertTrue(all(instance.closed for instance in instances))
        self.assertEqual([value["exit"] for value in events if value["type"] == "turn_end"], [1, 0])

    def test_only_explicit_non_omp_selection_change_restarts_adapter(self):
        instances, _, _ = self.run_worker("claude", models=("claude/one", "claude/two"))
        self.assertEqual(len(instances), 2)
        instances, _, _ = self.run_worker("omp", models=("provider/one", "provider/two"))
        self.assertEqual(len(instances), 1)

    def test_no_turn_does_not_start_native_cli(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(chat.sys, "stdin", io.StringIO("")), \
                mock.patch.object(chat, "conversation_lock", return_value=nullcontext()), \
                mock.patch.object(chat.importlib, "import_module") as load:
            self.assertEqual(chat.worker("omp", directory), 0)
            load.assert_not_called()


class AttachmentTest(unittest.TestCase):
    def test_private_regular_file_and_attachment_only_turn(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / "imported.txt"
            path.write_text("hello")
            value = {"path": str(path), "name": "notes é.txt", "mime": "text/plain", "size": 5}
            with mock.patch.object(chat_attachments, "ROOT", root):
                validated = chat_attachments.validate([value])
                self.assertEqual(validated, [value])
                self.assertIn(str(path), chat_attachments.text_context(validated))
                request = chat.validate_request({"engine": "omp", "project": directory,
                                                 "message": "", "attachments": [value]})
                self.assertEqual(request["attachments"], validated)

    def test_rejects_uri_symlink_changed_size_and_outside_private_root(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / "imports"
            root.mkdir()
            outside = Path(directory) / "secret"
            outside.write_text("private")
            link = root / "link"
            link.symlink_to(outside)
            path = root / "real"
            path.write_text("text")
            with mock.patch.object(chat_attachments, "ROOT", root):
                for candidate, size in (("content://private/token", 0), (str(outside), 7),
                                        (str(link), 7), (str(path), 3)):
                    with self.subTest(path=candidate), self.assertRaises(ProviderError):
                        chat_attachments.validate([{"path": candidate, "name": "file.txt", "mime": "text/plain", "size": size}])

    def test_binary_not_silently_dropped(self):
        with self.assertRaises(ProviderError):
            chat_attachments.text_context([{"path": "/private/archive.zip", "name": "archive.zip", "mime": "application/zip", "size": 8}])

    def test_bounds_and_native_image_payload(self):
        with self.assertRaises(ProviderError):
            chat_attachments.validate([{}] * (chat_attachments.MAX_FILES + 1))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            path = root / "image.png"
            path.write_bytes(b"image")
            value = {"path": str(path), "name": "image.png", "mime": "image/png", "size": 5}
            with mock.patch.object(chat_attachments, "ROOT", root):
                validated = chat_attachments.validate([value])
                self.assertEqual(chat_attachments.image_blocks(validated),
                                 [{"type": "image", "mimeType": "image/png", "data": "aW1hZ2U="}])
                self.assertEqual(chat_attachments.text_context(validated), "")
                with path.open("wb") as output:
                    output.truncate(chat_attachments.MAX_FILE + 1)
                with self.assertRaises(ProviderError):
                    chat_attachments.validate([dict(value, size=chat_attachments.MAX_FILE + 1)])



class OmpResidentTest(unittest.TestCase):
    def test_rpc_process_keeps_stdin_open_after_settled_results_and_switches_live(self):
        frames, commands, messages = [], [], []
        state = {"sessionId": "native-session", "sessionFile": "/native/saved.jsonl", "thinkingLevel": "low",
                 "model": {"provider": "provider", "id": "one", "reasoning": True,
                           "thinking": {"efforts": ["low", "high"], "defaultLevel": "low"}}}

        class Input:
            closed = False

            def write(self, line):
                command = json.loads(line)
                commands.append(command)
                kind = command["type"]
                if kind == "set_model":
                    state["model"]["id"] = command["modelId"]
                if kind == "set_thinking_level":
                    state["thinkingLevel"] = command["level"]
                data = {"protocolVersion": 2} if kind == "negotiate_protocol" else state if kind == "get_state" else {"messages": messages} if kind == "get_messages" else {}
                frames.append(json.dumps({"type": "response", "id": command["id"], "success": True, "data": data}) + "\n")
                if kind == "prompt":
                    messages.append({"role": "user", "timestamp": len(messages), "content": command["message"]})
                    frames.append(json.dumps({"type": "prompt_result", "id": command["id"], "status": "completed", "sessionSettled": False}) + "\n")
                    frames.append('{"type":"session_settled"}\n')

            def flush(self):
                pass

            def close(self):
                self.closed = True

        process = mock.Mock()
        process.pid = 2468
        process.stdin = Input()
        process.poll.return_value = None
        process.stdout.readline.side_effect = lambda *args: frames.pop(0) if frames else ""
        sessions = SimpleNamespace(omp_reference=lambda project: state["sessionFile"], omp_directory=lambda project: "/native",
                                   omp_message_rows=cli_sessions.omp_message_rows)
        with mock.patch.dict(sys.modules, {"cli_sessions": sessions}), \
                mock.patch.object(omp_worker, "omp_environment", return_value={}), \
                mock.patch.object(omp_worker, "omp_auth_arguments", return_value=[]), \
                mock.patch.object(omp_worker.subprocess, "Popen", return_value=process) as spawn:
            with omp_worker.Session("/project", "provider/one", "") as session:
                # Startup performs only handshake/state, not a prompt.
                self.assertFalse(any(command["type"] == "prompt" for command in commands))
                events = []
                for model, thinking in (("provider/one", ""), ("provider/two", "high")):
                    self.assertEqual(session.turn({"message": "hello", "model": model,
                                                   "thinkingLevel": thinking}, events.append), 0)
                    self.assertFalse(process.stdin.closed)
                spawn.assert_called_once()
                self.assertEqual(session.pid, 2468)
                self.assertEqual(len([event for event in events if event["type"] == "done"]), 2)
                identities = [event["nativeId"] for event in events if event["type"] == "user_identity"]
                self.assertEqual(len(set(identities)), 2, "Repeated text must retain distinct native user identities")
                self.assertTrue(all(value.startswith("omp:native-session:") for value in identities))
                self.assertEqual(len([command for command in commands if command["type"] == "set_model"]), 1)
                self.assertEqual(len([command for command in commands if command["type"] == "prompt"]), 2)
            self.assertTrue(process.stdin.closed)
            process.wait.assert_called_once()


if __name__ == "__main__":
    unittest.main()
