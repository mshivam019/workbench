#!/usr/bin/env bash
# Build Alpine's complete BusyBox static configuration from retained sources.
# See busybox-PROVENANCE.txt. No downloads, device access, or app binary replacement.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SOURCES="${WORKBENCH_NATIVE_SOURCES:-$ROOT/.local/release/third-party-sources}"
OUT="$ROOT/.local/native/busybox"
ZIG="${ZIG:-zig}"
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN)}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/28.2.13676358}"
NDKBIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
for tool in clang ld.lld llvm-strip llvm-nm llvm-objcopy llvm-objdump; do
    [[ -x "$NDKBIN/$tool" ]] || { printf 'Missing NDK tool: %s\n' "$NDKBIN/$tool" >&2; exit 1; }
done
APORTS=284d827a2793963e6dcf88324bd1eb81adff579c
export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=1763903404
# Do not inherit host distro flags, include paths, or linker search paths.
unset CFLAGS CPPFLAGS CXXFLAGS LDFLAGS LIBRARY_PATH CPATH C_INCLUDE_PATH CPLUS_INCLUDE_PATH
for tool in python3 make patch tar sha256sum cc bzip2 gzip tee; do
    command -v "$tool" >/dev/null || { printf 'Missing host tool: %s\n' "$tool" >&2; exit 1; }
done
ZIG="$(command -v "$ZIG")"
ZIG="$(realpath "$ZIG")"
ZIG_HOME="$(dirname "$ZIG")"
if [[ "$("$ZIG" version)" != 0.17.0 ]]; then
    printf 'Set ZIG to the retained Zig 0.17.0 executable.\n' >&2
    exit 1
fi
# GNU make and upstream configure scripts split paths; colon also separates recipe/tree pairs.
if [[ "$ROOT$SOURCES$ZIG_HOME" == *[[:space:]:]* ]]; then
    printf 'Build/source/toolchain paths must not contain whitespace or colons.\n' >&2
    exit 1
fi
mkdir -p "$OUT"
RUN="$(mktemp -d "$OUT/run.XXXXXXXX")"
exec > >(tee "$RUN/build.log") 2>&1
printf 'Build work directory: %s\n' "$RUN"
# These six hashes are independent of any mutable manifest in the source directory.
cat > "$RUN/source-inputs.sha256" <<'SUMS'
3311dff32e746499f4df0d5df04d7eb396382d7e108bb9250e7b519b837043a4  busybox-1.37.0.tar.bz2
23db0dfb08dd975234bf7685ba0d51e16c3b47863bab065ee566bb2bb92ba725  alpine-busybox-pinned-source.tar.gz
04e6846ad5ed199e285295af6a10e2281afe2d0dc233bdd026354eb08de1dde6  alpine-static-dependency-recipes.tar.gz
a9a118bbe84d8764da0ea0d28b3ab3fae8477fc7e4085d90102b8596fc7c75e4  musl-1.2.5.tar.gz
a14aa558c9b09b062fa16acec623b2c8f93d69f5cba4d07f6d0c58913066c427  skalibs-2.14.3.0.tar.gz
318ac799ed17c3fbf4281085b4b071facbd35c29852a5c643c24fa2869fc0545  utmps-0.1.2.3.tar.gz
SUMS
(cd "$SOURCES" && sha256sum --check "$RUN/source-inputs.sha256")
mkdir -p "$RUN/src" "$RUN/tools" "$RUN/musl-build" "$RUN/sysroot" "$RUN/deps" "$RUN/build-static"
for archive in busybox-1.37.0.tar.bz2 alpine-busybox-pinned-source.tar.gz \
    alpine-static-dependency-recipes.tar.gz musl-1.2.5.tar.gz skalibs-2.14.3.0.tar.gz utmps-0.1.2.3.tar.gz; do
    tar --extract --file "$SOURCES/$archive" --directory "$RUN/src" --no-same-owner
 done
