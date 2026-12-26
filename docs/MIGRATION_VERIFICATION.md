# Standalone Gateway Verification

Date: 2026-12-26

## Scope and acceptance criteria

This document records verification actually executed for the standalone Bochoy Grinder Gateway project. The migration goal was to preserve Contract v1 and Gateway production behavior while removing source/build dependence on any external client checkout, introducing a Gateway-owned generic HTTP conformance client, supplying a test-only external fake-service launcher, and assigning the new first-party copyright line.

The acceptance criteria were:

- focused tests must fail on the copied old tree before the corresponding changes;
- default Rust and Android tests must use only Gateway-owned sources;
- the real HTTP servers, SQLite/runtime behavior, operation-terminal-state checks, and fake-transport write-safety assertions must remain;
- ordinary tests must not start the external launcher;
- Contract, Rust, Android, and notice-tooling suites must pass in an isolated copy without the original workspace or any sibling client project;
- the standalone generic client and the separately built plugin must each be checked against a separately started fake HTTP service;
- no real grinder, physical Android device, Git state, signing identity, or formal release may be touched.

No historical combined-workspace result is counted as standalone evidence. Commands below were run against the new standalone tree or its explicitly identified clean copy. Commands are shown from the project root unless a different working directory is stated. Android commands used JDK 17 through `JAVA_HOME` and an Android SDK through `ANDROID_HOME`; machine-specific environment values are intentionally not recorded.

Public compatibility was preserved: Android application ID `com.yanglinkui.bochoy.grinder.gateway`, Android `versionName = 1.0.1-beta.1`, `versionCode = 2`, OpenAPI document version `1.1.0`, and wire `contractVersion = 1` were not changed. The migration did not intentionally change production Rust or Android behavior.

## Strict Red–Green–Refactor evidence

### Migration Red: independence and ownership tests

The focused test file was `contract/test/independence_test.py`, discovered with:

```sh
python3 -m unittest discover -s contract/test -p 'independence_test.py' -v
```

The following failures were observed on the copied old tree, in order:

1. **First-party license Red:** one test ran and produced three subtest failures. Root, Contract, and Android LICENSE files each still contained `Copyright (c) 2026 Bochoy Grinder Decaid` instead of exactly `Copyright (c) 2026 Bochoy Grinder Gateway`.
2. **Gateway-owned client Red:** after the license fix, two tests ran and one failed because `contract/conformance/live_client.js` did not exist. The failure message was `Gateway must own its generic HTTP conformance client`.
3. **Default-test independence Red:** after adding the client, three tests ran and one failed. The violation list identified the copied Rust and Android loopback test adapters' external-script paths and misleading real-client names. Only after this Red were those adapters renamed and switched to the owned client.
4. **External launcher Red:** four tests ran and one failed because the required adjacent `#[ignore = "explicit external fake HTTP service"]` and `external_fake_http_service` test entry did not exist.

The minimal Green changes were the three first-party copyright lines, the owned Node client, generic Rust/Android test adapters, and the explicitly ignored Rust launcher. Production fake-device switches were not added.

### Generic-client behavioral Reds and minimal test-client fixes

Two genuine client/test failures occurred after the initial ownership changes:

1. **Incorrect grinding-phase assumption:** the new Rust generic-client test first waited for a nonexistent `grinding` operation phase and timed out after 12 seconds. The public implementation reports confirmed grinding through the status observation. The client was changed to wait for `observation.deviceState == "active"` with `activityOrigin == "smartStart"`; production behavior was not changed.
2. **Incorrect final-observation assumption:** the first main-thread isolated Android generic-client run failed with `'unknown' !== 'idle'`. At that point the service was running, no operation was active, the physical lease was disconnected, Smart Start was `cancelled_by_stop`, Stop had succeeded, and writes contained only BOOT3 and BOOT4. The cancelled Smart Start could be the last physical-lease user and clear the shared observation after Stop. The client was therefore wrong to assume that Stop necessarily left a fresh idle observation.

For the second failure, the minimal fix was entirely in the generic test client: wait for active operations and the physical lease to finish, submit an explicit read-only `recheck` with the already loaded expected parameters, wait for its success, and then require a fresh idle observation with no active operation or physical lease. The client did not accept `unknown`, delete the idle assertion, add a write, or change production behavior. Focused Rust and Android tests passed after this change.

### Diagnostic-retention test race Red and flush fix

The first main-thread isolated parallel Android run also failed:

```text
DiagnosticsStoreTest.events older than seven days are evicted as whole records at passive status and restart
expected:<2> but was:<1>
DiagnosticsStoreTest.kt:387
```

The same test passed alone. Investigation showed that the fake clock could advance immediately after the first asynchronous `record()` call but before the recorder executed. The event could then be enqueued at the old logical time yet processed only after it was already expired, making the test timing-dependent.

The test was strengthened before changing the diagnostic production code: after recording the old event, it now calls `store.status()` and asserts `eventCount == 1` before advancing the fake clock. Status is the existing bounded drain barrier, so this guarantees that the old event has actually been recorded. No production diagnostic behavior was changed. The focused test and subsequent complete debug/release suites passed.

