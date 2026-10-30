import importlib.util
import json
from pathlib import Path
import tempfile
import textwrap
import unittest
from unittest import mock


SCRIPT = Path(__file__).resolve().parents[1] / "assets" / "devtools.py"
SPEC = importlib.util.spec_from_file_location("devtools", SCRIPT)
devtools = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(devtools)

HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
TCP = HEADER + (
    "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 1 1 0 100 0 0 10 0\n"  # 127.0.0.1:8080
    "   1: 00000000:1435 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 2 1 0 100 0 0 10 0\n"  # 0.0.0.0:5173
    "   2: 0100007F:041F 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 3 1 0 100 0 0 10 0\n"  # proxy 1055
    "   3: 0100007F:1F91 0100007F:C350 01 00000000:00000000 00:00000000 00000000 10123 0 4 1 0 100 0 0 10 0\n"  # established
    "   4: 0B01A8C0:0BB8 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 5 1 0 100 0 0 10 0\n"  # 192.168.1.11:3000
)
TCP6 = HEADER + (
    "   0: 00000000000000000000000001000000:0FA0 00000000000000000000000000000000:0000 0A 0 0 0 10123 0 6 1 0 100 0 0 10 0\n"  # ::1:4000
    "   1: 00000000000000000000000000000000:1770 00000000000000000000000000000000:0000 0A 0 0 0 10123 0 7 1 0 100 0 0 10 0\n"  # :::6000
    "   2: 0000000000000000FFFF00000100007F:1F90 00000000000000000000000000000000:0000 0A 0 0 0 10123 0 8 1 0 100 0 0 10 0\n"  # ::ffff:127.0.0.1:8080
)


class PortsTest(unittest.TestCase):
    def test_parses_listening_loopback_and_wildcard(self):
        self.assertEqual(devtools.listening(TCP, False), [(8080, "127.0.0.1"), (5173, "0.0.0.0")])
        self.assertEqual(devtools.listening(TCP6, True), [(4000, "::1"), (6000, "::"), (8080, "127.0.0.1")])

    def test_merges_tables_and_prefers_ipv4(self):
        files = {"/proc/net/tcp": TCP, "/proc/net/tcp6": TCP6, "/proc/sys/net/ipv4/ip_local_port_range": "32768\t60999\n"}
        with mock.patch("builtins.open", lambda path, **_: mock.mock_open(read_data=files[path])()):
            result = devtools.ports()
        self.assertEqual(result, {"ok": True, "ports": [
            {"port": 4000, "address": "::1"}, {"port": 5173, "address": "127.0.0.1"},
            {"port": 6000, "address": "127.0.0.1"}, {"port": 8080, "address": "127.0.0.1"},
        ]})

    def test_filters_other_apps_and_ephemeral_ports(self):
        table = HEADER + (
            "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 1 1 0 100 0 0 10 0\n"  # ours, 8080
            "   1: 0100007F:1435 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10999 0 2 1 0 100 0 0 10 0\n"  # other app
            "   2: 0100007F:A000 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10123 0 3 1 0 100 0 0 10 0\n"  # port 0 server, 40960
        )
        self.assertEqual(devtools.listening(table, False, "10123", (32768, 60999)), [(8080, "127.0.0.1")])

    def test_reports_denied_proc_net(self):
        def denied(path, **_):
            raise PermissionError(path)
        with mock.patch("builtins.open", denied):
            self.assertEqual(devtools.ports(), {"ok": False})


class ScriptsTest(unittest.TestCase):
    def project(self, files):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        root = Path(folder.name)
        for name, content in files.items():
            (root / name).write_text(textwrap.dedent(content))
        return root

    def commands(self, files):
        return [(s["label"], s["command"], s["server"]) for s in devtools.scripts(self.project(files))["scripts"]]

    def test_package_json_uses_lockfile_manager(self):
        found = self.commands({"package.json": json.dumps({"scripts": {"dev": "vite", "test": "vitest", "bad name": "x"}}), "pnpm-lock.yaml": ""})
        self.assertEqual(found, [("dev", "pnpm run dev", True), ("test", "pnpm run test", False)])

    def test_pyproject_sources(self):
        found = self.commands({"uv.lock": "", "pyproject.toml": """
            [project.scripts]
            serve = "app:main"
            [tool.poe.tasks]
            lint = "ruff check"
            _hidden = "x"
            [tool.pdm.scripts]
            test = "pytest"
        """})
        self.assertEqual(found, [("serve", "uv run serve", True), ("test", "pdm run test", False), ("lint", "poe lint", False)])

    def test_invalid_pyproject_is_ignored(self):
        self.assertEqual(self.commands({"pyproject.toml": "[project\n"}), [])

    def test_justfile_recipes(self):
        found = self.commands({"justfile": """
            set shell := ["bash", "-c"]
            version := "1"
            alias b := build

            # Build it
            build mode='debug': test
                cargo build

            @dev:
                cargo run

            deploy target:
                ./deploy {{target}}

            [private]
            helper:
                true

            _secret:
                true

            check *args:
                cargo check {{args}}
        """})
        self.assertEqual(found, [("just build", "just build", False), ("just dev", "just dev", True), ("just check", "just check", False)])

    def test_taskfile_tasks(self):
        found = self.commands({"Taskfile.yml": """
            version: '3'
            vars:
              NAME: app
            tasks:
              dev:
                cmds:
                  - go run .
              build:
                desc: Build
                cmds:
                  - go build
              setup:
                internal: true
                cmds:
                  - echo
              docs:serve: mkdocs serve
        """})
        self.assertEqual(found, [("task dev", "task dev", True), ("task build", "task build", False), ("task docs:serve", "task docs:serve", False)])

    def test_makefile_targets(self):
        found = self.commands({"Makefile": "CC := gcc\nall: build\nbuild:\n\tgcc x.c\n.PHONY: all\nserve:\n\tpython -m http.server\n"})
        self.assertEqual(found, [("make all", "make all", False), ("make build", "make build", False), ("make serve", "make serve", True)])


class SummaryTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)

    def touch(self, *names):
        for name in names:
            (self.root / name).parent.mkdir(parents=True, exist_ok=True)
            (self.root / name).write_text("")

    def summary(self, text):
        return devtools.summarize(textwrap.dedent(text), self.root)

    def test_vitest(self):
        self.touch("src/sum.test.ts")
        result = self.summary("""
             \x1b[31mFAIL\x1b[39m  src/sum.test.ts > sum > adds
            AssertionError: expected 3 to be 4
             \u276f src/sum.test.ts:6:17
             FAIL  src/gone.test.ts > x

             Test Files  1 failed | 2 passed (3)
                  Tests  1 failed | 9 passed | 2 skipped (12)
        """)
        self.assertEqual(result["framework"], "vitest")
        self.assertEqual((result["passed"], result["failed"], result["skipped"]), (9, 1, 2))
        self.assertEqual(result["failures"], [{"path": "src/sum.test.ts", "line": 6}])
        self.assertEqual(result["label"], "vitest: 1 failed · 9 passed · 2 skipped")

    def test_jest_absolute_stack(self):
        self.touch("src/sum.test.js")
        result = self.summary(f"""
            FAIL src/sum.test.js
              ● sum › adds
                  at Object.<anonymous> ({self.root}/src/sum.test.js:5:17)
            PASS src/other.test.js
            Tests:       1 failed, 1 skipped, 4 passed, 6 total
        """)
        self.assertEqual(result["framework"], "jest")
        self.assertEqual((result["passed"], result["failed"], result["skipped"]), (4, 1, 1))
        self.assertEqual(result["failures"], [{"path": "src/sum.test.js", "line": 5}])

    def test_pytest(self):
        self.touch("tests/test_a.py")
        result = self.summary("""
            ____ test_x ____
            tests/test_a.py:12: AssertionError
            =========================== short test summary info ============================
            FAILED tests/test_a.py::test_x - assert 1 == 2
            ERROR tests/../../outside.py::test_y
            ============= 1 failed, 10 passed, 1 skipped, 2 warnings in 0.12s ==============
        """)
        self.assertEqual(result["framework"], "pytest")
        self.assertEqual((result["passed"], result["failed"], result["skipped"]), (10, 1, 1))
        self.assertEqual(result["failures"], [{"path": "tests/test_a.py", "line": 12}])

    def test_pytest_quiet(self):
        self.assertEqual(self.summary("..\n2 passed in 0.01s\n")["label"], "pytest: 2 passed")

    def test_go_test_maps_package_to_folder(self):
        self.touch("go.mod", "pkg/calc/calc_test.go")
        (self.root / "go.mod").write_text("module example.com/app\n\ngo 1.22\n")
        result = self.summary("""
            --- FAIL: TestAdd (0.00s)
                calc_test.go:9: got 3, want 4
            FAIL
            FAIL\texample.com/app/pkg/calc\t0.004s
            ok  \texample.com/app/pkg/util\t(cached)
            ?   \texample.com/app/cmd\t[no test files]
        """)
        self.assertEqual(result["framework"], "go test")
        self.assertEqual(result["failed"], 1)
        self.assertEqual(result["failures"], [{"path": "pkg/calc/calc_test.go", "line": 9}])

    def test_go_test_counts_packages_without_verbose(self):
        result = self.summary("ok  \texample.com/app/a\t0.1s\nok  \texample.com/app/b\t0.1s\n")
        self.assertEqual(result["label"], "go test: 2 passed packages")

    def test_cargo_sums_binaries(self):
        self.touch("src/lib.rs")
        result = self.summary("""
            thread 'tests::adds' panicked at src/lib.rs:10:9:
            assertion failed
            test result: FAILED. 3 passed; 1 failed; 1 ignored; 0 measured; 0 filtered out; finished in 0.00s
            test result: ok. 2 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
        """)
        self.assertEqual(result["framework"], "cargo test")
        self.assertEqual((result["passed"], result["failed"], result["skipped"]), (5, 1, 1))
        self.assertEqual(result["failures"], [{"path": "src/lib.rs", "line": 10}])

    def test_node_tap(self):
        result = self.summary("# tests 3\n# pass 2\n# fail 1\n")
        self.assertEqual(result["label"], "node test: 1 failed · 2 passed")

    def test_plain_output_has_no_summary(self):
        self.assertIsNone(self.summary("hello\n[exit 0]\n"))


if __name__ == "__main__":
    unittest.main()