RECIPE="$RUN/src/alpine-busybox-$APORTS"
DEPRECIPES="$RUN/src/alpine-static-dependencies-$APORTS"
SYSROOT="$RUN/sysroot"
DEPS="$RUN/deps"
TOOLS="$RUN/tools"
RUNTIME="$RUN/libcompiler_rt.a"
export ZIG_GLOBAL_CACHE_DIR="$OUT/zig-global-cache"
export ZIG_LOCAL_CACHE_DIR="$RUN/zig-local-cache"
# Record every file in Zig's lib directory: compiler-rt, std, builtin headers,
# and Linux UAPI headers are toolchain inputs, not a host /usr/include fallback.
python3 - "$ZIG_HOME" "$RUN/toolchain-inputs.sha256" <<'PY'
import hashlib, pathlib, sys
root = pathlib.Path(sys.argv[1])
with open(sys.argv[2], 'w') as out:
    for path in sorted([root / 'zig', *[p for p in (root / 'lib').rglob('*') if p.is_file()]]):
        with path.open('rb') as source:
            digest = hashlib.file_digest(source, 'sha256').hexdigest()
        out.write(f'{digest}  {path.relative_to(root)}\n')
PY
if [[ -f "$ZIG_HOME.tar.xz" ]]; then
    sha256sum "$ZIG_HOME.tar.xz" > "$RUN/toolchain-archive.sha256"
fi
cp "$ROOT/native-src/build-busybox.sh" "$RUN/build-busybox.sh"
cp "$ROOT/native-src/busybox-PROVENANCE.txt" "$RUN/busybox-PROVENANCE.txt"
# Read patches in APKBUILD's source order; glob sorting is NOT the recipe order.
apply_patches() {
    python3 - "$1/APKBUILD" <<'PY'
import pathlib, re, sys
text = pathlib.Path(sys.argv[1]).read_text()
source = re.search(r'^source="(.*?)"', text, re.M | re.S).group(1)
for item in source.split():
    if item.endswith('.patch'):
        print(item)
PY
}
for pair in "$RECIPE:busybox-1.37.0" "$DEPRECIPES/musl:musl-1.2.5" "$DEPRECIPES/utmps:utmps-0.1.2.3"; do
    recipe="${pair%:*}"
    tree="$RUN/src/${pair##*:}"
    while IFS= read -r patchfile; do
        printf 'Applying %s\n' "$recipe/$patchfile"
        patch --batch --forward -p1 -d "$tree" < "$recipe/$patchfile"
    done < <(apply_patches "$recipe")
done
printf '1.2.5\n' > "$RUN/src/musl-1.2.5/VERSION"
# Keep generated drivers alongside the sources so the exact link command remains inspectable.
{
    printf 'ZIG=%q\nZIG_HOME=%q\nSYSROOT=%q\nRUNTIME=%q\nNDKBIN=%q\n' "$ZIG" "$ZIG_HOME" "$SYSROOT" "$RUNTIME" "$NDKBIN"
} > "$TOOLS/environment"
cat > "$TOOLS/rawcc" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment"
exec "$ZIG" cc -target aarch64-linux-musl -mcpu=generic -mno-outline-atomics "$@"
SH
cat > "$TOOLS/cc" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
source "$(dirname "$0")/environment"
link=1
startup=1
stdlib=1
for arg in "$@"; do
    case "$arg" in
        -c|-S|-E|-M|-MM|-r|-fsyntax-only|-dump*|-print-*|--version|-v) link=0 ;;
        -nostdlib) startup=0; stdlib=0 ;;
        -nostartfiles) startup=0 ;;
        -nodefaultlibs) stdlib=0 ;;
        -shared|-pie|-static-pie)
            printf 'This driver builds non-PIE static Linux executables only.\n' >&2; exit 1 ;;
    esac
done
args=(-target aarch64-linux-musl -mcpu=generic -mno-outline-atomics -std=gnu11
    -nostdinc -isystem "$SYSROOT/include" -isystem "$ZIG_HOME/lib/include"
    -isystem "$ZIG_HOME/lib/libc/include/aarch64-linux-any"
    -isystem "$ZIG_HOME/lib/libc/include/any-linux-any")
