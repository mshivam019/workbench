"""Read agy 1.4's native SQLite trajectories; never terminal output or logs.

Resume/cache contract: https://antigravity.google/docs/cli/commands/resume
Prompt-free initialization uses the documented stream-json protocol with EOF.
The protobuf field numbers below come from agy 1.4.10's compiled official
cortex.proto descriptors and dbtrajectory.decomposeStep (whole Step payload).
Only user text and planner response text are decoded; thinking, tools, account
state, generation metadata and authentication stores are deliberately excluded.
Committed stream user-step receipts share the snapshot identity formatter and
conversation/project validation; no prompt content is used for correlation.
"""
from contextlib import closing
import hashlib
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile
import uuid

from gemini_provider import SafeError


_MAX_BLOB = 4 * 1024 * 1024
_MAX_TEXT = 2 * 1024 * 1024
_MAX_MESSAGES = 4000


def _project(project):
    path = Path(project).resolve(strict=True)
    if not path.is_dir():
        raise SafeError("Antigravity's selected project is not a directory.")
    return str(path)


def _pointer_path(project):
    return (Path.home() / ".local/share/workbench/sessions" /
            hashlib.sha256(project.encode()).hexdigest() / "gemini-session.json")


def _session_id(value):
    try:
        if not isinstance(value, str) or str(uuid.UUID(value)) != value:
            raise ValueError()
    except ValueError:
        raise SafeError("Antigravity's conversation ID is invalid. No replacement conversation was created.") from None
    return value


def _load_pointer(project):
    path = _pointer_path(project)
    if not path.exists():
        return None
    try:
        data = json.loads(path.read_text())
        session = _session_id(data.get("conversationId"))
        if data.get("project", project) != project:
            raise ValueError()
        return session
    except (OSError, ValueError, AttributeError, TypeError):
        raise SafeError("Antigravity's saved conversation reference cannot be read for this project. Native history was not reset.") from None


def _save_pointer(project, session):
    path = _pointer_path(project)
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as output:
            temporary = Path(output.name)
            json.dump({"conversationId": session, "project": project}, output)
        os.replace(temporary, path)
        temporary = None
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _varint(data, offset):
    value = 0
    for shift in range(0, 70, 7):
        if offset >= len(data):
            raise ValueError("truncated protobuf")
        byte = data[offset]
        offset += 1
        if shift == 63 and byte > 1:
            raise ValueError("oversized protobuf integer")
        value |= (byte & 127) << shift
        if byte < 128:
            return value, offset
    raise ValueError("oversized protobuf integer")


def _fields(data):
    """Iterate a bounded protobuf, retaining no unknown/private field values."""
    if not isinstance(data, bytes) or len(data) > _MAX_BLOB:
        raise ValueError("unsupported protobuf size")
    offset = 0
    while offset < len(data):
        key, offset = _varint(data, offset)
        number, wire = key >> 3, key & 7
        if not number or number >= 1 << 29:
            raise ValueError("invalid protobuf field")
        if wire == 0:
            value, offset = _varint(data, offset)
        elif wire == 2:
            size, offset = _varint(data, offset)
            end = offset + size
            if end > len(data):
                raise ValueError("truncated protobuf field")
            value = memoryview(data)[offset:end]
            offset = end
        elif wire in (1, 5):
            offset += 8 if wire == 1 else 4
            if offset > len(data):
                raise ValueError("truncated protobuf field")
            continue
        else:
            raise ValueError("unsupported protobuf wire type")
        yield number, wire, value


def _strings(data, field):
    return [bytes(value).decode("utf-8") for number, wire, value in _fields(data)
            if number == field and wire == 2]


def _one_text(data, field):
    values = _strings(data, field)
    if len(values) > 1:
        raise ValueError("duplicate protobuf text")
    return values[0] if values else ""


def _trajectory(connection, project, session):
    identities = connection.execute(
        "SELECT CASE WHEN length(trajectory_id)<=? THEN trajectory_id END, "
        "CASE WHEN length(cascade_id)=36 THEN cascade_id END FROM trajectory_meta LIMIT 2",
        (_MAX_BLOB,)).fetchall()
    if (len(identities) != 1 or identities[0][1] != session or
            not isinstance(identities[0][0], str) or not identities[0][0]):
        raise ValueError("conversation identity mismatch")
    metadata = connection.execute(
        "SELECT CASE WHEN length(data)<=? THEN data END "
        "FROM trajectory_metadata_blob WHERE id='main' LIMIT 2", (_MAX_BLOB,)).fetchall()
    if len(metadata) != 1 or metadata[0][0] is None:
        raise ValueError("missing or oversized native workspace metadata")
    data = metadata[0][0]
    if Path(project).as_uri() not in _strings(data, 7):
        raise ValueError("native workspace mismatch")
    roots = _strings(data, 6)
    if roots and roots != [session]:
        raise ValueError("native conversation metadata mismatch")
    return identities[0][0]


