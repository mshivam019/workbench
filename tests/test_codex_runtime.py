import importlib.util
from contextlib import contextmanager
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "assets" / "codex_runtime.py"
SPEC = importlib.util.spec_from_file_location("codex_runtime", SCRIPT)
codex = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(codex)


class CodexRuntimeTest(unittest.TestCase):
    @contextmanager
    def resident(self, turn_status="completed"):
        server = mock.MagicMock()
        turns = []
        with tempfile.TemporaryDirectory() as directory:
            def request(method, params, handle=None):
                if method in ("thread/start", "thread/resume"):
                    return {"model": "native-model", "thread": {"id": "native-thread", "cwd": directory}}
                if method == "turn/start":
                    turns.append(params)
                    return {"turn": {"id": "turn-" + str(len(turns)), "status": turn_status}}
                raise AssertionError(method)
            server.request.side_effect = request
            with mock.patch.object(codex.Path, "home", return_value=Path(directory)), \
                    mock.patch.object(codex, "_Server", return_value=server) as spawn, \
                    mock.patch.object(codex, "_models", return_value=([
                        {"id": "native-model", "thinkingLevels": ["high"]}], "")):
                with codex.Session(directory, "codex/native-model", "high") as session:
                    yield session, server, spawn, turns
                server.close.assert_called_once()

    def test_two_turns_share_initialized_app_server_and_native_thread(self):
        with self.resident() as (session, server, spawn, turns):
            events = []
            self.assertEqual(session.turn({"message": "first"}, events.append), 0)
            self.assertEqual(session.turn({"message": "second"}, events.append), 0)
            spawn.assert_called_once()
            server.__enter__.assert_called_once()
            server.close.assert_not_called()
            self.assertEqual([params["threadId"] for params in turns], ["native-thread"] * 2)
            self.assertEqual([params["input"][0]["text"] for params in turns], ["first", "second"])
            self.assertTrue(all(params["model"] == "native-model" and params["effort"] == "high" for params in turns))
            self.assertTrue(all(params["approvalPolicy"] == "on-request" for params in turns))
            self.assertEqual([event["sessionID"] for event in events], ["native-thread"] * 2)

    def test_native_images_use_local_image_and_text_attachments_use_paths(self):
        helper = SimpleNamespace(IMAGE_MIMES={"image/png"},
                                 text_context=mock.Mock(return_value="\nRead /private/code.py"))
        with self.resident() as (session, _, _, turns), \
                mock.patch.dict(sys.modules, {"chat_attachments": helper}):
            attachments = [{"path": "/private/code.py", "mime": "text/plain"},
                           {"path": "/private/image.png", "mime": "image/png"}]
            self.assertEqual(session.turn({"message": "inspect", "attachments": attachments}, lambda _: None), 0)
            self.assertEqual(turns[0]["input"], [
                {"type": "text", "text": "inspect\nRead /private/code.py"},
                {"type": "localImage", "path": "/private/image.png"}])
            helper.text_context.assert_called_once_with(attachments)

    def test_unsupported_attachment_rejected_before_turn_start(self):
        helper = SimpleNamespace(IMAGE_MIMES={"image/png"},
                                 text_context=mock.Mock(side_effect=ValueError("unsupported binary attachment")))
        with self.resident() as (session, _, _, turns), \
                mock.patch.dict(sys.modules, {"chat_attachments": helper}):
            with self.assertRaisesRegex(ValueError, "unsupported binary"):
                session.turn({"message": "inspect", "attachments": [{"mime": "application/octet-stream"}]}, lambda _: None)
            self.assertEqual(turns, [])

    def test_explicit_selection_change_requires_reopen_without_prompt(self):
        with self.resident() as (session, _, _, turns):
            with self.assertRaisesRegex(codex.SafeError, "selection changed"):
                session.turn({"message": "not sent", "thinkingLevel": "low"}, lambda _: None)
            self.assertEqual(turns, [])

    def test_failed_turn_never_replays_or_starts_another_process(self):
        with self.resident(turn_status="failed") as (session, _, spawn, turns):
            events = []
            self.assertEqual(session.turn({"message": "once"}, events.append), 1)
            self.assertEqual(len(turns), 1)
            spawn.assert_called_once()
            self.assertTrue(any(event["type"] == "error" for event in events))

    def test_approval_request_is_declined_not_granted(self):
        with self.resident() as (session, server, _, _):
            normal_request = server.request.side_effect
            approval = {"id": "approval", "method": "item/commandExecution/requestApproval", "params": {}}
            def request(method, params, handle=None):
                if method == "turn/start":
                    handle(approval)
                return normal_request(method, params, handle)
            server.request.side_effect = request
            self.assertEqual(session.turn({"message": "edit"}, lambda _: None), 1)
            server.deny.assert_called_once_with(approval)


if __name__ == "__main__":
    unittest.main()
