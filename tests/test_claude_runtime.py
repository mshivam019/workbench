import importlib.util
from contextlib import contextmanager
import json
from pathlib import Path
import io
import queue
import sys
import tempfile
import unittest
from unittest import mock
from types import SimpleNamespace


SCRIPT = Path(__file__).resolve().parents[1] / "assets" / "claude_runtime.py"
SPEC = importlib.util.spec_from_file_location("claude_runtime", SCRIPT)
claude = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(claude)


class ClaudeRuntimeTest(unittest.TestCase):
    @contextmanager
    def resident(self, frames, model="claude/sonnet", thinking_level=""):
        native_id = "11111111-1111-4111-8111-111111111111"
        incoming = queue.Queue()
        incoming.put({"type": "control_response", "response": {
            "subtype": "success", "request_id": "workbench_initialize",
            "response": {"models": [{"value": "sonnet", "displayName": "Sonnet",
                                     "resolvedModel": "claude-sonnet-native",
                                     "supportsEffort": True,
                                     "supportedEffortLevels": ["low", "high"]}]}}})
        for frame in frames:
            incoming.put(dict(frame, session_id=native_id) if frame.get("type") != "control_request" else frame)
        process = mock.Mock()
        process.stdin = io.StringIO()
        process.poll.return_value = None
        native_sessions = SimpleNamespace(
            claude_session=mock.Mock(return_value=(native_id, "", {"PATH": "/bin"})),
            _claude_transcript=mock.Mock(return_value=None))
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(claude.Path, "home", return_value=Path(directory)), \
                mock.patch.object(claude, "_environment", return_value={"PATH": "/bin"}), \
                mock.patch.object(claude, "_executable", return_value="/bin/claude"), \
                mock.patch.object(claude.queue, "Queue", return_value=incoming), \
                mock.patch.object(claude.threading, "Thread"), \
                mock.patch.object(claude.subprocess, "Popen", return_value=process) as spawn, \
                mock.patch.object(claude, "_stop") as stop, \
                mock.patch.dict(sys.modules, {"cli_sessions": native_sessions}):
            with claude.Session(directory, model, thinking_level) as session:
                yield session, process, spawn, stop
            stop.assert_called_once_with(process)

    def test_resident_initializes_once_and_keeps_input_open_between_results(self):
        frames = [{"type": "system", "subtype": "init", "model": "claude-sonnet-native"},
                  {"type": "result", "subtype": "success", "result": "first"},
                  {"type": "result", "subtype": "success", "result": "second"}]
        with self.resident(frames, thinking_level="high") as (session, process, spawn, stop):
            events = []
            self.assertEqual(session.turn({"message": "one"}, events.append), 0)
            self.assertFalse(process.stdin.closed)
            self.assertEqual(session.turn({"message": "two"}, events.append), 0)
            self.assertFalse(process.stdin.closed)
            stop.assert_not_called()
            spawn.assert_called_once()
            sent = [json.loads(line) for line in process.stdin.getvalue().splitlines()]
            self.assertEqual([frame["type"] for frame in sent], ["control_request", "user", "user"])
            self.assertEqual(sent[1]["session_id"], sent[2]["session_id"])
            self.assertEqual([frame["message"]["content"] for frame in sent[1:]], ["one", "two"])
            self.assertEqual(len([event for event in events if event["type"] == "done"]), 2)
            command = spawn.call_args.args[0]
            self.assertEqual(command[command.index("--effort") + 1], "high")
            self.assertNotIn("--dangerously-skip-permissions", command)
            self.assertNotIn("--fallback-model", command)

    def test_resident_declines_permission_without_closing_or_approving(self):
        frames = [{"type": "control_request", "request_id": "approval-1",
                   "request": {"subtype": "can_use_tool", "tool_name": "Bash"}},
                  {"type": "result", "subtype": "success", "result": "not approved"}]
        with self.resident(frames) as (session, process, _, _):
            events = []
            self.assertEqual(session.turn({"message": "edit"}, events.append), 1)
            sent = [json.loads(line) for line in process.stdin.getvalue().splitlines()]
            self.assertEqual(sent[-1]["response"]["response"]["behavior"], "deny")
            self.assertTrue(any(event["type"] == "error" for event in events))
            self.assertFalse(process.stdin.closed)

    def test_resident_sends_native_image_blocks_and_text_paths(self):
        helper = SimpleNamespace(
            text_context=mock.Mock(return_value="\nRead /private/file.txt"),
            image_blocks=mock.Mock(return_value=[{"type": "image", "mimeType": "image/png", "data": "aW1hZ2U="}]))
        with self.resident([{"type": "result", "subtype": "success", "result": "image"}]) as (session, process, _, _), \
                mock.patch.dict(sys.modules, {"chat_attachments": helper}):
            attachments = [{"path": "/private/file.txt"}, {"path": "/private/image.png"}]
            self.assertEqual(session.turn({"message": "inspect", "attachments": attachments}, lambda _: None), 0)
            sent = [json.loads(line) for line in process.stdin.getvalue().splitlines()][-1]
            self.assertEqual(sent["message"]["content"], [
                {"type": "text", "text": "inspect\nRead /private/file.txt"},
                {"type": "image", "source": {"type": "base64", "media_type": "image/png", "data": "aW1hZ2U="}}])
            helper.text_context.assert_called_once_with(attachments)
            helper.image_blocks.assert_called_once_with(attachments)

    def test_resident_rejects_selection_change_before_writing_user_frame(self):
        with self.resident([]) as (session, process, _, _):
            with self.assertRaisesRegex(claude.SafeError, "selection changed"):
                session.turn({"message": "not sent", "model": "claude/other"}, lambda _: None)
            self.assertEqual(len(process.stdin.getvalue().splitlines()), 1)

    def test_resident_rejects_changed_occ_account_before_writing_user_frame(self):
        with self.resident([]) as (session, process, _, _), \
                mock.patch.object(claude, "_environment", return_value={"CLAUDE_CODE_OAUTH_TOKEN": "changed-test-token"}):
            with self.assertRaisesRegex(claude.SafeError, "account changed"):
                session.turn({"message": "not sent"}, lambda _: None)
            self.assertEqual(len(process.stdin.getvalue().splitlines()), 1)

    def test_resident_rejects_unknown_native_model_even_without_effort(self):
        with self.assertRaisesRegex(claude.SafeError, "native catalog"):
            with self.resident([], model="claude/unknown"):
                self.fail("Unknown model must fail before any user frame.")

    def test_catalog_uses_initialize_without_a_user_prompt(self):
        process = mock.Mock(returncode=0)
        process.communicate.return_value = (json.dumps({
            "type": "control_response", "response": {
                "subtype": "success", "request_id": "workbench_initialize",
                "response": {"models": [{"value": "custom/native-model", "displayName": "Configured model"}]}
            }}), None)
        with mock.patch.object(claude, "_environment", return_value={"PATH": "/bin"}), \
                mock.patch.object(claude, "_executable", return_value="/bin/claude"), \
                mock.patch.object(claude, "_project", return_value="/project"), \
                mock.patch.object(claude.subprocess, "Popen", return_value=process) as spawn:
            result = claude.catalog({"project": "/project"}, {})
        self.assertEqual(result["providers"][0]["models"][0]["id"], "custom/native-model")
        self.assertEqual(result["defaultModel"], "")
        payload = process.communicate.call_args.args[0]
        self.assertEqual([json.loads(line)["type"] for line in payload.splitlines()], ["control_request"])
        self.assertIn("--no-session-persistence", spawn.call_args.args[0])
        self.assertNotIn("--bare", spawn.call_args.args[0])

    def test_only_native_model_namespace_is_removed(self):
        self.assertEqual(claude._model("claude/custom/native-model"), "custom/native-model")
        self.assertEqual(claude._model("custom/native-model"), "custom/native-model")
        with self.assertRaises(claude.SafeError):
            claude._model("claude/")

    def test_selected_occ_uses_native_oauth_without_mutating_source(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            token_file = home / ".config/claude/oauth-token-cc"
            token_file.parent.mkdir(parents=True)
            token_file.write_text("selected-test-token\n")
            source = {"PATH": "/bin", "ANTHROPIC_API_KEY": "different-test-key",
                      "CLAUDE_CODE_USE_VERTEX": "1"}
            with mock.patch.object(claude.Path, "home", return_value=home):
                env = claude._environment(source)
        self.assertEqual(env["CLAUDE_CODE_OAUTH_TOKEN"], "selected-test-token")
        self.assertNotIn("ANTHROPIC_API_KEY", env)
        self.assertNotIn("CLAUDE_CODE_USE_VERTEX", env)
        self.assertIn("ANTHROPIC_API_KEY", source)
        self.assertNotIn("selected-test-token", " ".join(claude._command("claude")))

    def test_native_deltas_then_final_replacement_without_duplicates(self):
        events = []
        output = claude._Output(events.append)
        output.event({"type": "stream_event", "event": {"type": "message_start"}}, {})
        for text in ("hello", " world"):
            output.event({"type": "stream_event", "event": {
                "type": "content_block_delta", "delta": {"type": "text_delta", "text": text}}}, {})
        output.event({"type": "assistant", "message": {"content": [{"type": "text", "text": "hello world"}]}}, {})
        output.event({"type": "result", "subtype": "success", "is_error": False,
                      "result": "hello world", "permission_denials": []}, {})
        self.assertEqual(output.finish({}, 0), 0)
        self.assertEqual([event["text"] for event in events if event["type"] == "text_delta"], ["hello", " world"])
        self.assertEqual([event["part"]["text"] for event in events if event["type"] == "text"], ["hello world"])
        self.assertEqual(events[-1]["type"], "done")

    def test_subagent_text_is_not_mixed_into_main_answer(self):
        events = []
        output = claude._Output(events.append)
        output.event({"type": "stream_event", "parent_tool_use_id": "agent-tool", "event": {
            "type": "content_block_delta", "delta": {"type": "text_delta", "text": "nested"}}}, {})
        output.event({"type": "assistant", "parent_tool_use_id": "agent-tool",
                      "message": {"content": [{"type": "text", "text": "nested"}]}}, {})
        self.assertEqual(events, [])

    def test_permission_denial_cannot_be_reported_as_success(self):
        events = []
        output = claude._Output(events.append)
        output.event({"type": "result", "subtype": "success", "is_error": False,
                      "result": "I could not edit the file.", "permission_denials": [
                          {"tool_name": "Edit", "tool_input": {"file_path": "file"}}]}, {})
        self.assertEqual(output.finish({}, 0), 1)
        error = next(event["error"] for event in events if event["type"] == "error")
        self.assertIn("approval", error)
        self.assertIn("did not bypass", error)

    def test_native_api_error_with_success_subtype_still_reports_error(self):
        events = []
        output = claude._Output(events.append)
        output.event({"type": "result", "subtype": "success", "is_error": True,
                      "result": "API Error: authentication failed selected-test-token", "errors": []}, {})
        self.assertEqual(output.finish({"CLAUDE_CODE_OAUTH_TOKEN": "selected-test-token"}, 0), 1)
        self.assertFalse(any(event["type"] == "text" for event in events))
        error = next(event["error"] for event in events if event["type"] == "error")
        self.assertIn("authentication failed", error)
        self.assertNotIn("selected-test-token", error)

    def test_selected_account_is_confirmed_before_inference(self):
        with mock.patch.object(claude.Path, "is_file", return_value=True):
            env = {"CLAUDE_CODE_OAUTH_TOKEN": "selected-test-token"}
            claude._check_account({"account": {
                "tokenSource": "CLAUDE_CODE_OAUTH_TOKEN", "apiProvider": "firstParty"}}, env)
            for account in ({"tokenSource": "claude.ai"},
                            {"tokenSource": "CLAUDE_CODE_OAUTH_TOKEN", "apiProvider": "gateway"},
                            {"tokenSource": "none", "apiKeySource": "apiKeyHelper"}):
                with self.assertRaisesRegex(claude.SafeError, "requested occ.*no message was sent"):
                    claude._check_account({"account": account}, env)

    def test_missing_cli_never_invents_models(self):
        with mock.patch.object(claude.shutil, "which", return_value=None):
            with self.assertRaisesRegex(claude.SafeError, "not installed.*Tools"):
                claude._executable({"PATH": "/missing"})


if __name__ == "__main__":
    unittest.main()
