#!/usr/bin/env python3
"""Read each installed tool's own model catalog without sending model prompts.

The selected occ token is process-local; account stores and custom models remain.
"""
import base64
import importlib
import json
import os
from pathlib import Path
import shutil
import signal
import subprocess
import sys


class ProviderError(Exception):
    pass

ENGINES = {"omp": ("omp", "omp", None), "opencode": ("opencode", "opencode", "opencode_provider"),
           "codex": ("codex", "codex", "codex_runtime"), "claude": ("claude", "claude", "claude_runtime"),
           "gemini": ("agy", "google-ai", "gemini_provider")}


def engine_environment():
    env = dict(os.environ)
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(
        str(Path.home() / suffix) for suffix in (".local/bin", ".bun/bin", ".opencode/bin", ".npm-global/bin", "bin"))
    return env


def engines():
    path = engine_environment()["PATH"]
    return {"ok": True, "engines": [engine for engine, (command, _, _) in ENGINES.items()
                                    if shutil.which(command, path=path)]}


def models(request):
    engine = request.get("engine", "omp")
    if engine not in ENGINES:
        raise ProviderError("Choose OMP, OpenCode, Codex, Claude Code or Antigravity.")
    command, setup, module_name = ENGINES[engine]
    env = engine_environment()
    if not shutil.which(command, path=env["PATH"]):
        return {"ok": True, "engine": engine, "available": False, "setupTool": setup, "setupRequired": "install",
                "providers": [], "defaultModel": "", "detail": "Install this tool in Tools, then complete its own sign-in. No model IDs were guessed."}
    if engine == "omp":
        result = omp_models(request)
    else:
        module = importlib.import_module(module_name)
        try:
            result = module.catalog(request, env)
        except Exception as error:
            safe_types = tuple(value for value in (getattr(module, "SafeError", None), getattr(module, "CatalogError", None)) if isinstance(value, type))
            if isinstance(error, safe_types):
                raise ProviderError(str(error)) from None
            raise
    return finish(engine, result)


def finish(engine, result):
    """Normalize a native catalog; shared by fresh loads and resident chat sessions."""
    setup = ENGINES[engine][1]
    for provider in result["providers"]:
        for model in provider["models"]:
            # Raw IDs stay verbatim; this is the selected tool's adapter
            # namespace plus its exact native model ID, not an OMP remapping.
            model.setdefault("selectionId", provider["id"] + "/" + model["id"])
            model.setdefault("thinkingLevels", [])
            model.setdefault("defaultThinkingLevel", None)
    result.setdefault("available", True)
    result.setdefault("setupTool", setup)
    result["engine"] = engine
    return result


def omp_environment(source=None):
    env = dict(os.environ if source is None else source)
    token_file = Path.home() / ".config/claude/oauth-token-cc"
    if token_file.is_file():
        token = token_file.read_text().strip()
        if token:
            for name in ("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL"):
                env.pop(name, None)
            env["ANTHROPIC_OAUTH_TOKEN"] = token
    return env


def selected_occ(env):
    token_file = Path.home() / ".config/claude/oauth-token-cc"
    return token_file.is_file() and bool(env.get("ANTHROPIC_OAUTH_TOKEN"))


def omp_auth_arguments(env):
    # Supported provider override: no models/baseUrl replacement and no auth-store
    # mutation. Unlike env alone, this cannot silently select a different stored
    # Anthropic OAuth account ahead of the user's selected occ account.
    if selected_occ(env):
        extension = Path(__file__).with_name("occ-provider.mjs")
        if not extension.is_file():
            raise ProviderError("The selected Claude account bridge is missing. Update Workbench before using OMP.")
        return ["--extension", str(extension)]
    return []


