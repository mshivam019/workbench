from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ASSETS = Path(__file__).resolve().parents[1] / "assets"
sys.path.insert(0, str(ASSETS))
import checkpoints
import packages
import storage


class StorageCleanTest(unittest.TestCase):
    def project(self, home):
        root = home / "GitHub/app"
        (root / "node_modules/pkg").mkdir(parents=True)
        (root / "node_modules/pkg/index.js").write_bytes(b"x" * 2_000_000)
        (root / "src").mkdir()
        (root / "src/main.js").write_text("keep\n")
        subprocess.run(["git", "init", "-q"], cwd=root, check=True)
        return root

    def patched(self, home):
        return mock.patch.multiple(storage, HOME=home, PROJECTS=home / "GitHub", CACHES={})

    def test_cleans_rebuildable_folders_and_keeps_sources(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            root = self.project(home)
            with self.patched(home):
                scan = storage.scan()
                ids = [item["id"] for project in scan["projects"] for item in project["items"]]
                self.assertEqual(ids, ["project:app:node_modules"])
                result = storage.clean(ids)
            self.assertEqual(result["failed"], [])
            self.assertFalse((root / "node_modules").exists())
            self.assertEqual((root / "src/main.js").read_text(), "keep\n")

    def test_unknown_or_crafted_ids_are_refused(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            root = self.project(home)
            with self.patched(home):
                result = storage.clean(["project:app:src", "project:app:../../etc", "cache:dir:../GitHub"])
            self.assertEqual(len(result["failed"]), 3)
            self.assertTrue((root / "src/main.js").exists())

    def test_symlinked_build_folder_is_not_offered(self):
        with tempfile.TemporaryDirectory() as directory, tempfile.TemporaryDirectory() as outside:
            home = Path(directory)
            root = self.project(home)
            (Path(outside) / "keep.txt").write_text("outside\n")
            (root / "dist").symlink_to(outside)
            with self.patched(home):
                ids = [item["id"] for project in storage.scan()["projects"] for item in project["items"]]
            self.assertNotIn("project:app:dist", ids)

    def test_removing_checkpoints_disables_their_undo(self):
        with tempfile.TemporaryDirectory() as directory:
            home = Path(directory)
            root = self.project(home)
            subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t.invalid", "commit", "-q", "--allow-empty", "-m", "base"], cwd=root, check=True)
            before = checkpoints.snapshot(str(root))
            (root / "src/main.js").write_text("agent\n")
            after = checkpoints.snapshot(str(root))
            with self.patched(home):
                self.assertIn("checkpoints:app", [item["id"] for project in storage.scan()["projects"] for item in project["items"]])
                self.assertEqual(storage.clean(["checkpoints:app"])["failed"], [])
            self.assertEqual(checkpoints._git(root, "for-each-ref", "refs/workbench/"), b"")
            with self.assertRaisesRegex(ValueError, "removed"):
                checkpoints.undo(str(root), before, after)


class PackageCommandTest(unittest.TestCase):
    def test_install_commands_per_source(self):
        with mock.patch.object(packages, "lists_stale", return_value=False), \
                mock.patch.object(packages.shutil, "which", return_value="/usr/bin/pipx"):
            self.assertEqual(packages.command("install", "apt", "htop"), [["apt-get", "install", "-y", "--no-install-recommends", "htop"]])
            self.assertEqual(packages.command("install", "npm", "@scope/tool"), [["npm", "install", "-g", "@scope/tool"]])
            self.assertEqual(packages.command("remove", "python", "httpie"), [["pipx", "uninstall", "httpie"]])

    def test_stale_lists_refresh_before_apt_install(self):
        with mock.patch.object(packages, "lists_stale", return_value=True):
            self.assertEqual(packages.command("install", "apt", "htop")[0], ["apt-get", "update"])

    def test_python_installs_pipx_first_when_missing(self):
        with mock.patch.object(packages, "lists_stale", return_value=False), \
                mock.patch.object(packages.shutil, "which", return_value=None):
            steps = packages.command("install", "python", "httpie")
        self.assertEqual(steps[-2:], [["apt-get", "install", "-y", "--no-install-recommends", "pipx"], ["pipx", "install", "httpie"]])

    def test_option_like_and_shell_names_are_rejected(self):
        for name in ("-y", "--purge", "htop; rm -rf /", "../x", ""):
            with self.assertRaises(packages.Failure):
                packages.command("install", "apt", name)

    def test_runtime_packages_cannot_be_removed(self):
        for source, name in (("apt", "git"), ("apt", "python3"), ("bun", "@opencode/cli")):
            with self.assertRaisesRegex(packages.Failure, "cannot be removed"):
                packages.command("remove", source, name)


if __name__ == "__main__":
    unittest.main()
