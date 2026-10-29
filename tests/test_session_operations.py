from contextlib import nullcontext
import json
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

ASSETS = Path(__file__).resolve().parents[1] / "assets"
sys.path.insert(0, str(ASSETS))
import cli_sessions
import session_sync


class SessionOperationsTest(unittest.TestCase):
    def test_list_does_not_acquire_conversation_lock_or_read_messages(self):
        module = SimpleNamespace(list_sessions=mock.Mock(return_value={"sessionId": "old", "sessions": []}),
                                 snapshot=mock.Mock())
        with tempfile.TemporaryDirectory() as project, \
                mock.patch.object(session_sync.importlib, "import_module", return_value=module), \
                mock.patch.object(session_sync, "conversation_lock") as lock:
            result = session_sync.sync({"op": "list", "engine": "omp", "project": project})
        self.assertTrue(result["ok"])
        self.assertNotIn("authoritative", result)
        lock.assert_not_called()
        module.snapshot.assert_not_called()

    def test_resume_dispatches_under_same_conversation_lock(self):
        module = SimpleNamespace(resume_session=mock.Mock(return_value={"sessionId": "target", "messages": []}))
        with tempfile.TemporaryDirectory() as project, \
                mock.patch.object(session_sync.importlib, "import_module", return_value=module), \
                mock.patch.object(session_sync, "conversation_lock", return_value=nullcontext()) as lock:
            result = session_sync.sync({"op": "resume", "engine": "codex", "project": project, "sessionId": "target"})
            lock.assert_called_once_with("codex", str(Path(project).resolve()))
            module.resume_session.assert_called_once_with("codex", str(Path(project).resolve()), "target")
        self.assertTrue(result["authoritative"])

    def test_nonempty_new_snapshot_does_not_publish_pointer(self):
        result = {"sessionId": "new", "messages": [{"role": "user", "text": "unexpected"}]}
        with tempfile.TemporaryDirectory() as home, \
                mock.patch.object(cli_sessions.Path, "home", return_value=Path(home)), \
                mock.patch.object(cli_sessions, "_opencode_snapshot", return_value=result):
            path = cli_sessions.opencode_pointer(home)
            cli_sessions._save(path, "old")
            with self.assertRaises(cli_sessions.SessionError):
                cli_sessions.new_session("opencode", home)
            self.assertEqual(path.read_text().strip(), "old")

    def test_new_snapshot_failure_leaves_existing_pointer_and_native_history(self):
        with tempfile.TemporaryDirectory() as home, \
                mock.patch.object(cli_sessions.Path, "home", return_value=Path(home)), \
                mock.patch.object(cli_sessions, "_opencode_snapshot", side_effect=cli_sessions.SessionError("native failed")):
            path = cli_sessions.opencode_pointer(home)
            cli_sessions._save(path, "old")
            native = Path(home) / "old-native.jsonl"
            native.write_text("native history\n")
            with self.assertRaises(cli_sessions.SessionError):
                cli_sessions.new_session("opencode", home)
            self.assertEqual(path.read_text().strip(), "old")
            self.assertEqual(native.read_text(), "native history\n")

    def test_atomic_pointer_replace_failure_retains_previous_selection(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "selected"
            cli_sessions._save(path, "old")
            with mock.patch.object(cli_sessions.os, "replace", side_effect=OSError("unwritable")):
                with self.assertRaises(OSError):
                    cli_sessions._save(path, "new")
            self.assertEqual(path.read_text().strip(), "old")
            self.assertEqual(list(Path(directory).iterdir()), [path])

    def test_omp_listing_includes_native_project_sessions_with_title_prefix(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch.object(cli_sessions.Path, "home", return_value=Path(directory)):
            root = Path(directory) / "native"
            bucket = root / "project"
            bucket.mkdir(parents=True)
            native = bucket / "session.jsonl"
            native.write_text(json.dumps({"type": "title", "title": "Native conversation"}) + "\n" +
                              json.dumps({"type": "session", "id": "native", "cwd": directory}) + "\n")
            unrelated = bucket / "unrelated.jsonl"
            unrelated.write_text(json.dumps({"type": "session", "id": "private", "cwd": "/elsewhere"}) + "\n")
            with mock.patch.object(cli_sessions, "_omp_roots", return_value=[root]), \
                    mock.patch.object(cli_sessions, "_save") as save:
                result = cli_sessions.list_sessions("omp", directory)
            self.assertEqual([row["id"] for row in result["sessions"]], ["native"])
            self.assertEqual(result["sessions"][0]["title"], "Native conversation")
            save.assert_not_called()

    def test_omp_resume_uses_native_file_instead_of_accepting_arbitrary_path(self):
        entries = [{"id": "native", "path": "/native/project/session.jsonl"}]
        with mock.patch.object(cli_sessions, "_omp_entries", return_value=entries), \
                mock.patch.object(cli_sessions, "_omp_snapshot", return_value={"sessionId": "native", "messages": []}) as snapshot:
            cli_sessions.resume_session("omp", "/project", "native")
            snapshot.assert_called_once_with("/project", session_file="/native/project/session.jsonl")
            with self.assertRaises(cli_sessions.SessionError):
                cli_sessions.resume_session("omp", "/project", "/arbitrary/session.jsonl")

    def test_claude_creation_sends_only_native_controls_and_requires_persistence(self):
        session = "11111111-1111-4111-8111-111111111111"
        responses = [
            {"type": "control_response", "session_id": session, "response": {
                "request_id": "workbench_initialize", "subtype": "success", "response": {}}},
            {"type": "control_response", "session_id": session, "response": {
                "request_id": "workbench_new_title", "subtype": "success"}}]
        process = mock.Mock(returncode=0)
        process.communicate.return_value = ("\n".join(json.dumps(row) for row in responses), None)
        import claude_runtime
        with mock.patch.object(cli_sessions.uuid, "uuid4", return_value=session), \
                mock.patch.object(claude_runtime, "_environment", return_value={}), \
                mock.patch.object(claude_runtime, "_executable", return_value="claude"), \
                mock.patch.object(claude_runtime, "_check_account"), \
                mock.patch.object(cli_sessions.subprocess, "Popen", return_value=process), \
                mock.patch.object(cli_sessions, "_claude_transcript", return_value=None), \
                mock.patch.object(cli_sessions, "_save") as save:
            with self.assertRaises(cli_sessions.SessionError):
                cli_sessions._claude_new("/project")
        sent = [json.loads(line) for line in process.communicate.call_args.args[0].splitlines()]
        self.assertEqual([row["type"] for row in sent], ["control_request", "control_request"])
        self.assertEqual([row["request"]["subtype"] for row in sent], ["initialize", "rename_session"])
        save.assert_not_called()


if __name__ == "__main__":
    unittest.main()
