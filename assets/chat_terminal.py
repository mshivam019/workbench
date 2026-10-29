#!/usr/bin/env python3
"""Run the selected native conversation on the caller's PTY.

Prompt-free native APIs allocate/validate the same session used by Chat.
The shared conversation lock remains held until the actual CLI exits.
"""
import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys

from chat import conversation_lock
from providers import ProviderError


class _Closed(Exception):
    def __init__(self, signum):
        self.signum = signum


def _binary(name, env):
    executable = shutil.which(name, path=env.get("PATH"))
    if not executable:
        raise ProviderError(name + " is not installed. Install and sign in to this tool in Tools; no other CLI was substituted.")
    return executable


def _environment():
    env = dict(os.environ)
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(
        str(Path.home() / suffix) for suffix in (".local/bin", ".bun/bin", ".npm-global/bin", ".opencode/bin", "bin"))
    return env


def _native_model(args):
    # The picker already validated this exact catalog selection. Do not launch
    # every model/account discovery again merely to remove its namespace.
    namespace = {"codex": "codex", "claude": "claude", "gemini": "agy"}.get(args.engine)
    if namespace is None:
        return args.model
    prefix = namespace + "/"
    if not args.model.startswith(prefix) or not args.model[len(prefix):] or any(ord(c) < 32 for c in args.model):
        raise ProviderError("Choose an exact model from this CLI's catalog. No fallback model was selected.")
    return args.model[len(prefix):]


def _omp_command(args, env):
    import cli_sessions
    with cli_sessions.omp_session(args.project, env, args.model, getattr(args, "thinking_level", "")) as (_, state, command, child_env):
        # Pin the exact initialized session, including a newly created empty
        # one, instead of relying on the CLI's most-recent-session heuristic.
        if "--continue" in command:
            command.remove("--continue")
            command += ["--resume", state["sessionFile"]]
    return command, child_env


@contextmanager
def _command(args):
    env = _environment()
    native_model = _native_model(args) if args.engine not in ("omp", "opencode") else args.model
    if args.engine == "omp":
        yield _omp_command(args, env)
        return
    if args.engine == "opencode":
        import opencode_chat
        import opencode_runtime
        env = opencode_runtime.environment(env)
        env["PWD"] = args.project
        executable = _binary("opencode", env)
        import cli_sessions
        with opencode_runtime.server(executable, env, project=args.project) as (url, child_env, _):
            selected_model = opencode_chat._validate_model(url, child_env, args.project, args.model, getattr(args, "thinking_level", ""))
            session = cli_sessions.opencode_session(url, child_env, args.project)["id"]
            print("Opening this project's native OpenCode conversation. Exit the CLI before returning to native Chat.", flush=True)
            yield [executable, "mini", "--server", url, "--session", session, "--model", selected_model], child_env
        return
    if args.engine == "codex":
        import codex_runtime
        env = codex_runtime._environment(env)
        import cli_sessions
        session, env = cli_sessions.codex_session(args.project, env, native_model)
        with codex_runtime._Server(args.project, env) as server:
            thread = server.request("thread/read", {"threadId": session, "includeTurns": False}).get("thread", {})
            if thread.get("id") != session or thread.get("cwd") != args.project:
                raise ProviderError("Codex returned a different native session or project. No replacement was started.")
            if thread.get("status", {}).get("type") == "active":
                raise ProviderError("Codex is still answering in this conversation. Wait before opening its terminal.")
        command = [_binary("codex", env), "resume", session]
        if getattr(args, "thinking_level", ""):
            command += ["-c", "model_reasoning_effort=" + json.dumps(args.thinking_level)]
        yield command + ["--model", native_model, "--cd", args.project], env
        return
    if args.engine == "claude":
        import claude_runtime
        env = claude_runtime._environment(env)
        import cli_sessions
        session, transcript, env = cli_sessions.claude_session(args.project, env)
        command = [_binary("claude", env), "--model", native_model]
        if getattr(args, "thinking_level", ""):
            command += ["--effort", args.thinking_level]
        command += ["--resume", session] if transcript else ["--session-id", session]
        yield command, env
        return
    import gemini_provider
    import antigravity_sessions
    session = antigravity_sessions.ensure_session(args.project, env, gemini_provider.executable(env))
    command = [gemini_provider.executable(env), "--model", native_model]
    if getattr(args, "thinking_level", ""):
        command += ["--effort", args.thinking_level]
    command += ["--conversation", session]
    yield command, env


def _interactive(command, env, project, lock_fd):
    process = subprocess.Popen(command, cwd=project, env=env, pass_fds=(lock_fd,))
    previous = {}

    def close(signum, _):
        raise _Closed(signum)

    try:
        # The CLI receives terminal Ctrl-C itself. The supervising process must
        # not abandon it and release the shared conversation lock early.
        previous[signal.SIGINT] = signal.signal(signal.SIGINT, lambda *_: None)
        for signum in (signal.SIGTERM, signal.SIGHUP):
            previous[signum] = signal.signal(signum, close)
        code = process.wait()
        return code if code >= 0 else 128 - code
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        for signum, handler in previous.items():
            signal.signal(signum, handler)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--engine", choices=("omp", "opencode", "codex", "claude", "gemini"), required=True)
    parser.add_argument("--project", required=True)
    parser.add_argument("--model", required=True, help="Exact catalog selectionId, including its provider namespace")
    parser.add_argument("--thinking-level", default="", help="Exact native effort/variant ID; empty uses CLI default")
    args = parser.parse_args()
    args.project = str(Path(args.project).resolve(strict=True))
    if not Path(args.project).is_dir():
        raise ProviderError("The selected project is not a directory.")
    if not sys.stdin.isatty() or not sys.stdout.isatty():
        raise ProviderError("CLI chat requires an interactive PTY. Open it inside Chat's CLI terminal view.")
    with conversation_lock(args.engine, args.project) as lock_fd:
        with _command(args) as (command, env):
            result = _interactive(command, env, args.project, lock_fd)
    print("\nCLI chat exited with status " + str(result) + ". Native Chat can now synchronize this same conversation's saved history.", flush=True)
    return result


if __name__ == "__main__":
    try:
        sys.exit(main())
    except _Closed as error:
        sys.exit(128 + error.signum)
    except Exception as error:
        # Only curated errors may enter the terminal from this supervisor.
        # CLI output itself goes directly to the PTY and is never captured.
        safe_types = (ProviderError,)
        for name in ("opencode_runtime", "codex_runtime", "claude_runtime", "gemini_provider", "antigravity_sessions"):
            module = sys.modules.get(name)
            safe = getattr(module, "SafeError", None)
            if isinstance(safe, type):
                safe_types += (safe,)
        print("\nCLI chat: " + (str(error) if isinstance(error, safe_types) else
              "The selected native CLI/session could not be opened. Check its installation, sign-in and session in Tools; no fallback, account reset or history replacement was performed."), file=sys.stderr, flush=True)
        sys.exit(1)
