import io
import json
from contextlib import nullcontext
from pathlib import Path
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

ASSETS = Path(__file__).resolve().parents[1] / "assets"
sys.path.insert(0, str(ASSETS))
import chat
import checkpoints
import workspace
import claude_runtime as claude
import codex_runtime as codex


def git(root, *args):
    return subprocess.run(["git", *args], cwd=root, check=True, capture_output=True, text=True).stdout


def repository(directory):
    git(directory, "init", "-q")
    (Path(directory) / "kept.txt").write_text("original\n")
    (Path(directory) / "removed.txt").write_text("removed by agent\n")
    git(directory, "add", "-A")
    git(directory, "-c", "user.name=test", "-c", "user.email=test@example.invalid", "commit", "-qm", "base")


class WorkerApprovalTest(unittest.TestCase):
    def run_turn(self, turn, replies, permissions="ask", project=None):
        """Runs one worker turn; `replies` are stdin lines after the turn request."""
        with tempfile.TemporaryDirectory() as directory:
            root = project(directory) if project else directory

            class Session:
                pid = 1

                def __init__(self, *_):
                    pass

                def turn(self, request, emit):
                    return turn(request, emit, root)

                def close(self):
                    pass

            request = {"id": "turn-1", "engine": "codex", "project": root, "model": "m",
                       "thinkingLevel": "", "message": "go", "permissions": permissions}
            stdin = io.StringIO("".join(json.dumps(value) + "\n" for value in [request, *replies]))
            output = io.StringIO()
            with mock.patch.object(chat.sys, "stdin", stdin), mock.patch.object(chat.sys, "stdout", output), \
                    mock.patch.object(chat, "conversation_lock", return_value=nullcontext()), \
                    mock.patch.object(chat.importlib, "import_module", return_value=SimpleNamespace(Session=Session)):
                chat.worker("codex", str(Path(root).resolve()))
            return [json.loads(line) for line in output.getvalue().splitlines()]

    def test_ask_mode_waits_for_the_matching_decision(self):
        decisions = []
        def turn(request, emit, _):
            decisions.append(request["approve"]("command", "Run a command", "$ rm -rf build"))
            return 0
        events = self.run_turn(turn, [
            {"op": "approval", "turnId": "turn-1", "requestId": "approval-9", "decision": "allow"},
            {"op": "approval", "turnId": "other-turn", "requestId": "approval-1", "decision": "allow"},
            {"op": "approval", "turnId": "turn-1", "requestId": "approval-1", "decision": "always"}])
        self.assertEqual(decisions, ["always"])
        asked = next(event for event in events if event["type"] == "approval")
        self.assertEqual((asked["title"], asked["detail"], asked["turnId"]), ("Run a command", "$ rm -rf build", "turn-1"))
        resolved = next(event for event in events if event["type"] == "approval_resolved")
        self.assertEqual(resolved["decision"], "always")

    def test_closed_input_denies_a_pending_approval(self):
        decisions = []
        def turn(request, emit, _):
            decisions.append(request["approve"]("edit", "Edit files"))
            return 0
        self.run_turn(turn, [])
        self.assertEqual(decisions, ["deny"])

    def test_allow_all_grants_without_asking(self):
        decisions = []
        def turn(request, emit, _):
            decisions.append(request["approve"]("command", "Run a command", "$ make"))
            return 0
        events = self.run_turn(turn, [], permissions="all")
        self.assertEqual(decisions, ["allow"])
        self.assertFalse(any(event["type"] == "approval" for event in events))

    def test_unknown_permission_mode_falls_back_to_asking(self):
        decisions = []
        def turn(request, emit, _):
            decisions.append(request["approve"]("command", "Run a command"))
            return 0
        events = self.run_turn(turn, [], permissions="everything")
        self.assertEqual(decisions, ["deny"])
        self.assertTrue(any(event["type"] == "approval" for event in events))

    def test_turn_that_changes_files_reports_a_checkpoint_before_turn_end(self):
        def project(directory):
            repository(directory)
            return directory
        def turn(request, emit, root):
            (Path(root) / "kept.txt").write_text("agent edit\n")
            (Path(root) / "removed.txt").unlink()
            (Path(root) / "added.txt").write_text("new\n")
            return 0
        events = self.run_turn(turn, [], project=project)
        types = [event["type"] for event in events]
        self.assertLess(types.index("checkpoint"), types.index("turn_end"))
        checkpoint = events[types.index("checkpoint")]
        self.assertEqual(checkpoint["count"], 3)
        self.assertEqual({row["path"]: row["status"] for row in checkpoint["files"]},
                         {"kept.txt": "M", "removed.txt": "D", "added.txt": "A"})

    def test_turn_without_file_changes_reports_no_checkpoint(self):
        def project(directory):
            repository(directory)
            return directory
        events = self.run_turn(lambda request, emit, root: 0, [], project=project)
        self.assertFalse(any(event["type"] == "checkpoint" for event in events))


