# Bochoy Grinder Android Gateway

This directory contains the Android implementation of Gateway Contract v1. The app exposes high-level grinder operations over an authenticated HTTP API and keeps that API alive in a foreground service. It does not expose arbitrary UUID access, raw GATT writes, or a production fake-device mode.

The Android application ID is `com.yanglinkui.bochoy.grinder.gateway`. It supports Android API 26 or later and is compiled and targeted at API 36. The stable release uses `versionName = "1.0.0"` and retains `versionCode = 2`.

## Modules

- `core/ble`: the strict unsigned 16-bit, big-endian CRYSTAL codec, characteristic definitions, GATT transport interface, and native Android transport. Protocol code derived from the reference project retains its MIT notice.
- `core/gateway`: contract models, durable operation admission, idempotency, discovery and binding, device orchestration, generation fencing, recovery, and the Ktor CIO HTTP server.
- `app`: Android Keystore-backed credentials, app-private persistence, listener and boot settings, native connector ownership, the foreground service, and the complete on-device management/testing UI.

Shared contract files and vectors under `../contract` are inputs only; this implementation does not modify them.

## Safety and operation model

The API accepts only `discover`, `bind`, `loadParameters`, `smartStart`, `stop`, and `recheck` operations.

A complete parameter snapshot contains:

| Field | Inclusive range |
| --- | --- |
| `targetGrindSetting` | 0–1500 |
| `motorSetting` | 0–1500 |
| `feedSetting` | 0–150 |

`loadParameters` compares all three values against fresh reads. Servo matching allows the protocol's ±1 tolerance; motor and feed values must match exactly. A mismatch performs the complete ordered sequence `TF_ANGLE → BOOT5 → MT_RPM → XD_RPM`, never a partial update. Only a verified idle readback creates a Ready revision.

`smartStart` requires the current Ready revision at admission and repeats fresh parameter and idle checks before BOOT3. After real grinding is confirmed, the operation retains its connection lease until a real idle notification; it does not periodically poll SYS_STATE while grinding.

`stop` coalesces concurrent Stop requests, including all of their idempotency identities. It cancels work that has not written and cooperatively interrupts an in-flight parameter sequence so no later parameter write occurs. An unknown current write is recovered with reads only, never replayed. BOOT4 is written at most once by a Stop and only after a fresh `SYS_STATE=1` read; fresh idle state requires no BOOT4.

Operations are persisted before HTTP acceptance. `202` means durable acceptance, not mechanical completion. `200` identifies an idempotent replay or coalesced Stop. Clients query `GET /v1/operations/{operationId}` for completion. Restart recovery is read-only; uncertain writes are not replayed. Unresolved operations are retained, together with the latest 100 terminal operations.

Observations come from real reads or notifications. Last-known values are display-only and cannot authorize a write. Connection generations fence asynchronous reads and writes. Failed physical release produces `releaseUnconfirmed`, clears live observation, and prevents a new generation until release of the retained connection is confirmed.

## Requirements

- JDK 17 (verified with Azul 17.0.2).
- Android SDK with API 36.
- Gradle Wrapper 8.13, included as `./gradlew`.
- Android Gradle Plugin 8.11.2 and Kotlin 2.0.21, pinned by the build.
- Node.js with built-in `fetch` only for the generic HTTP conformance test.

Set `JAVA_HOME` to your JDK 17 installation and `ANDROID_HOME` to your Android SDK. On macOS, the JDK can be selected with `/usr/libexec/java_home -v 17`; a typical SDK setting is `$HOME/Library/Android/sdk`. Then run:

```sh
./gradlew :core:ble:testDebugUnitTest :core:gateway:testDebugUnitTest :app:testDebugUnitTest lintDebug assembleDebug
```

The generated debug APK is:

```text
app/build/outputs/apk/debug/app-debug.apk
```

This is a development artifact, not a formally signed or published release. See `../docs/VERIFICATION.md` for current stable-release checks and `../docs/MIGRATION_VERIFICATION.md` for the earlier standalone migration results.

The stable GitHub Release also contains `bochoy-grinder-gateway-1.0.0-android.apk`, signed for Android API 26+ with `versionName` `1.0.0` and `versionCode` `2`. Gradle's ordinary release assembly remains unsigned; the published APK is aligned and signed separately with the maintainer's local release identity. Its public certificate fingerprint and verification limits are recorded in `../docs/VERIFICATION.md`. Future updates must use the same identity. Installing it over a differently signed Debug build normally requires uninstalling that build first, which removes app-local state and requires reconfiguration. Signing material belongs only in the ignored local `android/.signing/` directory and must never be committed or uploaded.

## Running and operator UI

Install and launch the app, then use **Start foreground service**. Android may request Bluetooth, notification, and—on API 26–30—location permission for discovery. The service remains active when the launcher is not visible. **Stop gateway service** closes HTTP admission and performs the existing safe release/recovery path. It does **not** mean grinder Stop.

The launcher is a scrollable on-device management/testing screen backed by the same process-scoped `GatewayRuntime` as the foreground service. The Activity never invokes `DeviceCore` or creates another device executor. Its sections provide:

