import hashlib
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "assets" / "workspace.py"
SPEC = importlib.util.spec_from_file_location("workspace", SCRIPT)
workspace = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(workspace)


class ProjectDeletionTest(unittest.TestCase):
    def setUp(self):
        scratch = SCRIPT.parents[1] / ".local"
        scratch.mkdir(exist_ok=True)
        self.temp = tempfile.TemporaryDirectory(prefix="project-delete-", dir=scratch)
        self.home = Path(self.temp.name)
        self.workspace = self.home / "GitHub"
        self.workspace.mkdir()
        self.env = dict(os.environ, HOME=str(self.home))

    def tearDown(self):
        self.temp.cleanup()

    def repo(self, path):
        subprocess.run(["git", "init", "--initial-branch=main", str(path)], env=self.env, capture_output=True, check=True)
        (path / "uncommitted.txt").write_text("local work\n")
        return path

    def delete(self, path, confirmation):
        payload = json.dumps({"op": "delete", "path": str(path), "confirm": confirmation})
        return subprocess.run([sys.executable, str(SCRIPT)], input=payload, env=self.env, capture_output=True, text=True)

    def test_confirmed_deletion_keeps_other_projects(self):
        target = self.repo(self.workspace / "folder with spaces")
        other = self.repo(self.workspace / "other")
        result = self.delete(target, target.name)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(target.exists())
        self.assertEqual((other / "uncommitted.txt").read_text(), "local work\n")
        self.assertTrue((other / ".git").is_dir())

    def test_wrong_confirmation_keeps_uncommitted_files(self):
        target = self.repo(self.workspace / "keep-me")
        result = self.delete(target, "different-name")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((target / "uncommitted.txt").read_text(), "local work\n")
        self.assertTrue((target / ".git").is_dir())

    def test_workspace_itself_cannot_be_deleted(self):
        self.repo(self.workspace)
        result = self.delete(self.workspace, self.workspace.name)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.workspace / "uncommitted.txt").read_text(), "local work\n")

    def test_symlink_cannot_delete_external_repository(self):
        external = self.repo(self.home / "outside")
        link = self.workspace / "shortcut"
        link.symlink_to(external, target_is_directory=True)
        result = self.delete(link, external.name)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(link.is_symlink())
        self.assertEqual((external / "uncommitted.txt").read_text(), "local work\n")

    def test_linked_worktree_deletion_keeps_primary_repository(self):
        primary = self.repo(self.workspace / "primary")
        linked = self.workspace / "linked"
        subprocess.run(["git", "-C", str(primary), "worktree", "add", "--orphan", "-b", "linked", str(linked)], env=self.env, capture_output=True, check=True)
        (linked / "uncommitted.txt").write_text("worktree work\n")
        result = self.delete(linked, linked.name)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(linked.exists())
        self.assertTrue((primary / ".git").is_dir())
        listing = subprocess.run(["git", "-C", str(primary), "worktree", "list", "--porcelain"], env=self.env, capture_output=True, text=True, check=True).stdout
        self.assertNotIn(str(linked), listing)
        self.assertIn(str(primary), listing)


class FileEditingTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="file-edit-", dir=SCRIPT.parents[1] / ".local")
        self.root = Path(self.temp.name)
        subprocess.run(["git", "init", "--initial-branch=main", str(self.root)], capture_output=True, check=True)
        self.file = self.root / "code.ts"
        self.file.write_text("export const answer = 1;\n")

    def tearDown(self):
        self.temp.cleanup()

    def call(self, op, **values):
        return subprocess.run([sys.executable, str(SCRIPT)], input=json.dumps({"op": op, "project": str(self.root), **values}), capture_output=True, text=True, timeout=5)

    def test_stale_save_keeps_external_changes(self):
        original = json.loads(self.call("file", path="code.ts").stdout)
        self.file.write_text("external edit\n")
        result = self.call("save", path="code.ts", revision=original["revision"], content="unsaved draft\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(self.file.read_text(), "external edit\n")

    def test_save_through_internal_symlink_preserves_link_and_mode(self):
        self.file.chmod(0o640)
        link = self.root / "shortcut.ts"
        link.symlink_to(self.file.name)
        original = json.loads(self.call("file", path=link.name).stdout)
        result = self.call("save", path=link.name, revision=original["revision"], content="export const answer = 2;\n")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue(link.is_symlink())
        self.assertEqual(self.file.read_text(), "export const answer = 2;\n")
        self.assertEqual(self.file.stat().st_mode & 0o777, 0o640)

    def test_utf8_byte_limit_accepts_boundary_and_rejects_overflow(self):
        original = json.loads(self.call("file", path="code.ts").stdout)
        boundary = "🙂" * 65536
        saved = self.call("save", path="code.ts", revision=original["revision"], content=boundary)
        self.assertEqual(saved.returncode, 0, saved.stderr)
        overflow = self.call("save", path="code.ts", revision=json.loads(saved.stdout)["revision"], content=boundary + "x")
        self.assertNotEqual(overflow.returncode, 0)
        self.assertEqual(self.file.read_bytes(), boundary.encode("utf-8"))

    def test_external_symlink_cannot_overwrite_outside_file(self):
        with tempfile.TemporaryDirectory(prefix="outside-edit-", dir=SCRIPT.parents[1] / ".local") as outside:
            external = Path(outside) / "private.txt"
            external.write_text("keep private\n")
            (self.root / "outside").symlink_to(external)
            result = self.call("save", path="outside", revision=hashlib.sha256(external.read_bytes()).hexdigest(), content="overwrite")
            self.assertNotEqual(result.returncode, 0)
            self.assertEqual(external.read_text(), "keep private\n")

    def test_new_file_in_current_folder_is_empty_and_exclusive(self):
        folder = self.root / "folder with spaces"
        folder.mkdir()
        result = self.call("newfile", folder=folder.name, name="new file.ts")
        self.assertEqual(result.returncode, 0, result.stderr)
        opened = json.loads(result.stdout)
        self.assertEqual(opened["path"], "folder with spaces/new file.ts")
        self.assertEqual(opened["content"], "")
        self.assertTrue(opened["created"])
        self.assertEqual(opened["revision"], hashlib.sha256(b"").hexdigest())
        created = folder / "new file.ts"
        created.write_text("keep this draft\n")
        retry = self.call("newfile", folder=folder.name, name=created.name)
        self.assertNotEqual(retry.returncode, 0)
        self.assertIn("already exists", retry.stderr)
        self.assertEqual(created.read_text(), "keep this draft\n")

    def test_new_file_rejects_parent_escape_and_existing_symlink(self):
        for folder, name in (("..", "escape.ts"), ("", "../escape.ts"), ("", "."), ("", "")):
            with self.subTest(folder=folder, name=name):
                self.assertNotEqual(self.call("newfile", folder=folder, name=name).returncode, 0)
        target = self.root / "target"
        target.write_text("keep\n")
        (self.root / "link").symlink_to(target.name)
        result = self.call("newfile", folder="", name="link")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("already exists", result.stderr)
        self.assertEqual(target.read_text(), "keep\n")

    def test_new_file_allows_internal_folder_link_but_rejects_external_folder(self):
        folder = self.root / "nested"
        folder.mkdir()
        (self.root / "inside").symlink_to(folder.name, target_is_directory=True)
        result = self.call("newfile", folder="inside", name="new.ts")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((folder / "new.ts").is_file())
        with tempfile.TemporaryDirectory(dir=SCRIPT.parents[1] / ".local") as outside:
            (self.root / "outside").symlink_to(outside, target_is_directory=True)
            result = self.call("newfile", folder="outside", name="private.ts")
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((Path(outside) / "private.ts").exists())

    def test_saved_ack_advances_revision_for_newer_draft(self):
        original = json.loads(self.call("file", path="code.ts").stdout)
        first = self.call("save", path="code.ts", revision=original["revision"], content="D1\n")
        self.assertEqual(first.returncode, 0, first.stderr)
        ack = json.loads(first.stdout)
        self.assertTrue(ack["saved"])
        self.assertEqual(ack["previousRevision"], original["revision"])
        self.assertEqual(ack["content"], "D1\n")
        # A client retaining D2 (including after closing) uses R2, not stale R1.
        second = self.call("save", path="code.ts", revision=ack["revision"], content="D2\n")
        self.assertEqual(second.returncode, 0, second.stderr)
        self.assertEqual(self.file.read_text(), "D2\n")
        self.assertNotIn("saved", json.loads(self.call("file", path="code.ts").stdout))

    def test_fifo_is_rejected_without_blocking(self):
        pipe = self.root / "pipe"
        os.mkfifo(pipe)
        for op in ("file", "save"):
            with self.subTest(op=op):
                result = self.call(op, path="pipe", revision="", content="draft")
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("ordinary text file", result.stderr)

    def test_swapped_leaf_symlink_and_fifo_are_not_followed(self):
        real_open = os.open
        outside = self.root.parent / (self.root.name + "-private")
        outside.write_text("private\n")
        try:
            for kind in ("symlink", "fifo"):
                self.file.unlink(missing_ok=True)
                self.file.write_text("before\n")
                swapped = False
                def swap(name, flags, *args, **kwargs):
                    nonlocal swapped
                    if name == self.file.name and not swapped and "dir_fd" in kwargs:
                        swapped = True
                        self.file.unlink()
                        if kind == "symlink":
                            self.file.symlink_to(outside)
                        else:
                            os.mkfifo(self.file)
                    return real_open(name, flags, *args, **kwargs)
                with self.subTest(kind=kind), mock.patch.object(workspace.os, "open", side_effect=swap):
                    with self.assertRaises((ValueError, OSError)):
                        workspace.main({"op": "file", "project": str(self.root), "path": self.file.name})
                self.assertTrue(swapped)
                self.assertEqual(outside.read_text(), "private\n")
        finally:
            outside.unlink(missing_ok=True)

    def test_new_file_rejects_directory_swapped_to_external_symlink(self):
        folder = self.root / "nested"
        folder.mkdir()
        moved = self.root / "moved"
        real_open = os.open
        with tempfile.TemporaryDirectory(dir=SCRIPT.parents[1] / ".local") as outside:
            def swap(name, flags, *args, **kwargs):
                if name == folder.name and flags & os.O_DIRECTORY and "dir_fd" in kwargs:
                    folder.rename(moved)
                    folder.symlink_to(outside, target_is_directory=True)
                return real_open(name, flags, *args, **kwargs)
            with mock.patch.object(workspace.os, "open", side_effect=swap):
                with self.assertRaises(OSError):
                    workspace.main({"op": "newfile", "project": str(self.root), "folder": folder.name, "name": "new.ts"})
            self.assertFalse((Path(outside) / "new.ts").exists())
            self.assertFalse((moved / "new.ts").exists())

    def test_save_rechecks_leaf_identity_before_atomic_replace(self):
        revision = hashlib.sha256(self.file.read_bytes()).hexdigest()
        real_open = os.open
        opens = 0
        def swap(name, flags, *args, **kwargs):
            nonlocal opens
            if name == self.file.name and "dir_fd" in kwargs:
                opens += 1
                if opens == 2:
                    self.file.unlink()
                    self.file.write_text("concurrent writer\n")
            return real_open(name, flags, *args, **kwargs)
        with mock.patch.object(workspace.os, "open", side_effect=swap):
            with self.assertRaisesRegex(ValueError, "changed while saving"):
                workspace.main({"op": "save", "project": str(self.root), "path": self.file.name, "revision": revision, "content": "draft"})
        self.assertEqual(self.file.read_text(), "concurrent writer\n")
        self.assertEqual(list(self.root.glob(".workbench-*")), [])

    def test_atomic_save_stays_in_anchored_directory_after_parent_swap(self):
        folder = self.root / "nested"
        folder.mkdir()
        target = folder / "code.ts"
        target.write_text("before\n")
        moved = self.root / "moved"
        real_replace = os.replace
        with tempfile.TemporaryDirectory(dir=SCRIPT.parents[1] / ".local") as outside:
            external = Path(outside) / target.name
            external.write_text("private\n")
            def swap(source, destination, **kwargs):
                folder.rename(moved)
                folder.symlink_to(outside, target_is_directory=True)
                return real_replace(source, destination, **kwargs)
            with mock.patch.object(workspace.os, "replace", side_effect=swap):
                result = workspace.main({"op": "save", "project": str(self.root), "path": "nested/code.ts", "revision": hashlib.sha256(b"before\n").hexdigest(), "content": "draft\n"})
            self.assertTrue(result["saved"])
            self.assertEqual(external.read_text(), "private\n")
            self.assertEqual((moved / target.name).read_text(), "draft\n")

    def test_initialization_rejects_runtime_home_system_and_configuration_roots(self):
        with mock.patch.object(workspace, "run") as command:
            for path in ("/", "/root", str(Path.home()), "/etc", "/usr/local", str(Path.home() / ".ssh")):
                with self.subTest(path=path), self.assertRaises(ValueError):
                    workspace.main({"op": "init", "path": path})
            command.assert_not_called()

    def test_diff_rejects_escaping_rename_endpoint(self):
        result = self.call("diff", path="code.ts", paths=["code.ts", "../outside.ts"], staged=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("inside the current repository", result.stderr)

    def test_open_rejects_unsafe_selected_folder_and_ancestor_repository(self):
        for path in ("/", "/root", "/etc"):
            with self.subTest(path=path), mock.patch.object(workspace, "repository") as repository:
                with self.assertRaises(ValueError):
                    workspace.main({"op": "open", "path": path})
                repository.assert_not_called()
        with mock.patch.object(workspace, "repository", return_value=Path("/")), mock.patch.object(workspace, "run") as command:
            with self.assertRaises(ValueError):
                workspace.main({"op": "open", "path": str(self.root)})
            command.assert_not_called()

    def test_unstage_before_first_commit_keeps_newer_working_content(self):
        staged = self.call("stage", paths=[self.file.name])
        self.assertEqual(staged.returncode, 0, staged.stderr)
        self.file.write_text("newer working content\n")
        result = self.call("unstage", paths=[self.file.name])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["staged"], [])
        self.assertEqual(self.file.read_text(), "newer working content\n")
        index = subprocess.run(["git", "-C", str(self.root), "ls-files"], capture_output=True, text=True, check=True)
        self.assertEqual(index.stdout, "")

    def test_pure_rename_diff_contains_both_text_sides(self):
        subprocess.run(["git", "-C", str(self.root), "add", self.file.name], capture_output=True, check=True)
        destination = self.root / "renamed.ts"
        self.file.rename(destination)
        subprocess.run(["git", "-C", str(self.root), "add", "-N", destination.name], capture_output=True, check=True)
        state = json.loads(self.call("changes").stdout)
        renamed = next(row for row in state["unstaged"] if "R" in row["status"])
        self.assertEqual(set(renamed["paths"]), {self.file.name, destination.name})
        result = self.call("diff", path=renamed["path"], paths=renamed["paths"], staged=False)
        self.assertEqual(result.returncode, 0, result.stderr)
        diff = json.loads(result.stdout)["diff"]
        self.assertIn("rename from code.ts", diff)
        self.assertIn(" export const answer = 1;", diff)
        self.assertNotIn("-export const answer = 1;", diff)
        self.assertNotIn("+export const answer = 1;", diff)

    def test_runtime_mkdir_returns_current_folder_listing_without_initializing_git(self):
        displayed = self.root / "runtime folder"
        displayed.mkdir()
        result = self.call("runtime-mkdir", path=str(displayed), name="new folder λ")
        self.assertEqual(result.returncode, 0, result.stderr)
        listing = json.loads(result.stdout)
        self.assertEqual(listing["path"], str(displayed))
        self.assertEqual(listing["parent"], str(self.root))
        self.assertIn({"path": str(displayed / "new folder λ"), "name": "new folder λ", "directory": True}, listing["entries"])
        self.assertFalse((displayed / ".git").exists())

    def test_runtime_mkdir_never_overwrites_existing_file_directory_or_link(self):
        displayed = self.root / "runtime"
        displayed.mkdir()
        (displayed / "file").write_text("keep\n")
        (displayed / "directory").mkdir()
        (displayed / "link").symlink_to("file")
        (displayed / "dangling").symlink_to("missing")
        for name in ("file", "directory", "link", "dangling"):
            with self.subTest(name=name):
                result = self.call("runtime-mkdir", path=str(displayed), name=name)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("already exists", result.stderr)
        self.assertEqual((displayed / "file").read_text(), "keep\n")
        self.assertTrue((displayed / "directory").is_dir())
        self.assertTrue((displayed / "link").is_symlink())
        self.assertTrue((displayed / "dangling").is_symlink())

    def test_runtime_mkdir_rejects_invalid_names_and_relative_or_traversing_parent(self):
        for name in ("", " ", ".", "..", "../escape", "/absolute", "nested/child", "nested\\child", "\0", None):
            with self.subTest(name=name):
                self.assertNotEqual(self.call("runtime-mkdir", path=str(self.root), name=name).returncode, 0)
        for path in ("relative", str(self.root / "..")):
            with self.subTest(path=path):
                self.assertNotEqual(self.call("runtime-mkdir", path=path, name="new").returncode, 0)

    def test_runtime_mkdir_follows_legitimate_parent_link_and_anchors_directory(self):
        displayed = self.root / "folder"
        displayed.mkdir()
        alias = self.root / "alias"
        alias.symlink_to(displayed, target_is_directory=True)
        result = self.call("runtime-mkdir", path=str(alias), name="inside")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout)["path"], str(alias))
        self.assertTrue((displayed / "inside").is_dir())
        moved = self.root / "moved"
        real_open = os.open
        with tempfile.TemporaryDirectory(dir=SCRIPT.parents[1] / ".local") as outside:
            def swap(name, flags, *args, **kwargs):
                if name == displayed.name and flags & os.O_DIRECTORY and "dir_fd" in kwargs:
                    displayed.rename(moved)
                    displayed.symlink_to(outside, target_is_directory=True)
                return real_open(name, flags, *args, **kwargs)
            with mock.patch.object(workspace.os, "open", side_effect=swap):
                with self.assertRaises(OSError):
                    workspace.main({"op": "runtime-mkdir", "path": str(displayed), "name": "no-escape"})
            self.assertFalse((Path(outside) / "no-escape").exists())
            self.assertFalse((moved / "no-escape").exists())

    def test_runtime_newfile_opens_absolute_path_and_roundtrips_bounded_utf8(self):
        displayed = self.root / "runtime folder"
        displayed.mkdir()
        result = self.call("runtime-newfile", path=str(displayed), name="file λ.ts")
        self.assertEqual(result.returncode, 0, result.stderr)
        created = json.loads(result.stdout)
        absolute = str(displayed / "file λ.ts")
        self.assertEqual(created["path"], absolute)
        self.assertTrue(created["created"])
        self.assertEqual(created["content"], "")
        opened = self.call("runtime-file", path=absolute)
        self.assertEqual(opened.returncode, 0, opened.stderr)
        self.assertEqual(json.loads(opened.stdout)["revision"], created["revision"])
        boundary = "🙂" * 65536
        saved = self.call("runtime-save", path=absolute, revision=created["revision"], content=boundary)
        self.assertEqual(saved.returncode, 0, saved.stderr)
        ack = json.loads(saved.stdout)
        self.assertTrue(ack["saved"])
        self.assertEqual(ack["previousRevision"], created["revision"])
        overflow = self.call("runtime-save", path=absolute, revision=ack["revision"], content=boundary + "x")
        self.assertNotEqual(overflow.returncode, 0)
        self.assertEqual(Path(absolute).read_bytes(), boundary.encode("utf-8"))
        stale = self.call("runtime-save", path=absolute, revision=created["revision"], content="stale draft")
        self.assertNotEqual(stale.returncode, 0)
        self.assertEqual(Path(absolute).read_bytes(), boundary.encode("utf-8"))
        self.assertFalse((displayed / ".git").exists())

    def test_runtime_newfile_never_overwrites_existing_paths(self):
        displayed = self.root / "runtime"
        displayed.mkdir()
        (displayed / "file").write_text("keep\n")
        (displayed / "directory").mkdir()
        (displayed / "link").symlink_to("file")
        (displayed / "dangling").symlink_to("missing")
        for name in ("file", "directory", "link", "dangling"):
            with self.subTest(name=name):
                result = self.call("runtime-newfile", path=str(displayed), name=name)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("already exists", result.stderr)
        self.assertEqual((displayed / "file").read_text(), "keep\n")
        self.assertTrue((displayed / "directory").is_dir())
        self.assertTrue((displayed / "link").is_symlink())
        self.assertTrue((displayed / "dangling").is_symlink())

    def test_runtime_newfile_rejects_invalid_paths_and_names(self):
        for name in ("", " ", ".", "..", "../escape", "/absolute", "nested/child", "nested\\child", "\0", None):
            with self.subTest(name=name):
                self.assertNotEqual(self.call("runtime-newfile", path=str(self.root), name=name).returncode, 0)
        for path in ("relative", str(self.root / "..")):
            with self.subTest(path=path):
                self.assertNotEqual(self.call("runtime-newfile", path=path, name="new").returncode, 0)

    def test_runtime_newfile_preserves_legitimate_parent_symlink(self):
        displayed = self.root / "folder"
        displayed.mkdir()
        alias = self.root / "alias"
        alias.symlink_to(displayed, target_is_directory=True)
        result = self.call("runtime-newfile", path=str(alias), name="inside.ts")
        self.assertEqual(result.returncode, 0, result.stderr)
        created = json.loads(result.stdout)
        self.assertEqual(created["path"], str(alias / "inside.ts"))
        self.assertEqual((displayed / "inside.ts").read_bytes(), b"")
        self.assertTrue(alias.is_symlink())


class GitHubProjectsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="github-projects-")
        self.home = Path(self.temp.name)
        self.managed = self.home / "GitHub"
        self.managed.mkdir()
        self.home_patch = mock.patch.object(workspace.Path, "home", return_value=self.home)
        self.home_patch.start()

    def tearDown(self):
        self.home_patch.stop()
        self.temp.cleanup()

    def api_response(self, data, link=""):
        headers = "HTTP/2.0 200 OK\r\nContent-Type: application/json\r\n"
        if link:
            headers += "Link: " + link + "\r\n"
        return subprocess.CompletedProcess([], 0, (headers + "\r\n" + json.dumps(data)).encode(), b"")

    def clone(self, **values):
        return workspace.main({"op": "github-clone", "fullName": "team/private-repo", "folder": "local project", **values})

    def clone_process(self, args, **kwargs):
        staged = Path(args[-1])
        staged.mkdir()
        (staged / ".git").mkdir()
        return mock.Mock(returncode=0, pid=12345, communicate=mock.Mock(return_value=(b"", b"")))

    def test_repository_list_includes_private_collaborator_and_organization_access(self):
        items = [
            {"full_name": "me/owned", "name": "owned", "private": False, "description": None, "default_branch": "main"},
            {"full_name": "friend/collaboration", "name": "collaboration", "private": True, "description": "Shared work", "default_branch": "trunk"},
            {"full_name": "team/project", "name": "project", "private": True, "default_branch": None},
        ]
        response = self.api_response(items, '<https://api.github.com/user/repos?page=3>; rel="next"')
        with mock.patch.object(workspace.subprocess, "run", return_value=response) as run:
            result = workspace.main({"op": "github-repos", "page": 2})
        self.assertEqual(result, {
            "ok": True, "page": 2, "hasMore": True,
            "repositories": [
                {"fullName": "me/owned", "name": "owned", "private": False, "description": "", "defaultBranch": "main"},
                {"fullName": "friend/collaboration", "name": "collaboration", "private": True, "description": "Shared work", "defaultBranch": "trunk"},
                {"fullName": "team/project", "name": "project", "private": True, "description": "", "defaultBranch": ""},
            ],
        })
        args = run.call_args.args[0]
        self.assertIn("--hostname", args)
        self.assertIn("github.com", args)
        self.assertEqual(args[-1], "/user/repos?affiliation=owner,collaborator,organization_member&sort=updated&direction=desc&per_page=50&page=2")
        self.assertNotIn("--paginate", args)
        self.assertEqual(list(self.managed.iterdir()), [])

    def test_last_and_empty_pages_have_no_next_page(self):
        for items in ([], [{"full_name": "team/repo", "name": "repo"}] * 50):
            with self.subTest(count=len(items)), mock.patch.object(workspace.subprocess, "run", return_value=self.api_response(items)):
                result = workspace.main({"op": "github-repos", "page": 1})
                self.assertFalse(result["hasMore"])
                self.assertEqual(len(result["repositories"]), len(items))

    def test_invalid_pages_never_contact_github(self):
        with mock.patch.object(workspace.subprocess, "run") as run:
            for page in (None, 0, -1, True, "1", 1.5):
                with self.subTest(page=page), self.assertRaises(ValueError):
                    workspace.main({"op": "github-repos", "page": page})
            run.assert_not_called()

    def test_api_failures_hide_cli_diagnostics_and_include_phone_auth_help(self):
        failures = [
            subprocess.CompletedProcess([], 1, b"secret-token-in-stdout", b"secret-token-in-stderr"),
            OSError("secret-token-in-exception"),
            subprocess.TimeoutExpired(["gh"], 45, output=b"secret-token-in-timeout"),
        ]
        for failure in failures:
            kwargs = {"side_effect": failure} if isinstance(failure, Exception) else {"return_value": failure}
            with self.subTest(failure=type(failure).__name__), mock.patch.object(workspace.subprocess, "run", **kwargs):
                with self.assertRaises(RuntimeError) as error:
                    workspace.main({"op": "github-repos", "page": 1})
                self.assertNotIn("secret-token", str(error.exception))
                self.assertIn("gh auth login --hostname github.com", str(error.exception))

    def test_selected_private_empty_repository_returns_open_project_shape(self):
        info = {"full_name": "team/private-repo", "private": True, "default_branch": None, "permissions": {"pull": True}}
        with mock.patch.object(workspace.subprocess, "run", return_value=self.api_response(info)) as api, mock.patch.object(workspace.subprocess, "Popen", side_effect=self.clone_process) as popen:
            result = self.clone()
        self.assertEqual(result, {"state": "repository", "path": str(self.managed / "local project")})
        self.assertTrue((self.managed / "local project" / ".git").is_dir())
        self.assertEqual(api.call_args.args[0][-1], "/repos/team/private-repo")
        args = popen.call_args.args[0]
        self.assertEqual(args[-2], "https://github.com/team/private-repo.git")
        self.assertIn("credential.https://github.com.helper=!gh auth git-credential", args)
        self.assertIn("credential.helper=", args)
        self.assertNotIn("--branch", args)
        self.assertEqual(popen.call_args.kwargs["env"]["GIT_TERMINAL_PROMPT"], "0")
        self.assertEqual(popen.call_args.kwargs["env"]["GIT_ASKPASS"], "/bin/false")
        self.assertTrue(popen.call_args.kwargs["start_new_session"])
        self.assertEqual([path.name for path in self.managed.iterdir()], ["local project"])

    def test_dot_github_repository_and_folder_are_valid(self):
        with mock.patch.object(workspace.subprocess, "run", return_value=self.api_response({"full_name": "team/.github"})), mock.patch.object(workspace.subprocess, "Popen", side_effect=self.clone_process):
            result = self.clone(fullName="team/.github", folder=".github")
        self.assertEqual(result, {"state": "repository", "path": str(self.managed / ".github")})

    def test_invalid_selection_and_folder_never_contact_github_or_git(self):
        selections = ("../repo", "owner/../repo", "https://github.com/owner/repo", "-owner/repo", "owner/-repo", "owner/..", "owner/repo\n", "owner/repo?token=secret", None)
        folders = ("", " ", ".", "..", "../escape", "/absolute", "nested/folder", "nested\\folder", "-option", ".git", ".workbench-clone-reserved", "nul\0byte", "line\nbreak", None)
        with mock.patch.object(workspace.subprocess, "run") as api, mock.patch.object(workspace.subprocess, "Popen") as popen:
            for full_name in selections:
                with self.subTest(full_name=full_name), self.assertRaises(ValueError):
                    self.clone(fullName=full_name)
            for folder in folders:
                with self.subTest(folder=folder), self.assertRaises(ValueError):
                    self.clone(folder=folder)
            api.assert_not_called()
            popen.assert_not_called()
        self.assertEqual(list(self.managed.iterdir()), [])

    def test_existing_destinations_and_symlinks_are_never_overwritten(self):
        (self.managed / "file").write_text("keep")
        (self.managed / "directory").mkdir()
        (self.managed / "link").symlink_to(self.home, target_is_directory=True)
        (self.managed / "dangling").symlink_to("missing")
        with mock.patch.object(workspace.subprocess, "run") as api:
            for name in ("file", "directory", "link", "dangling"):
                with self.subTest(name=name), self.assertRaisesRegex(ValueError, "already exists"):
                    self.clone(folder=name)
            api.assert_not_called()
        self.assertEqual((self.managed / "file").read_text(), "keep")
        self.assertTrue((self.managed / "link").is_symlink())
        self.assertTrue((self.managed / "dangling").is_symlink())

    def test_missing_or_symlinked_github_root_is_rejected(self):
        self.managed.rmdir()
        with self.assertRaises(ValueError):
            self.clone()
        self.managed.symlink_to(self.home, target_is_directory=True)
        with self.assertRaises(ValueError):
            self.clone()
        self.assertFalse((self.home / "local project").exists())

    def test_permission_or_selection_mismatch_never_starts_clone(self):
        for info in ({"full_name": "team/private-repo", "permissions": {"pull": False}}, {"full_name": "different/repo"}):
            with self.subTest(info=info), mock.patch.object(workspace.subprocess, "run", return_value=self.api_response(info)), mock.patch.object(workspace.subprocess, "Popen") as popen:
                with self.assertRaises(ValueError):
                    self.clone()
                popen.assert_not_called()
        self.assertEqual(list(self.managed.iterdir()), [])

    def test_failed_and_cancelled_clones_remove_partial_project(self):
        for cancelled in (False, True):
            def failed_process(args, **kwargs):
                process = self.clone_process(args, **kwargs)
                process.returncode = 1
                process.communicate.side_effect = [InterruptedError("cancelled"), (b"", b"")] if cancelled else None
                process.communicate.return_value = (b"secret-token", b"secret-token")
                return process
            with self.subTest(cancelled=cancelled), mock.patch.object(workspace.subprocess, "run", return_value=self.api_response({"full_name": "team/private-repo"})), mock.patch.object(workspace.subprocess, "Popen", side_effect=failed_process), mock.patch.object(workspace.os, "killpg") as kill:
                with self.assertRaises((RuntimeError, InterruptedError)) as error:
                    self.clone()
                self.assertNotIn("secret-token", str(error.exception))
                self.assertEqual(kill.call_count, int(cancelled))
            self.assertEqual(list(self.managed.iterdir()), [])

    def test_destination_created_during_clone_is_preserved(self):
        def racing_process(args, **kwargs):
            process = self.clone_process(args, **kwargs)
            destination = self.managed / "local project"
            destination.mkdir()
            (destination / "work.txt").write_text("keep concurrent work")
            return process
        with mock.patch.object(workspace.subprocess, "run", return_value=self.api_response({"full_name": "team/private-repo"})), mock.patch.object(workspace.subprocess, "Popen", side_effect=racing_process):
            with self.assertRaisesRegex(ValueError, "already exists"):
                self.clone()
        self.assertEqual((self.managed / "local project" / "work.txt").read_text(), "keep concurrent work")
        self.assertEqual([path.name for path in self.managed.iterdir()], ["local project"])

    def test_abandoned_staging_directory_is_not_a_home_project(self):
        abandoned = self.managed / ".workbench-clone-abandoned" / "repository"
        (abandoned / ".git").mkdir(parents=True)
        with mock.patch.object(workspace.shutil, "which", return_value=None):
            self.assertEqual(workspace.main({"op": "projects"}), [])


class GitShortcutsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="git-shortcuts-")
        self.base = Path(self.temp.name)
        self.root = self.base / "project with spaces"
        self.git("init", "--initial-branch=main", str(self.root), cwd=self.base)
        self.configure(self.root)
        (self.root / "tracked.txt").write_text("initial\n")
        self.git("add", "--", "tracked.txt")
        self.git("commit", "-m", "initial")
        self.first = self.git("rev-parse", "HEAD").strip()
        self.git("branch", "other")
        self.git("tag", "release-1")

    def tearDown(self):
        self.temp.cleanup()

    def git(self, *args, cwd=None):
        return subprocess.run(["git", *args], cwd=cwd or self.root, capture_output=True, text=True, check=True,
                              env=dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")).stdout

    def configure(self, root):
        for key, value in (("user.name", "Fixture"), ("user.email", "fixture@example.invalid"), ("commit.gpgsign", "false")):
            self.git("config", key, value, cwd=root)

    def action(self, op, **values):
        return workspace.main({"op": op, "project": str(self.root), **values})

    def test_branch_listing_switch_and_explicit_create(self):
        listing = self.action("branches")
        self.assertEqual(listing["tags"], ["release-1"])
        self.assertEqual([(row["name"], row["current"]) for row in listing["branches"]], [("main", True), ("other", False)])
        self.assertFalse(listing["detached"])
        with self.assertRaises(ValueError):
            self.action("switch", branch="new")
        with self.assertRaises(RuntimeError):
            self.action("switch", branch="missing", create=False)
        result = self.action("switch", branch="other", create=False)
        self.assertEqual(result["changes"]["branch"], "other")
        result = self.action("switch", branch="new", create=True)
        self.assertEqual(result["changes"]["branch"], "new")
        with self.assertRaises(RuntimeError):
            self.action("switch", branch="other", create=True)
        self.assertEqual(self.git("branch", "--show-current").strip(), "new")

    def test_dirty_tree_blocks_every_mutation_without_stashing_or_losing_work(self):
        for kind in ("untracked", "unstaged", "staged"):
            path = self.root / ("new.txt" if kind == "untracked" else "tracked.txt")
            path.write_text("keep " + kind + "\n")
            if kind == "staged":
                self.git("add", "--", path.name)
            before = self.git("status", "--porcelain=v1")
            for op, values in (("switch", {"branch": "other", "create": False}),
                               ("switch", {"branch": "new", "create": True}),
                               ("checkout", {"revision": "release-1", "detached": True}),
                               ("pull", {})):
                with self.subTest(kind=kind, op=op), self.assertRaisesRegex(ValueError, "Nothing was stashed"):
                    self.action(op, **values)
                self.assertEqual(path.read_text(), "keep " + kind + "\n")
                self.assertEqual(self.git("status", "--porcelain=v1"), before)
                self.assertEqual(self.git("branch", "--show-current").strip(), "main")
                self.assertEqual(self.git("stash", "list"), "")
            if kind == "untracked":
                path.unlink()
            else:
                self.git("restore", "--source=HEAD", "--staged", "--worktree", "--", path.name)

    def test_options_are_rejected_and_shell_metacharacters_remain_literal(self):
        for value in ("--force", "-c", "other\n", "a:b", "../outside"):
            for op, values in (("switch", {"branch": value, "create": True}),
                               ("checkout", {"revision": value, "detached": True})):
                with self.subTest(op=op, value=value), self.assertRaises((ValueError, RuntimeError)):
                    self.action(op, **values)
        literal = "topic;touch${IFS}INJECTED"
        self.action("switch", branch=literal, create=True)
        self.assertEqual(self.git("branch", "--show-current").strip(), literal)
        self.assertFalse((self.root / "INJECTED").exists())
        self.assertEqual(self.git("remote"), "")

    def test_checkout_requires_detached_confirmation_and_only_accepts_commits_or_tags(self):
        with self.assertRaisesRegex(ValueError, "explicitly"):
            self.action("checkout", revision="release-1")
        for value in ("main", "HEAD~0", "release-1^{commit}"):
            with self.assertRaises((ValueError, RuntimeError)):
                self.action("checkout", revision=value, detached=True)
        for target in ("release-1", self.first):
            result = self.action("checkout", revision=target, detached=True)
            self.assertEqual(self.git("rev-parse", "HEAD").strip(), self.first)
            self.assertTrue(self.action("branches")["detached"])
            self.assertIn("detached HEAD", result["output"])
        self.action("switch", branch="from-detached", create=True)
        self.assertEqual(self.git("branch", "--show-current").strip(), "from-detached")

    def test_hexadecimal_tag_is_resolved_as_a_tag(self):
        self.git("tag", "2026")
        self.action("checkout", revision="2026", detached=True)
        self.assertEqual(self.git("rev-parse", "HEAD").strip(), self.first)

    def remote_fixture(self):
        remote = self.base / "remote.git"
        peer = self.base / "peer"
        self.git("init", "--bare", "--initial-branch=main", str(remote))
        self.git("remote", "add", "origin", str(remote))
        self.git("push", "--set-upstream", "origin", "main")
        self.git("clone", "--", str(remote), str(peer), cwd=self.base)
        self.configure(peer)
        return peer

    def test_pull_fast_forwards_without_using_rebase_or_autostash_configuration(self):
        peer = self.remote_fixture()
        (peer / "remote.txt").write_text("remote update\n")
        self.git("add", "--", "remote.txt", cwd=peer)
        self.git("commit", "-m", "remote update", cwd=peer)
        self.git("push", cwd=peer)
        for key, value in (("pull.rebase", "true"), ("pull.ff", "false"), ("merge.autoStash", "true"), ("rebase.autoStash", "true")):
            self.git("config", key, value)
        result = self.action("pull")
        self.assertEqual(result["changes"]["branch"], "main")
        self.assertEqual((self.root / "remote.txt").read_text(), "remote update\n")
        self.assertEqual(self.git("rev-parse", "HEAD").strip(), self.git("rev-parse", "HEAD", cwd=peer).strip())
        self.assertEqual(self.git("stash", "list"), "")

    def test_pull_refuses_divergence_without_merge_rebase_or_push(self):
        peer = self.remote_fixture()
        (peer / "remote.txt").write_text("remote update\n")
        self.git("add", "--", "remote.txt", cwd=peer)
        self.git("commit", "-m", "remote update", cwd=peer)
        self.git("push", cwd=peer)
        remote_head = self.git("rev-parse", "HEAD", cwd=peer).strip()
        (self.root / "local.txt").write_text("local commit\n")
        self.git("add", "--", "local.txt")
        self.git("commit", "-m", "local update")
        local_head = self.git("rev-parse", "HEAD").strip()
        with self.assertRaises(RuntimeError):
            self.action("pull")
        self.assertEqual(self.git("rev-parse", "HEAD").strip(), local_head)
        self.assertEqual(self.git("rev-parse", "HEAD", cwd=peer).strip(), remote_head)
        self.assertEqual((self.root / "local.txt").read_text(), "local commit\n")
        self.assertEqual(self.git("status", "--porcelain=v1"), "")
        self.assertEqual(self.git("stash", "list"), "")

    def test_ahead_behind_parsing(self):
        self.assertEqual(workspace.parse_ahead_behind("2\t3\n"), {"behind": 2, "ahead": 3})
        self.assertEqual(workspace.parse_ahead_behind("0 0"), {"behind": 0, "ahead": 0})
        for bad in ("", "1", "a\tb", "1\t2\t3"):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                workspace.parse_ahead_behind(bad)

    def test_changes_report_upstream_counts_from_local_refs_only(self):
        state = self.action("changes")
        self.assertEqual((state["upstream"], state["remote"], state["ahead"], state["behind"]), ("", "", 0, 0))
        peer = self.remote_fixture()
        (peer / "remote.txt").write_text("remote update\n")
        self.git("add", "--", "remote.txt", cwd=peer)
        self.git("commit", "-m", "remote update", cwd=peer)
        self.git("push", cwd=peer)
        for name in ("one", "two"):
            (self.root / name).write_text(name + "\n")
            self.git("add", "--", name)
            self.git("commit", "-m", name)
        state = self.action("changes")
        # Refresh never fetches: the peer's commit is unknown until an explicit fetch.
        self.assertEqual((state["upstream"], state["remote"], state["remoteBranch"], state["ahead"], state["behind"]), ("origin/main", "origin", "main", 2, 0))
        result = self.action("fetch")
        self.assertEqual((result["changes"]["ahead"], result["changes"]["behind"]), (2, 1))

    def test_push_requires_the_confirmed_destination_and_sets_upstream(self):
        self.remote_fixture()
        self.git("switch", "--create", "topic")
        (self.root / "topic.txt").write_text("topic\n")
        self.git("add", "--", "topic.txt")
        self.git("commit", "-m", "topic")
        state = self.action("changes")
        self.assertEqual((state["upstream"], state["remote"], state["remoteBranch"]), ("", "origin", "topic"))
        target = {key: state[key] for key in ("remote", "remoteUrl", "branch", "remoteBranch")}
        with self.assertRaisesRegex(ValueError, "nothing was pushed"):
            self.action("push", **{**target, "remoteBranch": "main"})
        self.assertEqual(self.git("ls-remote", "origin", "refs/heads/topic"), "")
        result = self.action("push", **target)
        self.assertEqual((result["changes"]["upstream"], result["changes"]["ahead"]), ("origin/topic", 0))
        self.assertEqual(self.git("ls-remote", "origin", "refs/heads/topic").split()[0], self.git("rev-parse", "HEAD").strip())

    def test_remote_urls_are_redacted(self):
        for url, shown in (("https://user:token@github.com/o/r.git", "https://***@github.com/o/r.git"),
                           ("https://ghp_secret@github.com/o/r.git", "https://***@github.com/o/r.git"),
                           ("ssh://git:pw@host/r.git", "ssh://git:***@host/r.git"),
                           ("ssh://git@host/r.git", "ssh://git@host/r.git"),
                           ("git@github.com:o/r.git", "git@github.com:o/r.git"),
                           ("/srv/remote.git", "/srv/remote.git")):
            self.assertEqual(workspace.redact_url(url), shown)

    def test_check_summary(self):
        rollup = [{"status": "COMPLETED", "conclusion": "SUCCESS"}, {"status": "IN_PROGRESS", "conclusion": ""},
                  {"status": "COMPLETED", "conclusion": "FAILURE"}, {"state": "PENDING"}, {"state": "SUCCESS"}]
        self.assertEqual(workspace.check_summary(rollup), {"passed": 2, "failed": 1, "pending": 2})
        self.assertEqual(workspace.check_summary(None), {"passed": 0, "failed": 0, "pending": 0})

    def test_pr_status_degrades_without_cli_auth_or_pull_request(self):
        with mock.patch.object(workspace.shutil, "which", return_value=None):
            self.assertEqual(self.action("pr-status")["state"], "unavailable")
        done = lambda code, out=b"", err=b"": subprocess.CompletedProcess([], code, out, err)
        with mock.patch.object(workspace.shutil, "which", return_value="/usr/bin/gh"), mock.patch.object(workspace, "gh") as gh:
            gh.side_effect = [done(1)]
            self.assertEqual(self.action("pr-status")["state"], "signed-out")
            gh.side_effect = [done(0), done(1, err=b'no pull requests found for branch "main"')]
            result = self.action("pr-status")
            self.assertEqual((result["state"], result["suggestedTitle"], result["branch"]), ("none", "initial", "main"))
            gh.side_effect = [done(0), done(1, err=b"https://user:secret@example.invalid failed")]
            self.assertNotIn("secret", json.dumps(self.action("pr-status")))
            payload = {"number": 7, "title": "Topic", "state": "OPEN", "url": "https://github.com/o/r/pull/7", "statusCheckRollup": [{"state": "SUCCESS"}]}
            gh.side_effect = [done(0), done(0, json.dumps(payload).encode())]
            result = self.action("pr-status")
            self.assertEqual((result["state"], result["pr"]["number"], result["pr"]["checks"]["passed"]), ("open", 7, 1))

    def test_pr_create_requires_a_pushed_branch(self):
        self.remote_fixture()
        self.git("switch", "--create", "topic")
        with self.assertRaisesRegex(ValueError, "Push this branch"):
            self.action("pr-create", title="Topic", body="")
        with self.assertRaisesRegex(ValueError, "title"):
            self.action("pr-create", title="two\nlines", body="")

    def two_hunk_file(self):
        lines = [f"line {n}\n" for n in range(1, 31)]
        (self.root / "tracked.txt").write_text("".join(lines))
        self.git("commit", "-am", "thirty lines")
        lines[1] = "changed top\n"
        lines[27] = "changed bottom\n"
        (self.root / "tracked.txt").write_text("".join(lines))

    def test_hunk_stage_and_unstage_on_temp_repo(self):
        self.git("config", "diff.noprefix", "true")
        self.two_hunk_file()
        working = self.action("diff", path="tracked.txt", staged=False)
        self.assertEqual(len(working["hunkIds"]), 2)
        result = self.action("stage-hunk", path="tracked.txt", hunk=1, id=working["hunkIds"][1])
        cached = self.git("diff", "--cached")
        self.assertIn("+changed bottom", cached)
        self.assertNotIn("changed top", cached)
        self.assertIn("+changed top", self.git("diff"))
        self.assertNotIn("changed bottom", self.git("diff"))
        self.assertEqual(len(result["fileDiff"]["hunkIds"]), 1)
        self.assertFalse(result["fileDiff"]["staged"])
        self.assertEqual([row["path"] for row in result["changes"]["staged"]], ["tracked.txt"])
        staged = self.action("diff", path="tracked.txt", staged=True)
        self.assertEqual(len(staged["hunkIds"]), 1)
        self.action("unstage-hunk", path="tracked.txt", hunk=0, id=staged["hunkIds"][0])
        self.assertEqual(self.git("diff", "--cached"), "")
        self.assertIn("changed bottom", self.git("diff"))
        self.assertIn("changed bottom", (self.root / "tracked.txt").read_text())

    def test_stale_hunk_is_refused_without_touching_the_index(self):
        self.two_hunk_file()
        working = self.action("diff", path="tracked.txt", staged=False)
        text = (self.root / "tracked.txt").read_text().replace("changed top", "changed again")
        (self.root / "tracked.txt").write_text(text)
        for hunk, ident in ((0, working["hunkIds"][0]), (5, working["hunkIds"][0]), (1, working["hunkIds"][0])):
            with self.subTest(hunk=hunk), self.assertRaisesRegex(ValueError, "out of date"):
                self.action("stage-hunk", path="tracked.txt", hunk=hunk, id=ident)
        self.assertEqual(self.git("diff", "--cached"), "")

    def test_new_untracked_and_renamed_files_are_staged_whole(self):
        (self.root / "new.txt").write_text("new\n")
        self.git("add", "--", "new.txt")
        self.assertEqual(self.action("diff", path="new.txt", staged=True)["hunkIds"], [])
        with self.assertRaisesRegex(ValueError, "out of date"):
            self.action("unstage-hunk", path="new.txt", hunk=0, id="0" * 64)
        (self.root / "untracked.txt").write_text("untracked\n")
        self.assertEqual(self.action("diff", path="untracked.txt", staged=False)["hunkIds"], [])
        with self.assertRaisesRegex(ValueError, "as a whole"):
            self.action("stage-hunk", path="untracked.txt", hunk=0, id="0" * 64)
        self.git("mv", "tracked.txt", "moved.txt")
        self.assertEqual(self.action("diff", path="moved.txt", paths=["moved.txt", "tracked.txt"], staged=True)["hunkIds"], [])



if __name__ == "__main__":
    unittest.main()