def _message_id(session, trajectory, index):
    return "agy:" + session + ":" + trajectory + ":" + str(index)


def committed_user_identity(project, session, index):
    """Resolve a stream's exact DONE user_input step, never prompt text/order."""
    if type(index) is not int or index < 0:
        raise SafeError("Antigravity omitted the accepted user's native step index. No guessed identity was used.")
    project = _project(project)
    session = _session_id(session)
    path = Path.home() / ".gemini/antigravity-cli/conversations" / (session + ".db")
    try:
        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=5)) as connection:
            connection.execute("PRAGMA query_only=ON")
            connection.execute("BEGIN")
            trajectory = _trajectory(connection, project, session)
            rows = connection.execute(
                "SELECT step_type, status FROM steps WHERE idx=? LIMIT 2", (index,)).fetchall()
            if rows != [(14, 3)]:
                raise ValueError("user step is not committed")
            return _message_id(session, trajectory, index)
    except (OSError, sqlite3.Error, ValueError, TypeError, UnicodeError):
        raise SafeError("Antigravity's accepted user step is not committed in the selected conversation/project. Native history was preserved and no guessed identity was used.") from None


def _bounded_response(project, result):
    """Check the complete transport envelope before any selection is published."""
    from cli_sessions import MAX_PAYLOAD, SessionError
    result.update(ok=True, engine="gemini", project=project, authoritative=True)
    if len(json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")) + 1 > MAX_PAYLOAD:
        raise SessionError("Antigravity's native history response exceeds Workbench's transfer limit. No histories were truncated or selections changed. Continue in the CLI.", "overflow")
    return result


def _read_snapshot(project, session):
    path = Path.home() / ".gemini/antigravity-cli/conversations" / (session + ".db")
    if not path.is_file():
        raise SafeError("Antigravity's selected native conversation database is missing. No new conversation or replacement history was created.")
    try:
        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=5)) as connection:
            connection.execute("PRAGMA query_only=ON")
            connection.execute("BEGIN")
            trajectory = _trajectory(connection, project, session)
            rows = connection.execute(
                "SELECT idx, step_type, step_format, length(step_payload), "
                "CASE WHEN length(step_payload)<=? THEN step_payload END "
                "FROM steps WHERE step_type IN (14,15) AND status=3 ORDER BY idx LIMIT ?",
                (_MAX_BLOB, _MAX_MESSAGES + 1,))
            messages = []
            total = 0
            for row_number, (index, kind, step_format, size, payload) in enumerate(rows):
                if row_number >= _MAX_MESSAGES or size is None or size > _MAX_BLOB or step_format != 0:
                    raise ValueError("unsupported native history size or format")
                # gemini_coder.Step.user_input=19 / planner_response=20.
                selected = [bytes(value) for number, wire, value in _fields(payload)
                            if number == (19 if kind == 14 else 20) and wire == 2]
                if len(selected) != 1:
                    raise ValueError("native step payload changed")
                content = selected[0]
                if kind == 14:
                    # CortexStepUserInput.items=3; TextOrScopeItem.text=1.
                    parts = [_one_text(bytes(value), 1) for number, wire, value in _fields(content)
                             if number == 3 and wire == 2]
                    text = "".join(parts) if parts else (_one_text(content, 1) or _one_text(content, 2))
                    role = "user"
                else:
                    # response=1, NEVER thinking=3/raw_thinking=16/tool_calls=7.
                    text = _one_text(content, 1)
                    role = "assistant"
                if not text:
                    continue
                total += len(text.encode("utf-8"))
                if total > _MAX_TEXT:
                    raise ValueError("native history exceeds snapshot limit")
                messages.append({"id": _message_id(session, trajectory, index),
                                 "role": role, "text": text, "status": "complete", "engine": "gemini"})
        from cli_sessions import _result
        result = _result("gemini", project, session, messages)
        result["source"] = "agy_native_sqlite"
        return _bounded_response(project, result)
    except (OSError, sqlite3.Error, ValueError, TypeError, UnicodeError):
        raise SafeError("Antigravity's native transcript could not be safely decoded or does not match this conversation/project. Workbench did not replace history. This adapter requires agy 1.4's SQLite Cortex step format.") from None


