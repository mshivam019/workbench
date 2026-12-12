# Source distribution and licensing

Workbench-owned code and documentation use [Apache-2.0](LICENSE). [NOTICE](NOTICE) identifies attribution and exclusions. Bundled components retain their own licenses; the root license does not relicense them. This document records the distribution procedure and exercised rebuild routes, not a legal certification.

## Integration permission and attribution

Safzan Pirani's selected terminal JNI/view integration and diff parsing are distributed under the public Apache-2.0 grant attested by the repository owner. Keep [the integration notice](assets/licenses/integration-permission-NOTICE.txt), author credits and Ghostty's MIT notice. This grant does not cover unrelated upstream assets. Workbench uses its own app, package and library branding.

## Matching release materials

For 1.3.1, keep these files together on the release page:

- `Workbench-v1.3.1-arm64-v8a.apk`: signed ARM64 APK.
- `Workbench-v1.3.1-source.tar.gz`: application source, resources, native wrappers and Gradle build files at the release commit.
- `Workbench-v1.1.1-third-party-sources.tar.gz`: matching covered dependency sources, build inputs, notices, manifests, checksums and relink evidence. The filename reflects the original bundle version.
- `SHA256SUMS-v1.3.1`: SHA-256 checksums for the release downloads.

Google ML Kit Text Recognition 16.0.1 and its bundled model are resolved through Google Maven. They remain subject to [Google's ML Kit terms](https://developers.google.com/ml-kit/terms) and are not part of the open-source dependency archive.

Recipients need both source archives. A GitHub-generated source archive alone does not contain the external covered sources. Keep the source assets available to the same recipients on equivalent terms, including after changing repository visibility. Other APK distribution channels must also provide the applicable source-delivery arrangement.

| Component | Supplied material |
| --- | --- |
| PRoot and loader | Pinned PR source, loader source, compiler path-mapping patch, build wrapper and successful build records. |
| talloc | Pinned Samba sources/license, PR compatibility header and a supported modified-source build override. The static PRoot combination elects GPL-3.0-or-later; talloc retains LGPL-3.0-or-later rights. |
| BusyBox | 1.37.0 source, pinned Alpine patches/configuration, musl/utmps/skalibs sources, Zig runtime/header sources and actual build records. BusyBox remains GPL-2.0-only. |
| Sora and TM4E | Complete pinned 0.23.6 source/build tree, published source JARs and the corrected composite-build recipe. Sora retains LGPL-2.1-or-later; TM4E retains its EPL and per-file notices. |
| LSP4J, JSON-RPC and JDT | Matching source/build archive or source JARs, EPL texts and notices. Preserve upstream per-file dual-license choices. |
| Ghostty and JNI | Pinned Ghostty and fetched dependency sources, adapted JNI, build recipe and MIT/other upstream notices. |
| PR CLI and PTY | Pinned MIT source and lockfiles; the CLI remains the retained upstream binary. |
| Fonts and grammars | Source provenance and applicable OFL, MIT, TextMate and other notices. |

The bundle manifest records exact revisions, hashes, transformations and exclusions. SDK/NDK, JDK, Gradle, the Zig compiler executable and network-resolved build dependencies remain external prerequisites. The build instructions specify versions and locations. No signing keys, passwords, model credentials or device state are supplied.

## Exercised library replacement

### Sora

From the extracted application source, run:

```sh
./gradlew --console=plain \
  -I native-src/relink-sora.init.gradle \
  -Dworkbench.sora.source=/absolute/path/to/modified-sora \
  assembleRelease
```

The recipe aligns the Android plugin to 8.13.0 and library compilation to SDK 36/build-tools 36.0.0. It substitutes the editor, language-textmate and editor-lsp projects from the supplied source tree.

A recipient-side check changed the `sora_editor_replaceAll` string, rebuilt the complete APK from the supplied app archive, and verified the changed string in the APK resource table. All three Sora projects compiled from source. The test modification is not included in the production app.

### talloc and PRoot

```sh
WORKBENCH_NATIVE_SOURCES=/absolute/path/to/materials \
WORKBENCH_NATIVE_WORK=/absolute/path/to/new-output \
WORKBENCH_TALLOC_SOURCE=/absolute/path/to/modified-talloc \
ANDROID_NDK_HOME=/absolute/path/to/ndk/28.2.13676358 \
  bash native-src/build-proot.sh
```

The replacement directory contains `talloc.c`, `talloc.h` and `LICENSE`. The wrapper retains pinned archive checks and records the replacement file hashes. A modified-library check found its added function in the object, static archive and relinked PRoot executable. Both that executable and the unmodified production build launched an Android shell through their matching loader on a physical device. The production build contains no test marker.

Stage `out/proot.so` and `out/loader.so` together as `native/arm64-v8a/libproot.so` and `native/arm64-v8a/libproot-loader.so`, then rebuild the app. Keep the matching source and build records. Source path mappings remove the builder's home paths without binary patching. These checks demonstrate replacement/relinking, not byte-for-byte reproducibility or universal device compatibility.

## Recipient rights and signing

Recipients may modify covered libraries, rebuild/relink the application, and reverse engineer it as needed to debug those modifications. Sign a modified APK with your own key. Android's same-package signature check may require a separate device/profile or changed application ID to preserve an existing installation. Workbench does not impose a separate signature whitelist on modified libraries. Any distribution as part of a locked-down user product requires a separate review of applicable GPL/LGPL installation-information obligations.

Public releases must preserve required notices in the APK and source materials. Newly assembled archives use normalized ownership metadata. Do not publish private backups, obsolete release materials, signing secrets or personal runtime configuration. Repository visibility remains a separate owner decision.
