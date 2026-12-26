# Stable 1.0.0 Verification

Date: 2026-12-26

Release identity: `bochoy-grinder-gateway-stable-1.0.0`

Target repository: `https://github.com/xiaoyu830411/bochoy-grinder-gateway`

This document records evidence for the first public stable release. The earlier standalone migration record, including its historical version numbers and results, is preserved separately in `docs/MIGRATION_VERIFICATION.md`; it is not silently rewritten as stable-release evidence.

## Release acceptance criteria

- Rust package, CLI, and Android `versionName` report `1.0.0`; Android `versionCode` remains `2`.
- OpenAPI document version remains `1.1.0`, and wire `contractVersion` remains `1`.
- Root, Contract, and Android first-party MIT licenses contain exactly `Copyright (c) 2026 bochoy-grinder-gateway`; reference-project and dependency notices retain their own attribution.
- English and Simplified Chinese README files, AI secondary-development prompts, repository agent guidance, and bilingual release notes are present and linked.
- The manually triggered native workflow runs Windows and Linux formatting, strict Clippy, complete tests, optimized builds, and non-BLE smoke checks before uploading archives.
- Contract, release-tooling, Rust, and required Android local quality gates pass before source publication. Native artifacts are accepted only after their corresponding platform checks pass.
- No unsigned or debug-signed Android APK is published as a stable signed package. No secret, signing material, local configuration, build cache, or generated APK is committed.
- The Git tag and all release artifacts identify the same validated source commit.

## Strict Red evidence before production changes

The following focused checks were run after changing or adding their assertions but before the corresponding production changes:

### First-party copyright Red

```sh
python3 -m unittest discover -s contract/test -p 'independence_test.py' -v
```

Result: four tests ran; the copyright test failed in all three subtests because `LICENSE`, `contract/LICENSE`, and `android/LICENSE` still contained `Copyright (c) 2026 Bochoy Grinder Gateway` instead of `Copyright (c) 2026 bochoy-grinder-gateway`. The other three independence tests passed.

### Release metadata, workflow, and documentation Red

```sh
python3 -m unittest discover -s tools/release -p 'test_release_metadata.py' -v
```

Result: six tests ran and five failed for the expected missing or old behavior:

- Rust package/lockfile version was still `0.1.0` and repository metadata was absent;
- Android `versionName` was still `1.0.1-beta.1`;
- `.github/workflows/build-release.yml` did not exist;
- the shared cross-platform Python launcher for Rust tests did not exist;
- the Chinese README, agent entry point, bilingual AI prompts, and release-notes file did not exist.

The reference-project copyright preservation test passed and was a guard against accidental reassignment, not part of the Red implementation claim.

### Rust CLI version Red

```sh
cargo test --manifest-path rust/Cargo.toml --locked \
  --test cli cli_version_identifies_the_stable_release -- --exact --nocapture
```

Result: the new test failed with left `bochoy-gateway 0.1.0` and right `bochoy-gateway 1.0.0`, proving that it distinguished the old CLI behavior.

### Android runtime version Red

From `android/` with JDK 17 and the local Android SDK:

```sh
./gradlew :core:gateway:testDebugUnitTest \
  --tests '*GatewayRuntimeVectorTest.service version identifies the stable build*'
```

Result: `BUILD FAILED`; the renamed stable-version test produced a `ComparisonFailure` because the runtime still reported `1.0.1-beta.1`.

## Focused Green evidence

After minimal version, license, test-launcher, workflow, and documentation changes:

- the focused independence suite passed **4/4**, including all three exact first-party copyright assertions;
- `ReleaseMetadataTest` passed **5/5** before the documentation-only test was rerun;
- the complete `test_release_metadata.py` file then passed **6/6**, including bilingual document links and workflow structure;
- the Rust CLI stable-version test passed **1/1** and reported `bochoy-gateway 1.0.0`;
- Rust diagnostics suites using the shared Python launcher passed **11/11** and **4/4**;
- the focused Android stable-version test passed and ended in `BUILD SUCCESSFUL`.

The reference file `tools/release/license_texts/Bochoy-Grinder-Android-MIT.txt` and the matching notice in `android/THIRD_PARTY_NOTICES.md` retain `Copyright (c) 2026 Bochoy Grinder`; they were not reassigned to this project.

## Complete local quality-gate results

The final full-gate outcomes are recorded here only after execution. Interim focused results above are not substitutes for these gates.

### Contract and independence

Command:

```sh
python3 -m unittest discover -s contract/test -p '*_test.py' -v
```

Final result: **15 tests passed, 0 failed**. This includes the four independence tests and all eleven contract/schema tests.

### Release and notice tooling

Command:

```sh
python3 -m unittest discover -s tools/release -p 'test_*.py' -v
```

Final result: **16 tests passed, 0 failed**: ten Android notice-tool tests plus six release-metadata/workflow/documentation tests.

### Rust formatting, Clippy, complete tests, and optimized build

Commands:

```sh
cargo fmt --manifest-path rust/Cargo.toml --all -- --check
cargo clippy --manifest-path rust/Cargo.toml --locked --all-targets -- -D warnings
cargo test --manifest-path rust/Cargo.toml --locked
cargo build --manifest-path rust/Cargo.toml --locked --release
```

Final results:

- format check passed with no diff;
- strict Clippy passed for all targets with warnings denied;
- complete tests: **107 passed, 0 failed, 1 ignored**; the ignored test remains the explicit external fake-service launcher;
- the Cargo-wrapped fake-browser Node suite passed as part of the total;
- the locked optimized build completed successfully for the native macOS host.

### Android debug and release quality gates

Commands, run from `android/` with JDK 17 and Android SDK API 36:

