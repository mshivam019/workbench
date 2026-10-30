import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "assets" / "workspace.py"
SPEC = importlib.util.spec_from_file_location("workspace_paths", SCRIPT)
workspace = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(workspace)


class ProjectPathTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix="project-paths-")
        self.home = Path(self.temp.name)
        self.managed = self.home / "GitHub"
        self.managed.mkdir()
        self.home_patch = mock.patch.object(workspace.Path, "home", return_value=self.home)
        self.home_patch.start()

    def tearDown(self):
        self.home_patch.stop()
        self.temp.cleanup()

    def test_well_formed_project_path(self):
        for value in ("/root/GitHub/test", "/root/GitHub/project with spaces", "/root/GitHub/test/"):
            with self.subTest(value=value):
                self.assertTrue(workspace.well_formed_project_path(value))
        for value in ("\\/root\\/GitHub\\/test", "/root/GitHub/\\/root\\/GitHub\\/test", "test", "~/GitHub/test", "",
                      "/", "/root//GitHub", "/root/GitHub/../etc", "/root/./GitHub", "/root/Git\nHub", None, 7):
            with self.subTest(value=value):
                self.assertFalse(workspace.well_formed_project_path(value))

    def test_open_create_init_reject_escaped_or_relative_paths(self):
        with mock.patch.object(workspace, "run") as command, mock.patch.object(workspace, "repository") as repository:
            for op in ("open", "create", "init"):
                for value in ("\\/root\\/GitHub\\/test", "/root/GitHub/\\/root\\/GitHub\\/test", "relative/test"):
                    with self.subTest(op=op, value=value), self.assertRaisesRegex(ValueError, "absolute folder path"):
                        workspace.main({"op": op, "path": value})
            command.assert_not_called()
            repository.assert_not_called()
        self.assertEqual(list(self.managed.iterdir()), [])

    def test_projects_skips_malformed_repository_folders(self):
        (self.managed / "good" / ".git").mkdir(parents=True)
        (self.managed / "\\" / "root\\" / "GitHub\\" / "test" / ".git").mkdir(parents=True)
        with mock.patch.object(workspace.shutil, "which", return_value=None):
            self.assertEqual(workspace.main({"op": "projects"}), [str((self.managed / "good").resolve())])

    def test_projects_skips_relative_or_escaped_zoxide_entries(self):
        good = str(self.managed / "good")
        listing = "\n".join(["\\/root\\/GitHub\\/test", "GitHub/test", good])
        with mock.patch.object(workspace.shutil, "which", return_value="/usr/bin/zoxide"), \
                mock.patch.object(workspace, "text", return_value=listing), \
                mock.patch.object(workspace, "repository", side_effect=lambda name: Path(name)) as repository:
            self.assertEqual(workspace.main({"op": "projects"}), [good])
        repository.assert_called_once_with(good)


if __name__ == "__main__":
    unittest.main()