Two earlier Android setup failures were not behavioral Reds: the default JVM was Java 8, and the first JDK 17 invocation lacked SDK location configuration. Selecting JDK 17 and setting `ANDROID_HOME` resolved those environment issues without changing build files.

## Focused Green conformance results

The final focused independence command passed **4 tests, 0 failures**:

- exact root/Contract/Android first-party copyright lines;
- existence and Node syntax validity of the Gateway-owned generic HTTP client;
- absence of external client source paths and misleading real-client identifiers in default Rust/Android tests;
- presence of the explicitly ignored external fake-service test entry.

The ordinary targeted Rust command passed **1 test, 0 failed, 1 ignored**, proving the launcher is not started by default:

```sh
cargo test --manifest-path rust/Cargo.toml --locked --test generic_client_loopback
```

The targeted Android command passed its generic HTTP/fake-transport test:

```sh
cd android
./gradlew :core:gateway:testDebugUnitTest \
  --tests 'com.yanglinkui.bochoy.grinder.core.gateway.GenericHttpClientFakeGatewayTest'
```

Both implementations retain assertions for successful discover/bind/initial-recheck/load/Stop terminal states, Smart Start cancellation by Stop, the final read-only recheck, fresh final idle/running/disconnected runtime state, the 830→831 zero-write tolerance path, and exactly the expected BOOT3/BOOT4 writes. No external host registration, projection, or lifecycle claim is inferred from the generic client.

## Final isolated build and automated results

An initial agent-created isolation copy passed Contract, notice-tooling, Rust, and Android debug checks. After the two test-timing fixes above, the main verification used a second authored-file copy outside both the original workspace and the plugin project:

```text
/tmp/bochoy-gateway-main-isolated.iPYybD/bochoy-grinder-gateway
```

Generated `target/`, `build/`, `.gradle/`, local state, Git metadata, and release artifacts were excluded. Internal Rust and Gradle `../contract` paths therefore resolved only inside this copy. The two subsequently adjusted test files, `contract/conformance/live_client.js` and `DiagnosticsStoreTest.kt`, were confirmed byte-identical between the isolated and authored trees before the final results were accepted.

### Contract and independence

```sh
python3 -m unittest discover -s contract/test -p '*_test.py' -v
```

Result: **15 tests passed, 0 failed**. This comprises 11 pre-existing Contract tests plus 4 new independence/conformance tests. The focused independence file also passed **4/4** after its final audit-only cleanup.

### Android notice tooling

```sh
python3 -m unittest discover -s tools/release -p 'test_*.py' -v
```

Result: **10 tests passed, 0 failed**. Only `android_notices.py`, its test, dependency-tree input, supplemental POMs, and license texts are present. No joint build script or joint build-script test was copied.

### Rust format, lint, tests, and release assembly

```sh
cargo fmt --manifest-path rust/Cargo.toml --all -- --check
cargo clippy --manifest-path rust/Cargo.toml --locked --all-targets -- -D warnings
cargo test --manifest-path rust/Cargo.toml --locked
cargo build --manifest-path rust/Cargo.toml --locked --release
```

Results:

- format check: passed with no diff;
- strict Clippy for all targets: passed with no warnings accepted;
- tests: **106 passed, 0 failed, 1 ignored, 0 measured**;
- the one ignored test is the explicit external fake-service launcher;
- the embedded browser Node suite ran through its Cargo wrapper and passed as part of the 106;
- the locked optimized build passed. It is a local binary, not a published release.

### Android debug/release JVM, lint, and assembly

From `android/`:

```sh
./gradlew :core:ble:testDebugUnitTest :core:gateway:testDebugUnitTest \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :core:ble:testReleaseUnitTest :core:gateway:testReleaseUnitTest \
  :app:testReleaseUnitTest :app:assembleRelease
```

Both invocations ended in `BUILD SUCCESSFUL`. Each variant's XML reports contain:

| Module | Tests per variant | Failures | Errors | Skipped |
| --- | ---: | ---: | ---: | ---: |
| `core/ble` | 53 | 0 | 0 | 0 |
| `core/gateway` | 97 | 0 | 0 | 0 |
| `app` | 36 | 0 | 0 | 0 |
| **Total** | **186** | **0** | **0** | **0** |

The final debug and release counts are therefore each **186/186**. Lint and both APK assembly tasks passed. The release build has no release signing configuration: neither APK is a signed formal release, and neither was distributed.

### API 36 emulator instrumentation

A QEMU Android emulator was explicitly confirmed as the selected target before running `:app:connectedDebugAndroidTest`; no physical device was selected. The Activity uses an androidTest-only `OperatorFacade` fake, so these tests do not scan for or connect to a real peripheral.

The first complete run executed 23 tests and produced **22 passed, 1 failed**:

```text
MainActivityOperatorInstrumentedTest
exportShowsNearbyIdentifierWarningAndStagesAnAppPrivateZip FAILED
Expected <> to contain <private staging>
```