def rpc_frames(text):
    chunks = None
    for line in text.splitlines():
        frame = json.loads(line)
        if frame.get("type") == "rpc_chunk":
            if frame.get("index") == 0 and chunks is None:
                chunks = {"id": frame["chunkId"], "count": frame["count"], "size": frame["byteLength"], "parts": []}
                if not 0 < chunks["size"] <= 67108864:
                    raise ProviderError("OMP catalog exceeded the supported response size.")
            if chunks is None or frame["chunkId"] != chunks["id"] or frame["index"] != len(chunks["parts"]) or frame["count"] != chunks["count"] or frame["byteLength"] != chunks["size"]:
                raise ProviderError("OMP returned an incomplete catalog response.")
            chunks["parts"].append(base64.b64decode(frame["data"], validate=True))
            if len(chunks["parts"]) == chunks["count"]:
                payload = b"".join(chunks["parts"])
                if len(payload) != chunks["size"]:
                    raise ProviderError("OMP returned an incomplete catalog response.")
                yield json.loads(payload)
                chunks = None
        elif chunks is not None:
            raise ProviderError("OMP interrupted its catalog response.")
        else:
            yield frame
    if chunks is not None:
        raise ProviderError("OMP returned an incomplete catalog response.")


def omp_thinking(model, current=None):
    """Use OMP's published per-model effort ladder, never a name-based guess."""
    thinking = model.get("thinking")
    levels = thinking.get("efforts") if isinstance(thinking, dict) else None
    if model.get("reasoning") is not True or not isinstance(levels, list) or not levels:
        return {"thinkingLevels": [], "defaultThinkingLevel": None}
    if not all(isinstance(level, str) and level in ("minimal", "low", "medium", "high", "xhigh", "max") for level in levels):
        return {"thinkingLevels": [], "defaultThinkingLevel": None}
    levels = list(dict.fromkeys(["off", *levels]))
    default = current if current in levels else thinking.get("defaultLevel")
    return {"thinkingLevels": levels, "defaultThinkingLevel": default if default in levels else None}


def validate_thinking(model, level):
    if not isinstance(level, str) or (level and level not in model.get("thinkingLevels", [])):
        raise ProviderError("The selected thinking level is not supported by this tool/model's current native catalog. Refresh Models or choose CLI default; no prompt was sent.")


def omp_models(request):
    env = omp_environment()
    env["PATH"] = env.get("PATH", "/usr/local/bin:/usr/bin:/bin") + ":" + ":".join(str(Path.home() / suffix) for suffix in (".local/bin", ".bun/bin"))
    executable = shutil.which("omp", path=env["PATH"])
    if not executable:
        raise ProviderError("Install OMP in Tools before choosing a provider/model.")
    project = str(Path(request.get("project") or Path.home()).resolve(strict=True))
    if not Path(project).is_dir():
        raise ProviderError("The model catalog project is not a directory.")
    command = [executable, "--mode", "rpc", "--no-ui", "--no-title", "--no-pty", "--no-session", "--cwd", project, *omp_auth_arguments(env)]
    # OMP drains accepted requests after stdin EOF. No prompt is ever queued.
    commands = [{"id": "protocol", "type": "negotiate_protocol", "protocolVersion": 2},
                {"id": "models", "type": "get_available_models"},
                {"id": "state", "type": "get_state"}]
    process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, text=True, cwd=project, env=env, start_new_session=True)
    try:
        out, _ = process.communicate("".join(json.dumps(item) + "\n" for item in commands), timeout=90)
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGKILL)
        process.communicate()
        raise ProviderError("OMP model discovery timed out. Existing models and accounts were preserved.") from None
    responses = {frame.get("id"): frame for frame in rpc_frames(out) if frame.get("type") == "response"}
    response = responses.get("models", {})
    if process.returncode != 0 or not response.get("success"):
        raise ProviderError("OMP could not return its selectable model catalog. Check OMP configuration in Tools; no fallback model IDs were invented.")
    state = responses.get("state", {})
    return omp_catalog(response.get("data", {}), state.get("data", {}) if state.get("success") else {}, env)


