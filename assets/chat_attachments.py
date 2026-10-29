"""Validate private imported files once before handing them to native agents."""
import base64
import os
from pathlib import Path
import re
import stat
from providers import ProviderError

ROOT = Path.home() / ".local/share/workbench/attachments"
MAX_FILES = 8
MAX_FILE = 20 * 1024 * 1024
MAX_TOTAL = 40 * 1024 * 1024
IMAGE_MIMES = {"image/png", "image/jpeg", "image/gif", "image/webp"}
TEXT_MIMES = {"application/json", "application/xml", "application/javascript", "application/x-sh", "application/sql", "application/yaml", "application/toml", "application/x-python"}
TEXT_SUFFIXES = {".txt", ".md", ".py", ".java", ".kt", ".js", ".jsx", ".ts", ".tsx", ".json", ".yaml", ".yml", ".toml", ".xml", ".html", ".css", ".sh", ".sql", ".csv", ".log", ".c", ".h", ".cpp", ".rs", ".go", ".rb", ".svg"}


def validate(attachments):
    if attachments is None:
        return []
    if not isinstance(attachments, list) or len(attachments) > MAX_FILES:
        raise ProviderError("Attach at most eight private imported files.")
    result, total = [], 0
    root = ROOT.resolve()
    for item in attachments:
        if not isinstance(item, dict):
            raise ProviderError("Invalid attachment metadata.")
        path, name, mime, size = (item.get(key) for key in ("path", "name", "mime", "size"))
        if not isinstance(path, str) or not isinstance(name, str) or not isinstance(mime, str) or type(size) is not int:
            raise ProviderError("Invalid attachment metadata.")
        if not name or len(name) > 255 or any(ord(c) < 32 for c in name) or "/" in name or "\\" in name or not re.fullmatch(r"[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+", mime):
            raise ProviderError("Invalid attachment name or media type.")
        candidate = Path(path)
        if not candidate.is_absolute() or candidate.parent != ROOT or candidate.is_symlink():
            raise ProviderError("Attachments must be private imported files, not links or URIs.")
        try:
            resolved = candidate.resolve(strict=True)
            info = candidate.stat(follow_symlinks=False)
        except OSError:
            raise ProviderError("An imported attachment is no longer available.") from None
        if resolved.parent != root or not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
            raise ProviderError("Attachments must be regular private imported files.")
        if size != info.st_size or not 0 <= size <= MAX_FILE:
            raise ProviderError("An attachment changed size or exceeds the 20 MiB file limit.")
        total += size
        if total > MAX_TOTAL:
            raise ProviderError("Attachments exceed the 40 MiB turn limit.")
        result.append({"path": str(resolved), "name": name, "mime": mime.lower(), "size": size})
    return result


def is_text(item):
    return item["mime"].startswith("text/") or item["mime"] in TEXT_MIMES or Path(item["name"]).suffix.lower() in TEXT_SUFFIXES


def text_context(attachments):
    paths = []
    for item in attachments:
        if item["mime"] in IMAGE_MIMES:
            continue
        if not is_text(item):
            raise ProviderError("This attachment type is not supported by native Chat. Attach text/code or PNG, JPEG, GIF, WebP images.")
        # JSON quoting prevents imported names from injecting the path-list syntax.
        import json
        paths.append(json.dumps({"name": item["name"], "path": item["path"]}, ensure_ascii=False))
    return "\n\nAttached private text files (read these exact local paths):\n" + "\n".join(paths) if paths else ""


def image_blocks(attachments):
    blocks = []
    for item in attachments:
        if item["mime"] not in IMAGE_MIMES:
            continue
        descriptor = os.open(item["path"], os.O_RDONLY | os.O_NOFOLLOW)
        with os.fdopen(descriptor, "rb") as source:
            info = os.fstat(source.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size != item["size"]:
                raise ProviderError("An imported image changed before it could be sent.")
            data = source.read(MAX_FILE + 1)
        if len(data) != item["size"]:
            raise ProviderError("An imported image changed before it could be sent.")
        blocks.append({"type": "image", "data": base64.b64encode(data).decode("ascii"), "mimeType": item["mime"]})
    return blocks