The export UI value was still empty after the test's bounded wait. Production code was not changed. The same test was rerun alone and passed **1/1**; the complete instrumentation suite was then rerun and passed **23/23**, with final XML reporting `tests=23`, `failures=0`, `errors=0`, `skipped=0`. The initial failure is retained here rather than being hidden by the final Green result. It identifies a UI-timing flake that did not reproduce in either rerun, not proof of a production defect fix.

## Explicit fake service and independent clients

From `rust/`, the launcher was explicitly started with:

```sh
cargo test --locked --test generic_client_loopback external_fake_http_service -- --ignored --nocapture
```

After readiness, a separately invoked process supplied only the fake-device acknowledgement, loopback URL, and synthetic token:

```sh
BOCHOY_FAKE_DEVICE=1 \
BOCHOY_GATEWAY_URL=http://127.0.0.1:18080 \
BOCHOY_GATEWAY_TOKEN=gateway-external-fake-test-token-0123456789 \
node contract/conformance/live_client.js
```

The separate generic client exited successfully and reported:

```json
{"result":"ok","client":"generic-http-contract","operations":{"discover":"succeeded","bind":"succeeded","recheck":"succeeded","loadParameters":"succeeded","smartStart":"cancelled","stop":"succeeded","finalRecheck":"succeeded"},"stops":1}
```

A second, independent black-box run loaded the real `plugin.js` from the isolated plugin project and connected it to this separately launched service. Neither project built or imported the other. That client exited **0** and reported:

```json
{"result":"ok","plugin":"com.yanglinkui.decaid.grinder.bochoy","publications":3,"stops":1}
```

It completed plugin discovery, binding, initial recheck, parameter loading, Smart Start projection, one high-level Stop, and logical disconnect without a duplicate Stop. This is new fake-only service interoperability evidence, not evidence of Decaid graphical registration, real browser/WebView behavior, Android Gateway hosting of that plugin, real BLE, or physical grinder behavior.

The launcher binds exactly `127.0.0.1:18080`, constructs only the integration test's `FakeTransport`, uses a temporary SQLite directory, and prints only the synthetic test credential shown above. It was stopped after the checks, and port 18080 had no remaining listener. It is absent from production CLI/configuration and is not an ordinary-test dependency.

## Source, notice, and secret audit

Authored source, configuration, and documentation were scanned while excluding generated build state. Results:

- no old absolute developer/workspace paths;
- no external client source paths, old test names, context-map dependency, or joint build script references;
- no `git+` dependency and no dependency on a Gateway GitHub repository; `Cargo.lock` retains only the standard crates.io registry index URL;
- no private-key text, signing files, local credential-store passwords, real bearer tokens, database files, diagnostic logs, APK/AAB inputs, `.DS_Store`, or local properties in the authored copy;
- `android/gradlew` remains executable, and `gradle-wrapper.jar` and `Cargo.lock` are present;
- `android/THIRD_PARTY_NOTICES.md` and `tools/release/license_texts/Bochoy-Grinder-Android-MIT.txt` are byte-identical to their original sources, preserving third-party/reference attribution;
- root, Contract, and Android first-party LICENSE files each contain exactly one copyright line: `Copyright (c) 2026 Bochoy Grinder Gateway`.

The original source workspace was read only. No Git initialization, commit, push, upload, remote operation, physical-phone installation, real peripheral access, signing-key access, or release publication occurred. The only Android target interaction in this migration was with the explicitly confirmed emulator described above.

## Remaining limitations and non-goals

- No real CRYSTAL radio, firmware, motor, mechanical behavior, real BLE connection, or physical connection-release behavior was tested. Accepted HTTP operations and fake-transport terminal states are not mechanical-completion or safety evidence.
- The emulator suite does not establish physical Android Bluetooth behavior, every Android version, OEM background-service behavior, or real-device lifecycle compatibility. Physical-device instrumentation remains a separate controlled activity.
- No real browser/WebView was used for the embedded operator UI; its Cargo-wrapped tests use a fake DOM and browser interfaces. Layout, accessibility, and actual browser networking remain unverified.
- Windows runtime behavior remains unverified; Rust verification ran on macOS. No Windows executable was built or published in this migration.
- The real-plugin black-box result used only the Rust test-only fake service. It does not replace the plugin project's mandatory manual Decaid acceptance gate or prove interoperability with an externally hosted Android Gateway.
- Existing Kotlin compiler messages about coroutine opt-in declarations remain non-fatal warnings; strict Rust Clippy is warning-free.
- The external launcher requires port 18080 to be free and is deliberately manual rather than an ordinary-test service manager.
- The isolation directories were temporary verification state, not project dependencies, distributable source packages, or releases. All task-created isolation copies were removed after evidence collection; recorded paths identify past execution locations, not retained dependencies.

There are no unresolved failures in the required final standalone checks. The initial export-UI failure remains documented as a non-reproducing timing flake; no claim is made that it was fixed because no production change was made.
