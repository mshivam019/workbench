"""Official Google consumer CLI adapter (agy), not an OMP OAuth bridge.

Protocol and enumeration: https://antigravity.google/docs/cli/headless.md
Authentication: https://antigravity.google/docs/install?tab=cli
No API-key conversion, credential imports, permission bypass or model inference.
"""
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


class SafeError(Exception):
    pass


def executable(env):
    path = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + str(Path.home() / ".local/bin")
    binary = shutil.which("agy", path=path)
    if not binary:
        raise SafeError("Install Antigravity in Tools, then sign in with your Google account. Antigravity Chat uses the official agy CLI; OMP authentication and Gemini API billing are separate.")
    return binary


def thinking_metadata(binary, model, project, env):
    """agy's built-in /effort command reports capabilities with zero model turns."""
    unknown = {"thinkingLevels": [], "defaultThinkingLevel": None}
    try:
        process = subprocess.run([binary, "--model", model, "-p", "/effort", "--output-format", "json"],
                                 stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                 text=True, cwd=project, env=dict(env, NO_COLOR="1"), timeout=45)
        if process.returncode:
            return unknown
        result = json.loads(process.stdout)
        command = result.get("command", {})
        data = command.get("data", {})
        if result.get("status") != "SUCCESS" or result.get("num_turns") != 0 or command.get("name") != "effort":
            return unknown
        if data.get("adjustable") is not True:
            return unknown
        levels = data.get("available")
        if not isinstance(levels, list) or not all(isinstance(level, str) and level in ("low", "medium", "high", "xhigh", "max") for level in levels):
            return unknown
        levels = list(dict.fromkeys(levels))
        current = data.get("current")
        return {"thinkingLevels": levels, "defaultThinkingLevel": current if current in levels else None}
    except (OSError, ValueError, TypeError, AttributeError, subprocess.TimeoutExpired):
        # A CLI without this metadata command remains usable at its own default.
        return unknown


def catalog(request, env):
    project = str(Path(request.get("project") or Path.home()).resolve(strict=True))
    binary = executable(env)
    process = subprocess.run([binary, "models"], stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
                             cwd=project, env=dict(env, NO_COLOR="1"), timeout=45)
    diagnostic = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", process.stderr + "\n" + process.stdout)
    if process.returncode != 0:
        if ("Please sign in to view available models. Launch CLI without arguments to sign in." in diagnostic.splitlines()
                or re.search(r"(?im)^\s*(?:error:\s*)?(?:authentication required|sign[- ]in required)(?:[.!:\s]|$)", diagnostic)):
            return {"ok": True, "engine": "gemini", "available": True, "setupRequired": "sign_in",
                    "setupTool": "google-ai", "authState": "login_required", "providers": [],
                    "defaultModel": "", "source": "agy_models",
                    "detail": "Antigravity sign-in required. Open Antigravity in Tools and sign in with your Google account, then refresh Models."}
        raise SafeError("Antigravity could not list its models. Inspect agy in its private Tools terminal for the actual error; no model request was sent.")
    models = []
    for line in process.stdout.splitlines():
        line = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", line)
        # Actual agy models output is slug<TAB>display name, without a header.
        # Reject a changed format instead of accepting arbitrary aligned prose.
        if not line.strip():
            continue
        match = re.fullmatch(r"([A-Za-z0-9][A-Za-z0-9._:/-]*)\t+(\S.*?)\s*", line)
        if not match:
            raise SafeError("Antigravity's model listing format changed. Inspect 'agy models' in Tools; Workbench did not guess model IDs.")
        if not any(item["id"] == match[1] for item in models):
            # Effort levels need one CLI start per model, so they load only after a model is selected.
            models.append({"id": match[1], "name": match[2], "available": True, "thinkingDeferred": True})
    if not models:
        raise SafeError("Antigravity did not return the documented 'agy models' slug/name listing. Inspect 'agy models' in its terminal; Workbench did not guess model IDs.")
    return {"ok": True, "engine": "gemini", "providers": [{"id": "agy", "name": "Antigravity", "models": models,
            "available": True, "authState": "unverified"}], "defaultModel": "", "source": "agy_models",
            "detail": "Exact model slugs from Antigravity. Catalog visibility does not prove account entitlement. Thinking uses the CLI default unless agy reports a model's supported effort levels. Gemini API-key billing is separate."}


from agy_worker import Session


def run(project, model, message, emit, thinking_level=""):
    """One-shot entrypoint; resident Chat keeps Session open across turns."""
    with Session(project, model, thinking_level) as session:
        return session.turn({"message": message, "attachments": []}, emit)
