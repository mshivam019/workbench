"""Discover models from the phone's actual OpenCode v2 plugin/config state."""
from pathlib import Path
import shutil
import urllib.error

import opencode_runtime


class CatalogError(Exception):
    pass


def thinking_metadata(model, default=None):
    variants = model.get("variants")
    levels = list(dict.fromkeys(variant["id"] for variant in variants
                               if isinstance(variant, dict) and isinstance(variant.get("id"), str)
                               and variant["id"] and "#" not in variant["id"]
                               and not any(ord(character) < 32 for character in variant["id"]))) if isinstance(variants, list) else []
    return {"thinkingLevels": levels, "defaultThinkingLevel": default if default in levels else None}


def catalog(request, env):
    env = opencode_runtime.environment(env)
    executable = shutil.which("opencode", path=env["PATH"])
    if not executable:
        raise CatalogError("Install OpenCode in Tools before choosing its models.")
    project = str(Path(request.get("project") or Path.home()).resolve(strict=True))
    if not Path(project).is_dir():
        raise CatalogError("The OpenCode catalog project is not a directory.")
    try:
        with opencode_runtime.server(executable, env, project=project) as (url, child_env, filename):
            def get(route):
                response = opencode_runtime.api(url, child_env, route, project)
                if not isinstance(response, dict) or "data" not in response:
                    raise CatalogError("OpenCode returned an unsupported catalog response.")
                return response["data"]

            native_providers = get("/api/provider")
            native_models = get("/api/model")
            default_response = opencode_runtime.api(url, child_env, "/api/model/default", project)
            default = default_response.get("data") if isinstance(default_response, dict) else None
            if not isinstance(native_providers, list) or not isinstance(native_models, list):
                raise CatalogError("OpenCode returned an unsupported provider/model catalog.")
            providers = {}
            for provider in native_providers:
                if not isinstance(provider, dict) or not all(isinstance(provider.get(key), str) and provider[key] for key in ("id", "name")):
                    raise CatalogError("OpenCode returned an unsupported provider entry.")
                providers[provider["id"]] = {"id": provider["id"], "name": provider["name"],
                                             "available": False, "authState": "unconfigured_or_disabled",
                                             "models": []}
            for model in native_models:
                if (not isinstance(model, dict) or not all(isinstance(model.get(key), str) and model[key] for key in ("id", "providerID", "name"))
                        or type(model.get("enabled")) is not bool):
                    raise CatalogError("OpenCode returned an unsupported model entry.")
                provider = providers.get(model["providerID"])
                if provider is None:
                    raise CatalogError("OpenCode returned a model without its native provider.")
                enabled = model["enabled"]
                active = isinstance(default, dict) and default.get("providerID") == model["providerID"] and default.get("id") == model["id"]
                provider["models"].append({"id": model["id"], "name": model["name"], "available": enabled,
                                           **thinking_metadata(model, default.get("variant") if active else None)})
                if enabled:
                    provider["available"] = True
                    provider["authState"] = "configured_or_keyless_unverified"
            default_model = ""
            if isinstance(default, dict) and isinstance(default.get("providerID"), str) and isinstance(default.get("id"), str):
                default_model = default["providerID"] + "/" + default["id"]
            return {"ok": True, "engine": "opencode", "providers": list(providers.values()),
                    "defaultModel": default_model, "source": "opencode_v2_api",
                    "detail": "OpenCode's own providers/models, including Zen, custom configuration and plugin models. Availability is OpenCode's enabled flag, not proof of live access or subscription entitlement."}
    except opencode_runtime.SafeError as error:
        raise CatalogError(str(error)) from None
    except (OSError, ValueError, KeyError, TypeError, urllib.error.URLError):
        raise CatalogError("OpenCode could not return its native catalog. Inspect its private startup log in Tools; no OMP models were substituted.") from None
