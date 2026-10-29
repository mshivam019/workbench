#!/usr/bin/env python3
"""Install only Workbench's isolated, checksum-pinned Linux glibc Bun canary.

No PATH, shell/editor config, agent runtime, or global executable is changed.
The pinned asset IDs may disappear upstream; never silently follow a new canary.
"""
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile


def verify_revision(binary, pin):
    result = subprocess.run([str(binary), "--revision"], capture_output=True, text=True, timeout=30, env={**os.environ, "BUN_ENABLE_CRASH_REPORTING": "0"})
    revision = result.stdout.strip()
    suffix = revision.rsplit("+", 1)[-1]
    if result.returncode or revision != pin["revision"] or len(suffix) < 7 or not pin["commit"].startswith(suffix):
        raise RuntimeError(f"Pinned Bun revision mismatch: expected {pin['revision']} (source {pin['commit']}), got {revision!r}")
    return revision


def archive_matches(path, asset):
    if not path.is_file() or path.stat().st_size != asset["size"]:
        return False
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest() == asset["sha256"]


def cached_archive(home, asset):
    cache = Path(os.environ.get("WORKBENCH_TOOLCHAIN_DOWNLOAD_CACHE", home / "downloads"))
    cache.mkdir(parents=True, exist_ok=True, mode=0o700)
    os.chmod(cache, 0o700)
    archive = cache / f"{asset['sha256']}.zip"
    if archive_matches(archive, asset):
        os.chmod(archive, 0o600)
        print(f"Using verified archive: {archive}")
        return archive
    # Prefer immutable asset ID. A mutable transport fallback is still required
    # to match the captured size and SHA-256, never the latest release label.
    urls = [
        f"https://api.github.com/repos/oven-sh/bun/releases/assets/{asset['id']}",
        f"https://github.com/oven-sh/bun/releases/download/canary/{asset['name']}",
    ]
    failure = None
    for url in urls:
        temporary = None
        try:
            request = urllib.request.Request(url, headers={"Accept": "application/octet-stream", "User-Agent": "workbench-pinned-toolchain/1"})
            with tempfile.NamedTemporaryFile(prefix=".bun-download-", dir=cache, delete=False) as output:
                temporary = Path(output.name)
                with urllib.request.urlopen(request, timeout=120) as response:
                    digest = hashlib.sha256()
                    size = 0
                    while chunk := response.read(1024 * 1024):
                        size += len(chunk)
                        if size > asset["size"]:
                            raise RuntimeError("Downloaded asset exceeds pinned size; upstream asset changed")
                        digest.update(chunk)
                        output.write(chunk)
            if size != asset["size"] or digest.hexdigest() != asset["sha256"]:
                raise RuntimeError("Pinned asset size/SHA-256 mismatch; refusing a different canary")
            os.replace(temporary, archive)
            print(f"Cached verified archive: {archive}")
            return archive
        except (OSError, urllib.error.URLError, RuntimeError) as error:
            failure = error
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
    raise RuntimeError(f"Cannot retrieve pinned canary asset {asset['id']}: {failure}. Do not update the pin silently.")


def main():
    if sys.argv[1:] != ["--accept-prerelease"]:
        raise RuntimeError("Explicit prerelease approval required: --accept-prerelease")
    manifest = json.loads((Path(__file__).parent / "toolchain.json").read_text())
    pin = manifest["bunCanary"]
    arch = {"x86_64": "x64", "aarch64": "arm64", "arm64": "arm64"}.get(platform.machine())
    key = f"linux-{arch}"
    if platform.system() != "Linux" or key not in pin["assets"]:
        raise RuntimeError("Only Linux glibc x64 and Debian guest ARM64 are pinned; do not run this in native Android/Termux")
    libc, libc_version = platform.libc_ver()
    if libc != "glibc" or tuple(map(int, libc_version.split(".")[:2])) < (2, 17):
        raise RuntimeError("Pinned assets require glibc >=2.17; run inside Debian on the phone, not Android/Termux or musl")
    asset = pin["assets"][key]
    home = Path(os.environ.get("WORKBENCH_TOOLCHAIN_HOME", Path.home() / ".local/share/workbench/toolchain"))
    destination = home / "bun" / pin["commit"] / key
    binary = destination / "bun"
    expected_provenance = {"commit": pin["commit"], "releaseLabelCommit": pin["releaseLabelCommit"], "asset": asset, "revision": pin["revision"]}
    if binary.exists():
        try:
            installed_provenance = json.loads((destination / "provenance.json").read_text())
            if not all(installed_provenance.get(field) == value for field, value in expected_provenance.items()):
                raise RuntimeError("installed provenance does not match the pinned artifact")
            revision = verify_revision(binary, pin)
        except (OSError, ValueError, AttributeError, RuntimeError, subprocess.SubprocessError) as error:
            # Do not stamp trusted metadata onto an unverified existing binary.
            # Reinstall only from checksum-verified bytes; preserve the current
            # binary until the replacement has passed its revision probe.
            print(f"Repairing isolated runtime: {error}")
        else:
            print(f"Already installed: {binary} ({revision})")
            return
    destination.parent.mkdir(parents=True, exist_ok=True)
    # Persist verified bytes before extraction/version probing, so a metadata
    # mismatch never discards an otherwise good large download.
    archive = cached_archive(home, asset)
    with tempfile.TemporaryDirectory(prefix=".bun-install-", dir=destination.parent) as temporary:
        scratch = Path(temporary)
        with zipfile.ZipFile(archive) as bundle:
            members = [name for name in bundle.namelist() if name.endswith("/bun") and not name.startswith("/")]
            if len(members) != 1:
                raise RuntimeError("Expected exactly one Bun binary in pinned archive")
            with bundle.open(members[0]) as source, (scratch / "bun").open("wb") as output:
                shutil.copyfileobj(source, output)
        os.chmod(scratch / "bun", 0o755)
        revision = verify_revision(scratch / "bun", pin)
        destination.mkdir(exist_ok=True)
        os.replace(scratch / "bun", binary)
        (scratch / "provenance.json").write_text(json.dumps(expected_provenance, indent=2) + "\n")
        os.replace(scratch / "provenance.json", destination / "provenance.json")
        print(f"Installed isolated checks runtime: {binary} ({revision})")
        print("Workbench's shared launcher selects it; your global and agent Bun remain unchanged.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        print(f"workbench-canary: {error}", file=sys.stderr)
        sys.exit(1)
