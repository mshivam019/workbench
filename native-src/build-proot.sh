#!/usr/bin/env bash
# Workbench rebuild recipe (Apache-2.0); upstream PRoot/talloc retain their licenses.
# See proot-PROVENANCE.txt. This command never downloads or stages APK inputs.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MATERIALS="${WORKBENCH_NATIVE_SOURCES:-$ROOT/.local/release/third-party-sources}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
NDKBIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
WORK="${WORKBENCH_NATIVE_WORK:-$ROOT/.local/native/proot}"
TALLOC_OVERRIDE="${WORKBENCH_TALLOC_SOURCE:-}"
PR_REV=d50675bf59d81ca6429dc93077bc82f9313c6521
TALLOC_REV=2f8dfde1210395175e726455bdb63a7b97245a72
PR_ARCHIVE="$MATERIALS/pr-$PR_REV-native-source.tar.gz"
TALLOC_ARCHIVE="$MATERIALS/samba-talloc-pinned-source.tar.gz"

for tool in bash make python3 readelf file curl tar sha256sum tee ld; do
    command -v "$tool" >/dev/null || { printf 'Required host tool missing: %s\n' "$tool" >&2; exit 1; }
done
for tool in aarch64-linux-android28-clang llvm-ar llvm-ranlib llvm-strip llvm-objcopy llvm-objdump; do
    [[ -x "$NDKBIN/$tool" ]] || { printf 'Missing pinned NDK tool: %s/%s\n' "$NDKBIN" "$tool" >&2; exit 1; }
done
python3 - "$NDK/source.properties" <<'PY'
import pathlib, sys
properties = dict(line.split('=', 1) for line in pathlib.Path(sys.argv[1]).read_text().splitlines() if '=' in line)
if properties.get('Pkg.Revision ', '').strip() != '28.2.13676358':
    raise SystemExit('This recipe requires Android NDK 28.2.13676358 (r28c).')
PY
NDK="$(cd "$NDK" && pwd)"
NDKBIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
MATERIALS="$(cd "$MATERIALS" && pwd)"
PR_ARCHIVE="$MATERIALS/pr-$PR_REV-native-source.tar.gz"
TALLOC_ARCHIVE="$MATERIALS/samba-talloc-pinned-source.tar.gz"
# Reject different inputs before creating or modifying the build workspace.
printf '%s  %s\n' \
    128ef20812a50269bb097ef3c8df309aa8ce9c4147ab8d920fe9922bc2852b98 "$PR_ARCHIVE" \
    325af1721d51b0b0d3e9555869454c223157ab8c796630032ba22e5a517ca02f "$TALLOC_ARCHIVE" \
    3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986 "$ROOT/assets/licenses/GPL-3.0.txt" \
    | sha256sum --check --strict
if [[ -n "$TALLOC_OVERRIDE" ]]; then
    TALLOC_OVERRIDE="$(cd "$TALLOC_OVERRIDE" && pwd)"
    for input in talloc.c talloc.h LICENSE; do
        [[ -f "$TALLOC_OVERRIDE/$input" ]] || { printf 'Missing replacement talloc input: %s/%s\n' "$TALLOC_OVERRIDE" "$input" >&2; exit 1; }
    done
fi

mkdir -p "$WORK"
WORK="$(cd "$WORK" && pwd)"
# Each invocation owns a fresh directory; no checkout, previous build, or phone data is removed.
RUN="$(mktemp -d "$WORK/run.XXXXXXXX")"
tar --extract --gzip --file="$PR_ARCHIVE" --directory="$RUN" --no-same-owner
tar --extract --gzip --file="$TALLOC_ARCHIVE" --directory="$RUN" --no-same-owner
SOURCE="$RUN/pr-$PR_REV"
TALLOC="$RUN/samba-talloc-$TALLOC_REV/lib/talloc"
# Recipient-modified talloc inputs are explicit, copied into this fresh run, and hashed below.
# The original archives are still verified and never modified.
if [[ -n "$TALLOC_OVERRIDE" ]]; then
    cp "$TALLOC_OVERRIDE/talloc.c" "$TALLOC_OVERRIDE/talloc.h" "$TALLOC_OVERRIDE/LICENSE" "$TALLOC/"
fi
mkdir -p "$SOURCE/vendor/samba/lib/talloc"
cp "$TALLOC/talloc.c" "$TALLOC/talloc.h" "$TALLOC/LICENSE" "$SOURCE/vendor/samba/lib/talloc/"
# Keep the archive's PRoot compatibility header. Patch only compiler flags in this fresh copy.
# Map source, scratch, repository and toolchain paths out of __FILE__ and debug metadata.
python3 - "$SOURCE" "$RUN" "$ROOT" "$NDK" <<'PY'
import pathlib
import shlex
import sys

source, run, root, ndk = map(pathlib.Path, sys.argv[1:])
mapping = ((root, '/workbench'), (run, '/workbench/build'),
           (source, '/workbench/proot'), (ndk, '/android-ndk/r28c'))
flags = [f'-f{kind}-prefix-map={path}={replacement}'
         for path, replacement in mapping for kind in ('file', 'debug')]
