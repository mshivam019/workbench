#!/usr/bin/env python3
"""Private native Chat dispatch and resident JSONL turn protocol.

During a turn the worker reads only approval replies from stdin:
{"op": "approval", "turnId": ..., "requestId": ..., "decision": "allow"|"always"|"deny"}.
"""
from contextlib import contextmanager
import argparse
import fcntl
import hashlib
import importlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import uuid
import checkpoints
from chat_attachments import validate as validate_attachments
from providers import ProviderError

ENGINES = {"omp": "omp_worker", "opencode": "opencode_chat", "codex": "codex_runtime",
           "claude": "claude_runtime", "gemini": "gemini_provider"}
MAX_REQUEST = 1024 * 1024
MESSAGE_ID = uuid.uuid4().hex
TURN_ID = None
PERMISSION_MODES = ("ask", "all")
DECISIONS = ("allow", "always", "deny")
MAX_APPROVAL_DETAIL = 6000


class Approver:
    """Asks the app to approve one tool action; `all` mode grants without asking.

    Adapters call it with a short title and detail and receive allow, always or deny.
    EOF on stdin (the app closed the worker) denies the request.
    """

    def __init__(self, mode, read=None):
        self.mode = mode if mode in PERMISSION_MODES else "ask"
        self.read = read or (lambda: sys.stdin.readline(MAX_REQUEST + 1))
        self.serial = 0

    def __call__(self, kind, title, detail="", session=True):
        if self.mode == "all":
            return "allow"
        self.serial += 1
        ident = "approval-" + str(self.serial)
        detail = detail if isinstance(detail, str) else str(detail)
        if len(detail) > MAX_APPROVAL_DETAIL:
            detail = detail[:MAX_APPROVAL_DETAIL] + "\n…"
        emit({"type": "approval", "requestId": ident, "kind": kind, "title": title,
              "detail": detail, "session": bool(session)})
        decision = "deny"
        while True:
            line = self.read()
            if not line:
                break
            try:
                reply = json.loads(line)
            except ValueError:
                continue
            if (isinstance(reply, dict) and reply.get("op") == "approval" and reply.get("requestId") == ident
                    and reply.get("turnId") == TURN_ID and reply.get("decision") in DECISIONS):
                decision = reply["decision"]
                if decision == "always" and not session:
                    decision = "allow"
                break
        emit({"type": "approval_resolved", "requestId": ident, "decision": decision})
        return decision


def emit(event):
    if event.get("type") in ("text_delta", "text"):
        event.setdefault("messageID", MESSAGE_ID)
        event.setdefault("partID", "text")
    if TURN_ID is not None:
        event["turnId"] = TURN_ID
    print(json.dumps(event, ensure_ascii=False), flush=True)


@contextmanager
def conversation_lock(engine, project):
    """One native or interactive owner per canonical project and engine."""
    directory = Path.home() / ".local/state/workbench/chat-locks"
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    key = hashlib.sha256(project.encode()).hexdigest()
    descriptor = os.open(directory / (engine + "-" + key + ".lock"), os.O_CREAT | os.O_RDWR, 0o600)
    with os.fdopen(descriptor, "w") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ProviderError("This project's " + engine + " conversation is already open in native Chat or CLI terminal. Close the native session or exit the CLI before switching views.") from None
        yield lock.fileno()


def validate_request(request, engine=None, project=None):
    if not isinstance(request, dict):
        raise ProviderError("Expected one Chat request object.")
    result = dict(request)
    for key, default in (("engine", "omp"), ("model", ""), ("thinkingLevel", ""), ("message", "")):
        result.setdefault(key, default)
        if not isinstance(result[key], str):
            raise ProviderError("Chat requires tool, project, model, thinking-level and message strings.")
    if result["engine"] not in ENGINES or not isinstance(result.get("project"), str):
        raise ProviderError("Chat requires an installed native tool and a project directory.")
    canonical = str(Path(result["project"]).resolve(strict=True))
    if not Path(canonical).is_dir():
        raise ProviderError("The Chat project is not a directory.")
    if (engine is not None and result["engine"] != engine) or (project is not None and canonical != project):
        raise ProviderError("A resident Chat worker cannot change tool or project.")
    result["project"] = canonical
    result["attachments"] = validate_attachments(result.get("attachments", []))
    result["permissions"] = result.get("permissions") if result.get("permissions") in PERMISSION_MODES else "ask"
    if not result["message"].strip() and not result["attachments"]:
        raise ProviderError("Enter a message or attach a file before sending.")
    return result


def safe_detail(error, module=None):
    safe = [ProviderError]
    if module is not None:
        safe.extend(value for value in (getattr(module, "SafeError", None), getattr(module, "ChatError", None)) if isinstance(value, type))
    return str(error) if isinstance(error, tuple(safe)) else "The selected tool's native Chat protocol could not complete. Inspect its account/setup in Tools; no credentials or history were reset. This turn was not replayed."


def native_pid(session):
    pid = getattr(session, "pid", None)
    if isinstance(pid, int):
        return pid
    process = getattr(session, "process", None)
    return getattr(process, "pid", None)


def catalog_request_id(line, oversized):
    """The request ID when a line asks the resident session for its model catalog."""
    if oversized:
        return None
    try:
        request = json.loads(line)
    except ValueError:
        return None
    if not isinstance(request, dict) or request.get("op") != "catalog":
        return None
    identity = request.get("id")
    return identity if isinstance(identity, str) and 0 < len(identity) <= 128 else None