class CheckpointUndoTest(unittest.TestCase):
    def test_review_uses_frozen_snapshots_and_literal_paths_without_staging(self):
        with tempfile.TemporaryDirectory() as directory:
            repository(directory)
            root = Path(directory)
            page = root / "[id].tsx"
            page.write_text("original\n")
            before = checkpoints.snapshot(directory)
            page.write_text("agent change\n")
            (root / "i.tsx").write_text("unrelated file\n")
            after = checkpoints.snapshot(directory)
            page.write_text("my newer change\n")
            git(directory, "add", "--", "kept.txt", "i.tsx")
            staged = git(directory, "diff", "--cached")
            request = dict(op="review-turn", project=directory, before=before, after=after)
            first = workspace.main(dict(request, index=0))
            self.assertEqual((first["path"], first["count"]), ("[id].tsx", 2))
            self.assertIn("-original\n+agent change", first["diff"])
            self.assertNotIn("unrelated file", first["diff"])
            self.assertNotIn("my newer change", first["diff"])
            self.assertIn("+unrelated file", workspace.main(dict(request, index=1))["diff"])
            with self.assertRaisesRegex(ValueError, "Choose a file"):
                workspace.main(dict(request, index=-1))
            self.assertEqual(staged, git(directory, "diff", "--cached"))
            self.assertEqual(page.read_text(), "my newer change\n")
            self.assertEqual(checkpoints.undo(directory, before, after), (["i.tsx"], ["[id].tsx"]))
            self.assertEqual(page.read_text(), "my newer change\n")

    def test_undo_keeps_a_recreated_ignored_file(self):
        with tempfile.TemporaryDirectory() as directory:
            repository(directory)
            root = Path(directory)
            path = root / "local.txt"
            path.write_text("before\n")
            before = checkpoints.snapshot(directory)
            path.unlink()
            (root / ".gitignore").write_text("local.txt\n")
            after = checkpoints.snapshot(directory)
            path.write_text("new local work\n")
            result = workspace.main(dict(op="undo-turn", project=directory, before=before, after=after, messageId="reply"))
            self.assertEqual(result["messageId"], "reply")
            self.assertEqual(result["skipped"], ["local.txt"])
            self.assertEqual(path.read_text(), "new local work\n")

    def test_review_handles_binary_and_oversized_files_and_bounds_long_diffs(self):
        with tempfile.TemporaryDirectory() as directory:
            repository(directory)
            root = Path(directory)
            before = checkpoints.snapshot(directory)
            (root / "a.bin").write_bytes(b"\0binary")
            (root / "b.txt").write_text("large" * 220000)
            (root / "c.txt").write_text("line\n" * 3000)
            after = checkpoints.snapshot(directory)
            self.assertIn("Binary", checkpoints.review(directory, before, after, 0)["note"])
            self.assertIn("1 MiB", checkpoints.review(directory, before, after, 1)["note"])
            partial = checkpoints.review(directory, before, after, 2)
            self.assertTrue(partial["truncated"])
            self.assertLessEqual(len(partial["diff"].splitlines()), 2000)

    def test_undo_restores_turn_changes_and_keeps_later_user_edits(self):
        with tempfile.TemporaryDirectory() as directory:
            repository(directory)
            root = Path(directory)
            (root / "user-later.txt").write_text("before turn\n")
            git(directory, "add", "user-later.txt")
            staged = git(directory, "diff", "--cached", "--name-only")
            before = checkpoints.snapshot(directory)
            (root / "kept.txt").write_text("agent edit\n")
            (root / "removed.txt").unlink()
            (root / "nested/dir").mkdir(parents=True)
            (root / "nested/dir/added.txt").write_text("new\n")
            (root / "user-later.txt").write_text("agent edit\n")
            after = checkpoints.snapshot(directory)
            (root / "user-later.txt").write_text("user edit after the turn\n")
            head = git(directory, "rev-parse", "HEAD")

            restored, skipped = checkpoints.undo(directory, before, after)

            self.assertEqual(sorted(restored), ["kept.txt", "nested/dir/added.txt", "removed.txt"])
            self.assertEqual(skipped, ["user-later.txt"])
            self.assertEqual((root / "kept.txt").read_text(), "original\n")
            self.assertEqual((root / "removed.txt").read_text(), "removed by agent\n")
            self.assertFalse((root / "nested").exists())
            self.assertEqual((root / "user-later.txt").read_text(), "user edit after the turn\n")
            self.assertEqual(git(directory, "rev-parse", "HEAD"), head)
            self.assertEqual(git(directory, "diff", "--cached", "--name-only"), staged)

    def test_snapshot_skips_non_git_projects(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertIsNone(checkpoints.snapshot(directory))

    def test_undo_rejects_malformed_checkpoint_ids(self):
        with tempfile.TemporaryDirectory() as directory:
            repository(directory)
            with self.assertRaisesRegex(ValueError, "invalid"):
                checkpoints.undo(directory, "HEAD", "--output=/tmp/x")


class CodexApprovalTest(unittest.TestCase):
    def turn(self, server_request, approve):
        server = mock.MagicMock()
        turns = []
        with tempfile.TemporaryDirectory() as directory:
            def request(method, params, handle=None):
                if method in ("thread/start", "thread/resume"):
                    return {"thread": {"id": "thread", "cwd": directory}}
                if method == "turn/start":
                    turns.append(params)
                    if server_request is not None:
                        handle(server_request)
                        handle({"method": "item/completed", "params": {"threadId": "thread", "turnId": "turn-1", "item": {
                            "type": "commandExecution", "id": "item-1", "status": "declined"}}})
                    return {"turn": {"id": "turn-1", "status": "completed"}}
                raise AssertionError(method)
            server.request.side_effect = request
            with mock.patch.object(codex.Path, "home", return_value=Path(directory)), \
                    mock.patch.object(codex, "_Server", return_value=server), \
                    mock.patch.object(codex, "_models", return_value=([{"id": "native", "thinkingLevels": []}], "")):
                with codex.Session(directory, "codex/native", "") as session:
                    exit_code = session.turn({"message": "go", "approve": approve}, lambda _: None)
        return exit_code, server, turns

    def test_user_choice_is_sent_as_codex_decision(self):
        frame = {"id": 7, "method": "item/commandExecution/requestApproval",
                 "params": {"threadId": "thread", "turnId": "turn-1", "itemId": "item-1", "command": ["pytest", "-q"]}}
        for choice, wire in (("allow", "accept"), ("always", "acceptForSession")):
            approve = mock.Mock(return_value=choice, mode="ask")
            _, server, _ = self.turn(frame, approve)
            server.send.assert_any_call({"id": 7, "result": {"decision": wire}})
            self.assertIn("$ pytest -q", approve.call_args.args[2])

    def test_user_deny_declines_without_failing_the_turn(self):
        frame = {"id": 7, "method": "item/commandExecution/requestApproval",
                 "params": {"threadId": "thread", "turnId": "turn-1", "itemId": "item-1"}}
        exit_code, server, _ = self.turn(frame, mock.Mock(return_value="deny", mode="ask"))
        server.send.assert_any_call({"id": 7, "result": {"decision": "decline"}})
        server.deny.assert_not_called()
        self.assertEqual(exit_code, 0)

    def test_allow_all_disables_codex_prompts_and_sandbox(self):
        _, _, turns = self.turn(None, mock.Mock(mode="all"))
        self.assertEqual(turns[0]["approvalPolicy"], "never")
        self.assertEqual(turns[0]["sandboxPolicy"], {"type": "dangerFullAccess"})

    def test_ask_mode_keeps_the_workspace_sandbox(self):
        _, _, turns = self.turn(None, mock.Mock(mode="ask"))
        self.assertEqual(turns[0]["approvalPolicy"], "on-request")
        self.assertEqual(turns[0]["sandboxPolicy"]["type"], "workspaceWrite")


class ClaudeApprovalTest(unittest.TestCase):
    def control(self, decision, request):
        output = claude._Output(lambda _: None)
        session = claude.Session.__new__(claude.Session)
        sent = []
        session._send = sent.append
        session._control({"type": "control_request", "request_id": "r1", "request": request},
                         mock.Mock(return_value=decision), output)
        return sent[0]["response"], output

    def test_allow_echoes_the_tool_input(self):
        tool = {"subtype": "can_use_tool", "tool_name": "Bash", "input": {"command": "ls"}}
        response, _ = self.control("allow", tool)
        self.assertEqual(response["response"], {"behavior": "allow", "updatedInput": {"command": "ls"}})

    def test_always_applies_claude_permission_suggestions(self):
        suggestion = [{"type": "addRules", "rules": [{"toolName": "Bash"}], "behavior": "allow", "destination": "session"}]
        tool = {"subtype": "can_use_tool", "tool_name": "Bash", "input": {}, "permission_suggestions": suggestion}
        response, _ = self.control("always", tool)
        self.assertEqual(response["response"]["updatedPermissions"], suggestion)

    def test_user_deny_is_not_reported_as_a_failed_turn(self):
        response, output = self.control("deny", {"subtype": "can_use_tool", "tool_name": "Edit", "input": {"file_path": "a"}})
        self.assertEqual(response["response"]["behavior"], "deny")
        output.event({"type": "result", "subtype": "success", "is_error": False, "result": "Skipped the edit.",
                      "permission_denials": [{"tool_name": "Edit"}]}, {})
        self.assertEqual(output.finish({}, 0), 0)

    def test_permission_prompts_use_stdio(self):
        command = claude._command("claude")
        self.assertEqual(command[command.index("--permission-prompt-tool") + 1], "stdio")


if __name__ == "__main__":
    unittest.main()