script = source / 'scripts/build.sh'
text = script.read_text()
script.with_name('build.sh.upstream').write_text(text)
replacements = {
    '        -O2 -Wall \\\n': '        -O2 -Wall ' + shlex.join(flags) + ' \\\n',
    '    local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include"\n':
        '    local cflags="--sysroot=${sysroot} -I${sysroot}/usr/include"\n'
        + '    cflags+=' + shlex.quote(' ' + ' '.join(flags)) + '\n',
}
for before, after in replacements.items():
    if text.count(before) != 1:
        raise SystemExit('Pinned upstream compiler-flags anchor changed; review prefix-map patch.')
    text = text.replace(before, after)
script.write_text(text)
PY
# A clean environment prevents inherited MAKEFLAGS/CFLAGS/NDK_PATH from changing the recipe.
# V=1 captures compiler and linker commands in addition to the pinned upstream script.
env -i HOME="$HOME" PATH="$PATH" LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=0 ZERO_AR_DATE=1 MAKEFLAGS=V=1 \
    bash "$SOURCE/scripts/build.sh" --arch=arm64 --ndk-path="$NDK" --verbose \
    2>&1 | tee "$RUN/build.log"

mkdir -p "$RUN/out/licenses"
cp "$SOURCE/build/out/arm64/proot" "$RUN/out/proot.so"
cp "$SOURCE/build/out/arm64/loader" "$RUN/out/loader.so"
chmod 755 "$RUN/out/proot.so" "$RUN/out/loader.so"
cp "$SOURCE/src/proot/COPYING" "$RUN/out/licenses/proot-GPL-2.0.txt"
cp "$TALLOC/LICENSE" "$RUN/out/licenses/talloc-LGPL-3.0.txt"
cp "$ROOT/assets/licenses/GPL-3.0.txt" "$RUN/out/licenses/GPL-3.0.txt"
# Fail closed on Android packaging invariants before exposing a successful output set.
# This is a structural ELF check, not a substitute for the parent's device/runtime validation.
python3 - "$ROOT" "$RUN" "$SOURCE" "$NDK" "$PR_ARCHIVE" "$TALLOC_ARCHIVE" "$TALLOC" "$TALLOC_OVERRIDE" <<'PY'
import hashlib
import json
import pathlib
import struct
import subprocess
import sys

root, run, source, ndk, pr_archive, talloc_archive, talloc = map(pathlib.Path, sys.argv[1:8])
talloc_override = sys.argv[8] or None

def digest(path):
    hasher = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            hasher.update(block)
    return hasher.hexdigest()

def inspect_elf(path):
    data = path.read_bytes()
    for prefix in (str(root).encode(), str(run).encode(), str(source).encode(),
                   str(ndk).encode(), b'/home/', b'/Users/'):
        if prefix in data:
            raise SystemExit(f'{path}: embedded host path prefix: {prefix.decode()}')
    if data[:6] != b'\x7fELF\x02\x01' or struct.unpack_from('<H', data, 18)[0] != 183:
        raise SystemExit(f'{path}: expected little-endian ELF64 AArch64')
    if struct.unpack_from('<H', data, 16)[0] not in (2, 3):
        raise SystemExit(f'{path}: expected executable ELF')
    phoff = struct.unpack_from('<Q', data, 32)[0]
    phsize, phnum = struct.unpack_from('<HH', data, 54)
    loads, tls = [], []
    for index in range(phnum):
        fields = struct.unpack_from('<IIQQQQQQ', data, phoff + index * phsize)
        kind, flags, offset, address, _, filesz, memsz, align = fields
        if kind == 3:
            raise SystemExit(f'{path}: static executable must not have PT_INTERP')
        if kind == 2:
            for pos in range(offset, offset + filesz, 16):
                tag, _ = struct.unpack_from('<qQ', data, pos)
                if tag == 0:
                    break
                if tag == 1:
                    raise SystemExit(f'{path}: unexpected DT_NEEDED dependency')
        if kind == 1:
            if align < 16384 or (address - offset) % 16384:
                raise SystemExit(f'{path}: PT_LOAD is not 16 KiB aligned')
            loads.append({'offset': offset, 'vaddr': address, 'filesz': filesz,
                          'memsz': memsz, 'flags': flags, 'align': align})
        if kind == 7:
            if align < 64:
                raise SystemExit(f'{path}: TLS alignment is below Bionic requirement (64)')
            tls.append({'offset': offset, 'vaddr': address, 'align': align})
    if not loads:
        raise SystemExit(f'{path}: expected executable load segments')
    return {'sha256': digest(path), 'size': len(data), 'load_segments': loads, 'tls_segments': tls}

outputs = {name: inspect_elf(run / 'out' / name)
           for name in ('proot.so', 'loader.so')}
ndkbin = ndk / 'toolchains/llvm/prebuilt/linux-x86_64/bin'
tools = ('clang', 'ld.lld', 'llvm-ar', 'llvm-ranlib', 'llvm-strip', 'llvm-objcopy', 'llvm-objdump')
sysroot = str(source / 'build/sysroot/arm64')
talloc_src = str(source / 'vendor/samba/lib/talloc')
talloc_stub = str(source / 'src/proot/lib/talloc')
prefix_mapping = ((root, '/workbench'), (run, '/workbench/build'),
                  (source, '/workbench/proot'), (ndk, '/android-ndk/r28c'))