def turn_checkpoint(project, before):
    """Reports the files this turn changed so the app can offer to undo them."""
    try:
        after = checkpoints.snapshot(project)
        files = checkpoints.changed(project, before, after) if after else []
    except (OSError, subprocess.SubprocessError, ValueError):
        return
    if files:
        emit({"type": "checkpoint", "before": before, "after": after,
              "count": len(files), "files": files[:checkpoints.MAX_LISTED]})


def worker(engine, project):
    global MESSAGE_ID, TURN_ID
    module, session, selection = None, None, None
    with conversation_lock(engine, project):
        try:
            while True:
                line = sys.stdin.readline(MAX_REQUEST + 1)
                if not line:
                    return 0
                # Drain an oversized request to keep the next explicit Send framed.
                oversized = len(line) > MAX_REQUEST
                if oversized and not line.endswith("\n"):
                    while line and not line.endswith("\n"):
                        line = sys.stdin.readline(MAX_REQUEST + 1)
                request, exit_code, before = None, 1, None
                TURN_ID, MESSAGE_ID = "", uuid.uuid4().hex
                catalog_id = catalog_request_id(line, oversized)
                if catalog_id is not None:
                    # Answer from the already-running CLI; never start, close or change the session.
                    TURN_ID = catalog_id
                    code = 1
                    try:
                        if session is None or not hasattr(session, "catalog"):
                            raise ProviderError("No open session can list this CLI's models.")
                        from providers import finish
                        emit({"type": "catalog", "catalog": finish(engine, session.catalog())})
                        code = 0
                    except Exception as error:
                        emit({"type": "error", "error": safe_detail(error, module)})
                    emit({"type": "turn_end", "turnId": TURN_ID, "exit": code})
                    TURN_ID = None
                    continue
                try:
                    if oversized:
                        raise ProviderError("Chat request exceeded the supported payload limit.")
                    request = json.loads(line)
                    identity = request.get("id") if isinstance(request, dict) else None
                    if not isinstance(identity, str) or not identity or len(identity) > 128:
                        raise ProviderError("Each resident Chat turn requires a unique request ID.")
                    TURN_ID = identity
                    request = validate_request(request, engine, project)
                    requested = (request["model"], request["thinkingLevel"])
                    if session is not None and engine != "omp" and requested != selection:
                        session.close()
                        session = None
                    if session is None:
                        emit({"type": "worker_info", "engine": engine, "workerPid": os.getpid(), "nativePid": None})
                        module = importlib.import_module(ENGINES[engine])
                        session = module.Session(project, *requested)
                    selection = requested
                    emit({"type": "worker_info", "engine": engine, "workerPid": os.getpid(), "nativePid": native_pid(session)})
                    request["approve"] = Approver(request["permissions"])
                    before = checkpoints.snapshot(project)
                    exit_code = session.turn(request, emit)
                    if type(exit_code) is not int:
                        raise ProviderError("The native tool did not report a turn exit status.")
                except Exception as error:
                    emit({"type": "error", "error": safe_detail(error, module)})
                    exit_code = 1
                finally:
                    if before is not None:
                        turn_checkpoint(project, before)
                    if exit_code != 0 and session is not None:
                        try:
                            session.close()
                        except Exception as error:
                            emit({"type": "error", "error": safe_detail(error, module)})
                        finally:
                            session = None
                    emit({"type": "turn_end", "turnId": TURN_ID, "exit": exit_code})
                    TURN_ID = None
        finally:
            if session is not None:
                session.close()


def run_chat(args, project):
    """One-shot compatibility entry; adapters still own the actual native process."""
    request = {"engine": args.engine, "project": project, "model": args.model,
               "thinkingLevel": getattr(args, "thinking_level", ""), "message": args.message,
               "attachments": getattr(args, "attachments", [])}
    module = importlib.import_module(ENGINES[args.engine])
    try:
        with module.Session(project, args.model, request["thinkingLevel"]) as session:
            return session.turn(request, emit)
    except Exception as error:
        emit({"type": "error", "error": safe_detail(error, module)})
        return 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project")
    parser.add_argument("--model", default="")
    parser.add_argument("--thinking-level", default="")
    parser.add_argument("--engine", choices=tuple(ENGINES), default="omp")
    parser.add_argument("--stdin", action="store_true")
    parser.add_argument("--worker", action="store_true")
    parser.add_argument("message", nargs="?")
    args = parser.parse_args()
    if args.worker:
        if not args.project:
            raise ProviderError("A resident worker requires a project directory.")
        project = str(Path(args.project).resolve(strict=True))
        if not Path(project).is_dir():
            raise ProviderError("The Chat project is not a directory.")
        return worker(args.engine, project)
    if args.stdin:
        text = sys.stdin.read(MAX_REQUEST + 1)
        if len(text) > MAX_REQUEST:
            raise ProviderError("Chat request exceeded the supported payload limit.")
        request = validate_request(json.loads(text))
        args.engine, args.project, args.model = request["engine"], request["project"], request["model"]
        args.thinking_level, args.message, args.attachments = request["thinkingLevel"], request["message"], request["attachments"]
    else:
        request = validate_request({"engine": args.engine, "project": args.project, "model": args.model,
                                    "thinkingLevel": args.thinking_level, "message": args.message})
        args.project, args.attachments = request["project"], request["attachments"]
    with conversation_lock(args.engine, args.project):
        return run_chat(args, args.project)


def interrupted(signum, frame):
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    try:
        sys.exit(main())
    except (ProviderError, OSError, ValueError, ImportError, subprocess.TimeoutExpired) as error:
        emit({"type": "error", "error": safe_detail(error)})
        sys.exit(1)