if (( link )); then
    # Use Clang's explicit CRT controls; Zig cc reintroduces its CRT when it sees -lc.
    args+=(-nostdlib -static "-fuse-ld=$NDKBIN/ld.lld" -L"$SYSROOT/lib" -Wl,-z,max-page-size=16384)
    if (( startup )); then args+=("$SYSROOT/lib/crt1.o" "$SYSROOT/lib/crti.o"); fi
    args+=("$@")
    # Configure probes use `-x c -`; reset it before appending ELF objects/archives.
    args+=(-x none)
    if (( stdlib )); then args+=(-Wl,--start-group -lc "$RUNTIME" -Wl,--end-group); fi
    if (( startup )); then args+=("$SYSROOT/lib/crtn.o"); fi
else
    args+=("$@")
fi
exec "$NDKBIN/clang" "${args[@]}"
SH
for tool in ar ranlib; do
    printf '#!/usr/bin/env bash\nset -euo pipefail\nsource "$(dirname "$0")/environment"\nexec "$ZIG" %s "$@"\n' "$tool" > "$TOOLS/$tool"
done
chmod 755 "$TOOLS/rawcc" "$TOOLS/cc" "$TOOLS/ar" "$TOOLS/ranlib"
set -x
# Build compiler support from the same retained Zig distribution, with no libc.
"$ZIG" build-lib "$ZIG_HOME/lib/compiler_rt.zig" -target aarch64-linux-musl -mcpu=generic \
    -O ReleaseFast -static -fllvm -fno-compiler-rt -fno-stack-check -fno-stack-protector \
    -femit-bin="$RUNTIME"
# No Zig-provided musl is linked: build the retained musl plus ALL pinned Alpine patches.
(cd "$RUN/musl-build" && CC="$TOOLS/rawcc" AR="$TOOLS/ar" RANLIB="$TOOLS/ranlib" \
    LIBCC="$RUNTIME" "$RUN/src/musl-1.2.5/configure" --target=aarch64-linux-musl \
    --prefix="$SYSROOT" --disable-shared --disable-wrapper --enable-debug)
make -C "$RUN/musl-build" -j"$JOBS"
make -C "$RUN/musl-build" install
# Alpine uses these cross-compilation sysdep values. Static libraries retain
# upstream's default PIC, IPv6, and all other configuration choices.
(cd "$RUN/src/skalibs-2.14.3.0" && CC="$TOOLS/cc" ./configure \
    --host=aarch64-linux-musl --prefix=/usr --disable-shared \
    --with-sysdep-devurandom=yes --with-sysdep-posixspawnearlyreturn=no)
make -C "$RUN/src/skalibs-2.14.3.0" -j"$JOBS" AR="$TOOLS/ar" RANLIB="$TOOLS/ranlib"
make -C "$RUN/src/skalibs-2.14.3.0" DESTDIR="$DEPS" install-lib install-include install-sysdeps
(cd "$RUN/src/utmps-0.1.2.3" && CC="$TOOLS/cc" ./configure --host=aarch64-linux-musl \
    --prefix=/usr --disable-shared --disable-allstatic --libexecdir=/usr/lib/utmps \
    --with-sysdeps="$DEPS/usr/lib/skalibs/sysdeps" --with-include="$DEPS/usr/include" \
    --with-lib="$DEPS/usr/lib")
# Only the static library and headers are needed by busybox-static; no daemon,
# OpenRC service, dynamic BusyBox, bbsuid, or OpenSSL ssl_client is packaged here.
make -C "$RUN/src/utmps-0.1.2.3" -j"$JOBS" AR="$TOOLS/ar" RANLIB="$TOOLS/ranlib" \
    DESTDIR="$DEPS" install-lib install-include