prefix_flags = [f'-f{kind}-prefix-map={path}={replacement}'
                for path, replacement in prefix_mapping for kind in ('file', 'debug')]
manifest = {
    'recipe': 'native-src/build-proot.sh',
    'recipe_sha256': digest(root / 'native-src/build-proot.sh'),
    'provenance_sha256': digest(root / 'native-src/proot-PROVENANCE.txt'),
    'pr_revision': 'd50675bf59d81ca6429dc93077bc82f9313c6521',
    'talloc_revision': '2f8dfde1210395175e726455bdb63a7b97245a72',
    'input_archives': {path.name: digest(path) for path in (pr_archive, talloc_archive)},
    'upstream_build_script_sha256': digest(source / 'scripts/build.sh.upstream'),
    'effective_build_script_sha256': digest(source / 'scripts/build.sh'),
    'path_prefix_mapping': {str(path): replacement for path, replacement in prefix_mapping},
    'source_patches': ['Upstream build.sh: deterministic file/debug prefix maps']
                      + (['Explicit recipient talloc source replacement'] if talloc_override else []),
    'talloc_source_override': talloc_override,
    'talloc_source_sha256': {name: digest(talloc / name) for name in ('talloc.c', 'talloc.h', 'LICENSE')},
    'ndk_revision': '28.2.13676358',
    'ndk_source_properties': (ndk / 'source.properties').read_text(),
    'compiler_version': subprocess.check_output([str(ndkbin / 'clang'), '--version'], text=True),
    'tool_sha256': {name: digest(ndkbin / name) for name in tools},
    'host_tools': {name: subprocess.check_output([name, '--version'], text=True).splitlines()[0]
                   for name in ('bash', 'make', 'ld', 'readelf', 'tar')},
    'python_version': sys.version,
    'environment': {'LC_ALL': 'C', 'TZ': 'UTC', 'SOURCE_DATE_EPOCH': '0', 'ZERO_AR_DATE': '1', 'V': '1', 'MAKEFLAGS': 'V=1'},
    'command': ['bash', str(source / 'scripts/build.sh'), '--arch=arm64', f'--ndk-path={ndk}', '--verbose'],
    'target': 'aarch64-linux-android28',
    'flags': {
        'talloc': [f'--sysroot={sysroot}', f'-I{talloc_stub}', f'-I{talloc_src}', f'-I{sysroot}/usr/include',
                   '-DNO_CONFIG_H=1', '-D__STDC_WANT_LIB_EXT1__=1', '-O2', '-Wall'] + prefix_flags,
        'proot_cppflags': ['-D_FILE_OFFSET_BITS=64', '-D_GNU_SOURCE', '-I.', '-I./'],
        'proot_cflags': ['-Wall', '-Wextra', '-O2', f'--sysroot={sysroot}', f'-I{sysroot}/usr/include'] + prefix_flags,
        'proot_ldflags': [f'--sysroot={sysroot}', f'-L{sysroot}/usr/lib', '-ltalloc', '-static',
                          '-Wl,-z,noexecstack,-z,max-page-size=16384'],
        'loader_additional_cflags': ['-fPIC', '-ffreestanding'],
        'loader_ldflags': ['-static', '-nostdlib', '-Wl,--build-id=none,-Ttext=0x2000000000,--rosegment,-z,noexecstack,-z,max-page-size=16384'],
        'note': 'build.log records expanded commands, including architecture-derived loader flags/address and feature probes.',
    },
    'post_link': 'Upstream fix_tls_alignment raises PT_TLS p_align to 64 if needed; tls-align.c also requests aligned TLS.',
    'talloc_static_archive_sha256': digest(source / 'build/sysroot/arm64/usr/lib/libtalloc.a'),
    'build_log': str(run / 'build.log'),
    'build_log_sha256': digest(run / 'build.log'),
    'source_workspace': str(source),
    'output_directory': str(run / 'out'),
    'outputs': outputs,
    'licenses': {'proot': 'GPL-2.0-or-later', 'talloc': 'LGPL-3.0-or-later',
                 'statically_combined_proot': 'GPL-3.0-or-later'},
    'status': 'Built from retained inputs; structural ELF checks passed. Device behavior and byte reproducibility are not attested.',
}
(run / 'out/manifest.json').write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n')
PY
# Only build-owned artifacts are updated. The APK's native/arm64-v8a binaries stay untouched.
mkdir -p "$WORK/out"
cp "$RUN/out/proot.so" "$RUN/out/loader.so" "$RUN/out/manifest.json" "$WORK/out/"
cp -R "$RUN/out/licenses" "$WORK/out/"
printf '\nTraceable build: %s\nPRoot: %s/out/proot.so\nLoader: %s/out/loader.so\nManifest: %s/out/manifest.json\n' "$RUN" "$WORK" "$WORK" "$WORK"