```sh
./gradlew :core:ble:testDebugUnitTest :core:gateway:testDebugUnitTest \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :core:ble:testReleaseUnitTest :core:gateway:testReleaseUnitTest \
  :app:testReleaseUnitTest :app:assembleRelease
```

Final results:

- both invocations ended in `BUILD SUCCESSFUL`;
- Debug JVM tests: **186 passed, 0 failures, 0 errors, 0 skipped**;
- Release JVM tests: **186 passed, 0 failures, 0 errors, 0 skipped**;
- per module and variant, the counts were `core/ble` 53, `core/gateway` 97, and `app` 36;
- debug lint and both debug/release APK assembly tasks passed;
- `:app:assembleDebugAndroidTest` also ended in `BUILD SUCCESSFUL`, compiling the updated stable-version instrumentation assertions;
- existing Kotlin coroutine opt-in compiler warnings remain non-fatal and were not hidden or counted as failures.

### API 36 emulator instrumentation

`$ANDROID_HOME/platform-tools/adb devices -l` returned no attached devices. No API 36 emulator was available, so no fresh instrumentation run was attempted and no physical device was targeted. The successful `:app:assembleDebugAndroidTest` result proves compilation, not execution of those instrumentation tests. The earlier standalone migration's `23/23` result belongs to `docs/MIGRATION_VERIFICATION.md` and is not counted as a fresh stable-release run.

### macOS package and smoke checks

Final results:

- `rustc -vV` confirmed host `aarch64-apple-darwin`; `file` identified the optimized executable as a Mach-O 64-bit arm64 binary;
- exact `--version` output was `bochoy-gateway 1.0.0`;
- `--help` and `config init` with a fresh temporary configuration both exited successfully without starting Bluetooth or the HTTP service; the temporary configuration was removed;
- `dist/bochoy-gateway-1.0.0-aarch64-apple-darwin.tar.gz` contains exactly `bochoy-gateway`, `LICENSE`, `README.md`, and `README.zh-CN.md`;
- the archive SHA-256 is `6a47ad03aa2d8c4353d0ec79ea25e43aa4b42ca9a6725eecd0633ae0ec6af124` and was independently recomputed for comparison with its checksum file.

## Native Windows and Linux verification

The workflow `.github/workflows/build-release.yml` is manually triggered on a selected source commit. Its required evidence is:

- `windows-latest`, target `x86_64-pc-windows-msvc`: native formatting, strict Clippy, complete tests, optimized build, exact `1.0.0` version output, `--help`, temporary non-BLE `config init`, and ZIP packaging;
- `ubuntu-latest`, target `x86_64-unknown-linux-gnu`: D-Bus development prerequisites plus the equivalent test/build/smoke sequence and tarball packaging.

The workflow deliberately does not start `serve`: hosted runners need not have a usable Bluetooth adapter, and adapter initialization is not a valid non-BLE smoke check. Actions run identity, commit identity, and artifact results must be checked before release. This document does not claim native Windows/Linux results before a corresponding successful run exists.

### Initial native run and Windows launcher correction

Run [51912717091](https://github.com/xiaoyu830411/bochoy-grinder-gateway/actions/runs/51912717091) exercised commit `ea8f2f4c7b0f7fdab4b54e88f65c1fe3adfc9669` through `workflow_dispatch`:

- the Linux job completed formatting, strict Clippy, complete tests, optimized build, all non-BLE smoke checks, packaging, and upload successfully;
- the Windows job passed formatting and strict Clippy, but the complete-test step failed in `generic_http_client_completes_against_rust_http_and_fake_transport` before any contract assertion ran. Node.js 22 exited with `EISDIR: illegal operation on a directory, lstat 'D:'` after Rust `canonicalize()` supplied a Windows extended-length script path;
- Windows build, smoke checks, packaging, and upload were skipped. No Windows artifact from this run is eligible for release.

That existing Windows conformance test supplied the target-platform Red result. The minimal correction passes the absolute manifest-derived script path with its `..` component to Node without first using Rust `canonicalize()`, allowing Node to normalize it without the extended-length prefix. The focused test then passed **1/1** on macOS. This local Green result does not establish Windows behavior. The failed run's Linux artifact belongs to a superseded source commit and is not eligible for the final release. Both native jobs must pass on the corrected commit, whose final Actions run is linked from the GitHub Release.

## Maintainer-reported Android hardware acceptance

On 2026-12-26, the maintainer reported using the Android app on a physical Android device with a real Bochoy CRYSTAL. The following manual checks passed:

- connect to the grinder;
- read status;
- start grinding;
- stop grinding;
- adjust parameters.

No exception was observed during the trial. This evidence was supplied by the maintainer rather than independently reproduced by the release automation. It is not an instrumentation result and does not establish dedicated disconnect, unknown-write recovery, or other abnormal scenarios merely because no exception happened to occur.

## Remaining verification boundaries

- Ordinary automated tests use fake transports, mocked platform objects, and local fixtures; they do not establish real radio, firmware, motor, or mechanical behavior.
- The manual Android acceptance above does not verify Rust real-grinder behavior or Windows/Linux physical Bluetooth behavior.
- Native Windows/Linux compilation and non-BLE smoke checks are not hardware acceptance tests.
- Real-browser layout, accessibility, and networking remain separate from the fake-DOM browser suite.
- Not every Android version, OEM lifecycle, or background-service implementation is covered by one manual device trial.
- No formal Android signing identity is configured, and no APK is included in this release.
- Linux packages require the runner-compatible glibc/D-Bus baseline, BlueZ, a working adapter, and appropriate permissions; they are not universal static binaries.

Historical standalone-migration failures, timing flakes, isolated test counts, and fake-service interoperability evidence remain available in `docs/MIGRATION_VERIFICATION.md` with their original scope.
