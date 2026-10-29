#!/usr/bin/env python3
"""Bounded native session selection and authoritative history; never a prompt.

stdin: {"op":"sync|new|list|resume","engine":"omp|opencode|codex|claude|gemini","project":"/absolute/path","sessionId":"resume target"}
stdout: one compact UTF-8 JSON object. Errors contain no stale messages.
"""
from contextlib import ExitStack
import importlib
import json
from pathlib import Path
import sys

from chat import conversation_lock
from cli_sessions import MAX_PAYLOAD, SessionError
from providers import ProviderError


def sync(request):
    if not isinstance(request, dict) or request.get("op") not in ("sync", "new", "list", "resume") or request.get("engine") not in ("omp", "opencode", "codex", "claude", "gemini") or not isinstance(request.get("project"), str):
        raise SessionError("Native session operations require a selected CLI and project.", "request")
    project = str(Path(request["project"]).resolve(strict=True))
    if not Path(project).is_dir():
        raise SessionError("The selected Chat project is not a directory.", "request")
    engine = request["engine"]
    operation = request["op"]
    if operation == "resume" and (not isinstance(request.get("sessionId"), str) or not request["sessionId"]):
        raise SessionError("Choose a native session to resume.", "request")
    module = importlib.import_module("antigravity_sessions" if engine == "gemini" else "cli_sessions")
    with ExitStack() as stack:
        # Listing reads native metadata only; an idle resident worker or TTY
        # must not have to surrender its conversation just to open the chooser.
        if operation != "list":
            try:
                stack.enter_context(conversation_lock(engine, project))
            except ProviderError as error:
                raise SessionError(str(error), "busy") from None
        if operation == "list":
            result = module.list_sessions(engine, project)
            if not isinstance(result, dict) or not isinstance(result.get("sessions"), list):
                raise SessionError("The selected CLI returned an unsupported native session list.")
            result.update(ok=True, engine=engine, project=project)
        else:
            if operation == "new":
                result = module.new_session(engine, project)
            elif operation == "resume":
                result = module.resume_session(engine, project, request["sessionId"])
            else:
                result = module.snapshot(engine, project)
            if not isinstance(result, dict) or not isinstance(result.get("sessionId"), str) or not result["sessionId"] or not isinstance(result.get("messages"), list):
                raise SessionError("The selected CLI returned an unsupported native history snapshot.")
            result.update(ok=True, engine=engine, project=project, authoritative=True)
        return result


def main():
    try:
        raw = sys.stdin.buffer.read(65537)
        if len(raw) > 65536:
            raise SessionError("The history synchronization request is too large.", "request")
        result = sync(json.loads(raw))
        encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        if len(encoded) + 1 > MAX_PAYLOAD:
            raise SessionError("This conversation exceeds Workbench's history transfer limit. No messages were truncated or replaced. Continue in the CLI.", "overflow")
        code = 0
    except Exception as error:
        safe_types = (ProviderError,)
        for name in ("codex_runtime", "claude_runtime", "opencode_runtime", "antigravity_sessions", "gemini_provider"):
            safe = getattr(sys.modules.get(name), "SafeError", None)
            if isinstance(safe, type):
                safe_types += (safe,)
        result = {"ok": False, "code": getattr(error, "code", "unsupported"),
                  "error": str(error) if isinstance(error, safe_types) else
                  "The selected CLI's authoritative history could not be read. Inspect its installation, account and session in Tools; local messages and native history were preserved."}
        encoded = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        code = 1
    sys.stdout.buffer.write(encoded + b"\n")
    sys.stdout.buffer.flush()
    return code


if __name__ == "__main__":
    sys.exit(main())