- **Gateway service:** start/stop the foreground service, see the actual bound HTTP URL and startup/listener errors, and set explicit LAN exposure and optional boot recovery.
- **Credential:** masked Bearer-token display, explicit reveal/hide, clipboard copy, and immediate rotation.
- **Discovery and binding:** unfiltered low-latency BLE scanning with the `neverForLocation` assertion because the gateway never derives physical location from scan results; case-sensitive `CRYSTAL-` local-name matching; advertisement/scan-response name priority with cached-name fallback; uppercase-MAC deduplication; and validation of the required CRYSTAL service and characteristics only after connection. One discovery operation has a 30-second overall deadline that includes scanner preparation, collection, and stop cleanup. Its inner 29-second collection window reserves cleanup time: only that inner timeout is a normal completion, while every overall deadline expiry is abnormal. Candidates are returned only after native close completes successfully. Active native close is caller-bounded with an interruptible worker; an already-cancelled discovery still makes one synchronous best-effort close. Neither JVM interruption nor the cancelled-context fallback can forcibly terminate Binder/native code that ignores interruption. Normal completion with zero candidates succeeds, while platform or cleanup failure is reported as `bluetooth_unavailable`. The UI shows scan progress, terminal failure and zero-candidate results, candidate selection and binding using the original discovery operation ID and opaque candidate ID, binding success/failure, and unbind only when no operation is active and physical release is confirmed.
- **Passive status:** explicit **Refresh status (no BLE)** plus binding, physical connection/generation, active operations, Ready revision, observation timestamp/basis, and last error. Passive refresh never scans, connects, reads, or writes BLE.
- **Device testing:** **Test connection (read only)** submits `recheck`; complete target/motor/feed input submits one `loadParameters`; **Smart Start** requires a confirmation dialog and the currently bound target's current Ready revision; **Stop grinder now** submits an independent, high-priority grinder Stop without confirmation, including during another operation.
- **Operation diagnostics:** current/recent operation ID, kind, state, phase, raw result, stable error code, detailed error, and Ready revision.
- **Passive diagnostic recording and export:** an app-private, default-off switch persists across restarts and stops new recording after at most 24 continuous hours. It records only evidence naturally produced by operations the user separately initiates; switch, status, clear, and export controls never run a diagnostic scan, environment probe, connection, GATT operation, or grinder action. Automatic expiry also closes the nonblocking record gate, so expired observations do not churn the worker queue. Recording uses one daemon worker and a bounded 256-entry queue; recording calls never wait for storage. Queue saturation, unavailable workers, interrupted/failed drains, and write failures leave a sticky `degraded` storage state that ordinary later success does not erase. Status and management operations use a bounded five-second drain barrier, and a successful Clear may reset the warning. Recording failure cannot change device-operation execution or terminal outcomes. Disabling retains events; separately confirmed clearing deletes retained events without changing the switch. Negative, Back, outside-touch, and Activity-stop dismissal all cancel a pending clear confirmation. Switch rendering cannot overwrite a user's choice or submit an opposite request while an enable/disable update is in flight. Retention is at most seven days or 10 MiB by whole-event eviction. Sequence recovery advances beyond retained and decoded-corrupt history without reusing sequence numbers; invalid timestamps, nonpositive next sequences, and duplicate sequences fail closed with static degraded messages. Operation durations use monotonic elapsed time, and recovered operations without an in-memory baseline omit elapsed time rather than using wall-clock timestamps. Export requires an explicit privacy warning and produces `manifest.json`, `summary.txt`, and sequence-ordered `events.jsonl` in a ZIP staged in app-private storage. **Save diagnostic ZIP** uses the system document picker; **Share diagnostic ZIP** uses a temporary read-only FileProvider grant that is revoked on Activity resume or completion/cancellation of the Save flow. Exports can contain nearby names, Bluetooth identifiers, RSSI, service UUIDs, advertisements, GATT values, and operation timing; current/rotated credentials, Authorization values, credential-shaped fields, and raw configuration/database contents are recursively excluded while numeric and Boolean JSON primitives retain their types. `FLAG_SECURE` does not protect an exported file.

HTTP acceptance (`202` or an idempotent `200`) is displayed as accepted work, not mechanical completion. Connection tests, parameter synchronization, Smart Start, and grinder Stop are reported as successful only after a terminal operation result. Parameter synchronization does not automatically start the grinder. Smart Start never silently resynchronizes parameters or replays a stale revision.

Only Activity-visible UI collection and polling are cancelled when the screen is hidden. Accepted operations continue in the service-owned runtime; on return, the UI reassociates by operation ID without resubmitting. **Stop grinder now** remains distinct from **Stop gateway service** and is not disabled by the presence of active work.

The token is generated with high entropy and stored only as AES/GCM ciphertext in app-private preferences, using a 256-bit key in Android Keystore. Rotation immediately revokes the previous token. The screen uses `FLAG_SECURE`. Clipboard contents are sensitive; copy the token only when needed. Do not put the token in logs, URLs, operation results, error text, shell commands, or process arguments.