def _initialize_session(project, previous=None, env=None, binary=None):
    """Bootstrap a verified empty native conversation without selecting it."""
    if env is None:
        env = dict(os.environ, NO_COLOR="1")
    if binary is None:
        from gemini_provider import executable
        binary = executable(env)
    try:
        command = [binary, "--input-format", "stream-json", "--output-format", "stream-json"]
        process = subprocess.run(command, input="", stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 text=True, cwd=project, env=env, timeout=60)
        if process.returncode or len(process.stdout) > _MAX_BLOB:
            raise ValueError()
        events = [json.loads(line) for line in process.stdout.splitlines() if line.strip()]
        if len(events) != 1 or events[0].get("event") != "init" or events[0].get("init", {}).get("cwd") != project:
            raise ValueError()
        initialized = _session_id(events[0].get("conversation_id"))
        if initialized == previous:
            raise ValueError("bootstrap reused the selected conversation")
        result = _read_snapshot(project, initialized)
        if result["messages"]:
            raise ValueError("bootstrap returned a nonempty conversation")
        return result
    except (OSError, ValueError, TypeError, AttributeError, subprocess.TimeoutExpired):
        raise SafeError("Antigravity could not initialize a verified conversation without a prompt. No terminal-only conversation or guessed ID was used.") from None


def ensure_session(project, env=None, binary=None):
    """Get/create the exact native ID without a prompt; caller holds chat lock."""
    project = _project(project)
    session = _load_pointer(project)
    if session:
        _read_snapshot(project, session)
        return session
    result = _initialize_session(project, env=env, binary=binary)
    try:
        _save_pointer(project, result["sessionId"])
    except OSError:
        raise SafeError("Antigravity's verified conversation could not be selected. The previous selection and native history were preserved.") from None
    return result["sessionId"]


def new_session(engine, project):
    """Create and select a genuine empty native session; caller holds chat lock."""
    if engine != "gemini":
        raise SafeError("Antigravity history only supports the selected Gemini engine.")
    project = _project(project)
    previous = _load_pointer(project)
    result = _initialize_session(project, previous=previous)
    try:
        _save_pointer(project, result["sessionId"])
    except OSError:
        raise SafeError("Antigravity's new conversation could not be selected. The previous selection and all native histories were preserved.") from None
    return result


def list_sessions(engine, project):
    """Read every native database's bounded metadata without starting the CLI."""
    if engine != "gemini":
        raise SafeError("Antigravity history only supports the selected Gemini engine.")
    from cli_sessions import MAX_SESSIONS, SessionError
    project = _project(project)
    current = _load_pointer(project)
    directory = Path.home() / ".gemini/antigravity-cli/conversations"
    sessions = []
    try:
        if directory.exists():
            with os.scandir(directory) as entries:
                for scanned, entry in enumerate(entries, 1):
                    if scanned > MAX_SESSIONS * 4:
                        raise SessionError("Antigravity's native conversation directory exceeds the safe discovery limit. No sessions were truncated or selections changed. Use the CLI's session picker.", "overflow")
                    path = Path(entry.path)
                    if path.suffix != ".db":
                        continue
                    try:
                        session = _session_id(path.stem)
                        if not path.is_file():
                            continue
                        with closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True, timeout=1)) as connection:
                            connection.execute("PRAGMA query_only=ON")
                            # A damaged/unindexed unrelated database must not stall discovery.
                            connection.set_progress_handler(lambda: 1, 100000)
                            connection.execute("BEGIN")
                            _trajectory(connection, project, session)
                        updated = path.stat().st_mtime_ns // 1000000
                    except (SafeError, OSError, sqlite3.Error, ValueError, TypeError, UnicodeError):
                        continue
                    if len(sessions) >= MAX_SESSIONS:
                        raise SessionError("This project has too many native Antigravity sessions to list safely. No sessions were truncated or selections changed. Use the CLI's session picker.", "overflow")
                    sessions.append({"id": session, "title": session, "updatedAt": updated,
                                     "current": session == current})
    except OSError:
        raise SafeError("Antigravity's native conversation directory could not be listed. The selection and native histories were not changed.") from None
    sessions.sort(key=lambda item: (-item["updatedAt"], item["id"]))
    return _bounded_response(project, {
        "sessionId": current, "sessions": sessions, "source": "agy_native_sqlite"})


def resume_session(engine, project, sessionId):
    """Validate the complete native transcript before atomically selecting it."""
    if engine != "gemini":
        raise SafeError("Antigravity history only supports the selected Gemini engine.")
    project = _project(project)
    session = _session_id(sessionId)
    result = _read_snapshot(project, session)
    try:
        _save_pointer(project, session)
    except OSError:
        raise SafeError("Antigravity's native conversation could not be selected. The previous selection and all native histories were preserved.") from None
    return result


def snapshot(engine, project):
    if engine != "gemini":
        raise SafeError("Antigravity history only supports the selected Gemini engine.")
    project = _project(project)
    session = _load_pointer(project)
    if session is None:
        session = ensure_session(project)
    return _read_snapshot(project, session)