# Apply APKBUILD's static configuration and its required Kconfig dependency, not defconfig.
python3 - "$RECIPE/busyboxconfig" "$RUN/build-static/.config" <<'PY'
import pathlib, re, sys
text = pathlib.Path(sys.argv[1]).read_text()
text = re.sub(r'.*CONFIG_PIE.*', '# CONFIG_PIE is not set', text)
text = re.sub(r'.*CONFIG_STATIC([A-Z_]*).*', r'CONFIG_STATIC\1=y', text)
text = re.sub(r'.*CONFIG_SSL_CLIENT.*', 'CONFIG_SSL_CLIENT=y', text)
# networking/ssl_client.c selects TLS whenever SSL_CLIENT is enabled.
text = re.sub(r'.*CONFIG_TLS.*', 'CONFIG_TLS=y', text)
pathlib.Path(sys.argv[2]).write_text(text)
PY
cp "$RUN/build-static/.config" "$RUN/requested.config"
BBMAKE=(make -C "$RUN/src/busybox-1.37.0" O="$RUN/build-static" ARCH=arm64
    CC="$TOOLS/cc" HOSTCC=cc AR="$TOOLS/ar" RANLIB="$TOOLS/ranlib"
    STRIP="$NDKBIN/llvm-strip" NM="$NDKBIN/llvm-nm" OBJCOPY="$NDKBIN/llvm-objcopy"
    OBJDUMP="$NDKBIN/llvm-objdump" KCONFIG_NOTIMESTAMP=1 V=1
    CONFIG_EXTRA_CFLAGS="-I$DEPS/usr/include/utmps -I$DEPS/usr/include"
    CONFIG_EXTRA_LDLIBS="-L$DEPS/usr/lib -lutmps -lskarnet")
"${BBMAKE[@]}" silentoldconfig
"${BBMAKE[@]}" -j"$JOBS"
set +x
# Keep both the requested and resolved configuration; report any option drift.
python3 - "$RUN" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
def options(path):
    return {line for line in path.read_text().splitlines() if line.startswith(('CONFIG_', '# CONFIG_'))}
expected, actual = options(root / 'requested.config'), options(root / 'build-static/.config')
if expected != actual:
    print('Configuration drift (refusing to stage a feature-changed binary):', file=sys.stderr)
    for line in sorted(expected - actual): print('requested: ' + line, file=sys.stderr)
    for line in sorted(actual - expected): print('resolved:  ' + line, file=sys.stderr)
    raise SystemExit(1)
PY
cp "$RUN/build-static/busybox" "$RUN/busybox.so"
chmod 755 "$RUN/busybox.so"
# Record the ELF, config, recipes, drivers, compiler runtime and tool binaries.
python3 - "$RUN" "$ROOT" "$ZIG" "$NDKBIN" "$APORTS" <<'PY'
import hashlib, json, pathlib, platform, subprocess, sys
run, root, zig, ndkbin = map(pathlib.Path, sys.argv[1:5])
def sha(path):
    with path.open('rb') as f: return hashlib.file_digest(f, 'sha256').hexdigest()
files = ['busybox.so', 'build-busybox.sh', 'busybox-PROVENANCE.txt', 'requested.config',
         'build-static/.config', 'libcompiler_rt.a', 'source-inputs.sha256', 'toolchain-inputs.sha256']
files += [str(p.relative_to(run)) for p in (run / 'tools').iterdir() if p.is_file()]
files += [str(p.relative_to(run)) for p in (run / 'src').rglob('APKBUILD')]
manifest = {
    'artifact': 'busybox.so', 'target': 'aarch64-linux-musl', 'busybox': '1.37.0',
    'alpine_recipe': '1.37.0-r14', 'aports_commit': sys.argv[5], 'source_date_epoch': 1763903404,
    'host': platform.platform(), 'zig': {'path': str(zig), 'version': subprocess.check_output([str(zig), 'version'], text=True).strip(), 'sha256': sha(zig)},
    'source_archives': dict(line.split('  ', 1)[::-1] for line in (run / 'source-inputs.sha256').read_text().splitlines()),
    'files_sha256': {p: sha(run / p) for p in sorted(files)},
    'ndk_tools_sha256': {tool: sha(ndkbin / tool) for tool in ('clang', 'ld.lld', 'llvm-strip', 'llvm-nm', 'llvm-objcopy', 'llvm-objdump')},
    'note': 'Fresh source build; not an Alpine byte-reproduction claim. No device/runtime test is performed by this script.'
}
(run / 'build-manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
PY
cp "$RUN/busybox.so" "$OUT/busybox.so.new"
mv "$OUT/busybox.so.new" "$OUT/busybox.so"
cp "$RUN/build-manifest.json" "$OUT/build-manifest.json"
printf 'Source-built executable: %s\nBuild record and retained inputs: %s\n' "$OUT/busybox.so" "$RUN"