### Listener exposure

The default listener is `127.0.0.1:18080`, reachable only from the same Android device. Enabling **Expose HTTP on LAN** changes the listener to `0.0.0.0:18080`; restart the service to apply the setting. The service section displays the actual listener returned by the started HTTP server and retains a visible startup error if binding fails. LAN exposure is never implicit. The current contract uses HTTP rather than TLS, so enable LAN exposure only on a network whose access controls you understand.

Every route except minimal `GET /health` requires `Authorization: Bearer <token>`. Health reports only contract version and process health; it does not prove binding, BLE connectivity, Ready state, or idle state.

## HTTP routes

| Method and path | Purpose |
| --- | --- |
| `GET /health` | Minimal unauthenticated process health |
| `GET /v1/status` | Passive status; never scans, connects, reads, or writes BLE |
| `POST /v1/operations` | Validate, durably persist, and accept a high-level operation |
| `GET /v1/operations/{operationId}` | Query an operation snapshot |
| `DELETE /v1/binding` | Clear local binding while no operation is active |
| `POST /v1/credential/rotate` | Rotate the Bearer token and revoke the old value |
| `GET /v1/diagnostics` | Read the passive-recording switch, automatic-stop time, storage state, and retention statistics without probing BLE health |
| `PUT /v1/diagnostics` | Persist and apply exactly one JSON Boolean `enabled` field; no device operation is created |
| `DELETE /v1/diagnostics/events` | Clear retained diagnostic events while preserving the recording switch |
| `GET /v1/diagnostics/export` | Explicitly download the diagnostic ZIP with `no-store`, `nosniff`, and a fixed safe attachment filename |

All four diagnostic routes require the same Bearer credential as device management. They do not create accepted operations or invoke BLE. Possession of the Gateway token therefore also authorizes diagnostic management and export; use LAN exposure only on an explicitly trusted network.

Write requests require `application/json`, strict known fields, and a body no larger than 16 KiB. The authoritative request and response schemas are in `../contract/openapi.yaml` and its referenced schema files.

## Tests and emulator safety

No test requires or may contact a real grinder. JVM tests use fakes or mocked Android GATT objects. UI JVM tests exercise the public `OperatorController`/`OperatorFacade` seam. API 36 instrumentation launches the real `MainActivity` with an androidTest-only `OperatorFacade` fake; the production APK contains only the runtime-backed facade and no fake-device switch.

Run the Gateway-owned generic Node HTTP client against a test-only fake assembled behind the real Android CIO HTTP server with:

```sh
./gradlew :core:gateway:testDebugUnitTest --tests '*GenericHttpClientFakeGatewayTest*'
```

The test reads `../contract/conformance/live_client.js`, supplies its generated credential through the child-process environment rather than arguments, and redacts credentials from diagnostics. It verifies discovery, binding, initial recheck, Parameter Loading, Smart Start, Stop, terminal states, a final read-only recheck, and safe device writes without loading any external client source.

For Android instrumentation, use only an emulator. First inspect the targets and confirm that the selected serial is an emulator:

```sh
"$ANDROID_HOME/platform-tools/adb" devices -l
export ANDROID_SERIAL=emulator-5554
"$ANDROID_HOME/platform-tools/adb" shell getprop ro.build.version.sdk
```

Do not continue if the selected target is a physical device. Use an API 36 emulator for the currently declared instrumentation coverage. Waking and unlocking it before the clipboard/UI test ensures the Activity has window focus:

```sh
"$ANDROID_HOME/platform-tools/adb" shell input keyevent KEYCODE_WAKEUP
"$ANDROID_HOME/platform-tools/adb" shell wm dismiss-keyguard
./gradlew :app:connectedDebugAndroidTest
```

Instrumentation coverage includes credentials, foreground-service lifecycle, Bluetooth manifest declarations, and real-Activity operator behavior through an androidTest-only facade. These tests do not scan for or connect to a peripheral. The standalone migration's final isolated run completed all **23/23** tests on the confirmed API 36 QEMU emulator; an initial export-UI timing failure passed alone and in the final full-suite rerun. No physical device was targeted. See `../docs/VERIFICATION.md` for the complete evidence and limits.

## Verification boundaries

JVM tests, lint, and local APK assembly do not validate Android radio behavior, grinder firmware, motor operation, or mechanical safety. They also do not prove every Android version or OEM implementation. Native Bluetooth close cannot be guaranteed to terminate when Binder/native code ignores interruption. Only checks actually executed are recorded as automated evidence.

For the stable 1.0.0 release, the maintainer manually reported on 2026-12-26 that a physical Android device running this app connected to a real Bochoy CRYSTAL and passed connection, status reading, start, stop, and parameter-adjustment checks without an observed exception. This was manual acceptance evidence, not instrumentation or automated hardware coverage. No exception occurred during the trial; dedicated disconnect/recovery scenarios were not thereby established. See `../docs/VERIFICATION.md` for the release record and `../docs/MIGRATION_VERIFICATION.md` for the earlier migration-specific evidence and limits.
