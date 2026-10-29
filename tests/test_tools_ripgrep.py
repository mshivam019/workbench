import importlib.util
import sys
from pathlib import Path
import unittest
from unittest import mock


ASSETS = Path(__file__).resolve().parents[1] / "assets"
SPEC = importlib.util.spec_from_file_location("workbench_tools_ripgrep", ASSETS / "tools.py")
tools = importlib.util.module_from_spec(SPEC)
sys.path.insert(0, str(ASSETS))
try:
    SPEC.loader.exec_module(tools)
finally:
    sys.path.remove(str(ASSETS))


class RipgrepToolTest(unittest.TestCase):
    def test_catalog_uses_real_rg_executable_and_debian_package(self):
        row = tools.BY_ID["ripgrep"]
        self.assertEqual(row["command"], "rg")
        self.assertEqual(row["package"], "ripgrep")
        with mock.patch.object(tools, "detected_installation", return_value={"installed": True, "health": "detected", "version": ""}), mock.patch.object(tools.tailscale_runtime, "status", return_value={"installed": False, "loginNeeded": False, "connection": "not_running", "connectionDetail": "Stopped"}):
            result = next(row for row in tools.snapshot({}) if row["id"] == "ripgrep")
        self.assertEqual(result["account"]["state"], "not_required")

    def test_status_only_runs_local_rg_version_and_requires_no_account(self):
        states = {}
        with mock.patch.object(tools, "executable", return_value="/usr/bin/rg"), mock.patch.object(tools, "executable_stamp", return_value=["rg"]), mock.patch.object(tools, "run", return_value=(0, "ripgrep 14.1.1\n", "")) as run:
            result = tools.status("ripgrep", states)
        self.assertEqual(result["state"], "not_required")
        run.assert_called_once_with(["/usr/bin/rg", "--version"], timeout=12)
        self.assertEqual(states[tools.INSTALL_CACHE_KEY]["ripgrep"]["version"], "14.1.1")

    def test_small_install_checks_total_download_without_refreshing_indexes(self):
        plan = "'https://deb.debian.org/ripgrep.deb' ripgrep.deb 1500000 SHA256:fixture\n"
        with mock.patch.object(tools, "run", side_effect=[(1, "", ""), (0, plan, "")]) as run, mock.patch.object(tools, "checked_install") as install:
            tools.apt(["ripgrep"], small=True)
        self.assertIn("--print-uris", run.call_args_list[1].args[0])
        install.assert_called_once()
        self.assertEqual(install.call_args.args[0][:2], ["apt-get", "install"])
        self.assertIn("ripgrep", install.call_args.args[0])
        self.assertNotIn("update", install.call_args.args[0])

    def test_large_unreadable_or_unavailable_plan_never_installs_or_refreshes(self):
        for response in ((0, "'https://deb.debian.org/large.deb' large.deb 10485761 SHA256:fixture\n", ""),
                         (0, "'https://deb.debian.org/bad.deb' bad.deb unknown SHA256:fixture\n", ""),
                         (100, "", "Missing package indexes")):
            with self.subTest(response=response), mock.patch.object(tools, "run", side_effect=[(1, "", ""), response]), mock.patch.object(tools, "checked_install") as install:
                with self.assertRaises(tools.SafeError):
                    tools.apt(["ripgrep"], small=True)
                install.assert_not_called()


if __name__ == "__main__":
    unittest.main()