def omp_catalog(models_data, state_data, env):
    """Build the catalog from OMP's get_available_models and get_state results."""
    catalog = models_data.get("models")
    if not isinstance(catalog, list):
        raise ProviderError("OMP returned an unsupported model catalog format.")
    current = state_data.get("model")
    providers = {}
    for model in catalog:
        if not isinstance(model, dict) or not all(isinstance(model.get(key), str) and model[key] for key in ("provider", "id", "name")):
            raise ProviderError("OMP returned an unsupported model entry.")
        provider = model["provider"]
        row = providers.setdefault(provider, {"id": provider, "name": provider, "available": True,
                                              "authState": "configured_or_keyless_unverified", "models": []})
        if not any(item["id"] == model["id"] for item in row["models"]):
            active = isinstance(current, dict) and current.get("provider") == provider and current.get("id") == model["id"]
            row["models"].append({"id": model["id"], "name": model["name"], "available": True,
                                  **omp_thinking(model, state_data.get("thinkingLevel") if active else None)})
        if provider == "anthropic" and selected_occ(env):
            row["credentialSource"] = "selected_occ_environment"
    default = ""
    if isinstance(current, dict) and current.get("provider") in providers and any(item["id"] == current.get("id") for item in providers[current["provider"]]["models"]):
        default = current["provider"] + "/" + current["id"]
    return {"ok": True, "engine": "omp", "providers": list(providers.values()), "defaultModel": default,
            "source": "omp_rpc_get_available_models", "detail": "OMP-selectable models only, including configured custom/extension models. Configured authentication is not proof of live access or subscription entitlement."}

def catalogs(request):
    """Read several CLIs' catalogs at once; each CLI's own startup dominates, so run them in parallel."""
    from concurrent.futures import ThreadPoolExecutor
    wanted = request.get("engines")
    if not isinstance(wanted, list) or not wanted or not all(engine in ENGINES for engine in wanted):
        raise ProviderError("Choose installed CLIs to load.")

    def one(engine):
        try:
            return engine, models({"engine": engine, "project": request.get("project")})
        except (ProviderError, OSError, ValueError, KeyError, TypeError, ImportError, subprocess.TimeoutExpired) as error:
            return engine, {"ok": False, "engine": engine, "error": str(error) if isinstance(error, ProviderError) else "Could not read this CLI's catalog or account configuration."}

    with ThreadPoolExecutor(max_workers=len(wanted)) as pool:
        return {"ok": True, "catalogs": dict(pool.map(one, list(dict.fromkeys(wanted))))}

def effort(request):
    """Reasoning levels for one selected model, for CLIs whose catalog defers them."""
    engine, selection = request.get("engine"), request.get("model")
    if engine != "gemini" or not isinstance(selection, str) or not selection.startswith("agy/"):
        raise ProviderError("This CLI reports reasoning levels in its catalog.")
    module = importlib.import_module("gemini_provider")
    env = engine_environment()
    project = str(Path(request.get("project") or Path.home()).resolve(strict=True))
    levels = module.thinking_metadata(module.executable(env), selection[len("agy/"):], project, env)
    return {"ok": True, "engine": engine, "model": selection, **levels}


def main():
    request = None
    try:
        request = json.load(sys.stdin)
        if not isinstance(request, dict) or request.get("op") not in ("catalogs", "engines", "effort"):
            raise ProviderError("Expected a catalogs, engines or effort operation.")
        result = engines() if request["op"] == "engines" else effort(request) if request["op"] == "effort" else catalogs(request)
    except (ProviderError, OSError, ValueError, KeyError, TypeError, ImportError, subprocess.TimeoutExpired):
        # Only curated errors are returned: upstream output can contain credentials.
        error = sys.exc_info()[1]
        result = {"ok": False, "engine": request.get("engine", "omp") if isinstance(request, dict) else "", "error": str(error) if isinstance(error, ProviderError) else "Could not read the selected tool's catalog or account configuration."}
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
