# Bochoy Grinder Gateway

[简体中文](README.zh-CN.md) · [Repository](https://github.com/xiaoyu830411/bochoy-grinder-gateway) · [Stable 1.0.0 release](https://github.com/xiaoyu830411/bochoy-grinder-gateway/releases/tag/bochoy-grinder-gateway-stable-1.0.0)

Bochoy Grinder Gateway is a standalone, single-grinder Bluetooth-to-HTTP gateway for the Bochoy CRYSTAL. It owns the physical BLE connection and exposes high-level operations through one authenticated, versioned HTTP contract. It is not tied to a particular host application or client package.

The project contains:

- `contract/`: the authoritative OpenAPI 1.1.0 document, wire `contractVersion: 1` JSON Schemas, HTTP/device vectors, a generic conformance client, and contract tests.
- `rust/`: the `bochoy-gateway` service, CLI, embedded operator UI, SQLite persistence, diagnostics, and native `btleplug` adapter.
- `android/`: an Android API 26+ application, foreground service, on-device operator UI, and native Android BLE adapter. Its application ID is `com.yanglinkui.bochoy.grinder.gateway`.
- `tools/release/`: Android third-party-notice inputs, generator tests, and release-metadata tests; it is not a joint application/client release builder.
- `.github/workflows/build-release.yml`: manually triggered native Windows and Linux test/build/package jobs.

No external client checkout is required to build or test this project.

## Stable 1.0.0

The public release name and Git tag are `bochoy-grinder-gateway-stable-1.0.0`. Versions used by individual components are intentionally distinct:

| Item | Value |
| --- | --- |
| Rust package and CLI | `1.0.0` |
| Android `versionName` | `1.0.0` |
| Android `versionCode` | `2` |
| OpenAPI document | `1.1.0` |
| Wire `contractVersion` | `1` |

The stable public interface is the authenticated HTTP contract defined by `contract/openapi.yaml` and its schemas. Internal Rust and Android APIs are not stable library interfaces. The OpenAPI document and wire contract have their own compatibility sequence and do not need to equal the application release version.

The GitHub Release provides source archives, a signed Android APK, and these native Rust packages:

- `bochoy-grinder-gateway-1.0.0-android.apk` — Android API 26+, `versionName` `1.0.0`, `versionCode` `2`;
- `bochoy-gateway-1.0.0-aarch64-apple-darwin.tar.gz` — Apple Silicon macOS;
- `bochoy-gateway-1.0.0-x86_64-unknown-linux-gnu.tar.gz` — x86-64 Linux with glibc and D-Bus;
- `bochoy-gateway-1.0.0-x86_64-pc-windows-msvc.zip` — x86-64 Windows using MSVC;
- `SHA256SUMS` — SHA-256 hashes for the Android APK and three native packages.

Linux also needs BlueZ, `libdbus-1.so.3`, a working Bluetooth adapter, and suitable D-Bus/Bluetooth permissions. Windows may require the Microsoft Visual C++ runtime. These are native builds, not universal static binaries. No ARM Windows or ARM Linux package is included.

The Android APK is signed with a newly created long-term release identity; its certificate SHA-256 fingerprint is recorded in the release notes. The private key and password are not included in Git or the release assets. Future updates must use the same signing identity. A differently signed Debug installation must normally be uninstalled before installing this APK, which removes app-local state and requires reconfiguration.

## Safety boundary

The gateway deliberately exposes no arbitrary GATT write proxy. Its high-level operations are `discover`, `bind`, `loadParameters`, `smartStart`, `stop`, and `recheck`.

- HTTP `202` means durable operation acceptance, not mechanical completion. Query the returned operation for its terminal result.
- Parameter Loading requires complete target/motor/feed values and fresh readback. Smart Start requires the current Ready revision and fresh idle/parameter checks.
- Stop bypasses ordinary queues but never authorizes a blind BOOT4 write from unknown or stale state. Unknown write outcomes are recovered read-only rather than replayed.
- The default listener is `127.0.0.1:18080`. Plain HTTP is for loopback or a deliberately trusted LAN; use an appropriate TLS reverse proxy for an untrusted network.
- Keep bearer tokens out of URLs, logs, shell arguments, source files, and ordinary JSON output. A software Stop is not a replacement for disconnecting power or using a mechanical emergency stop.

Ordinary automated tests use fake transports, mocked platform objects, or local HTTP fixtures. They do not contact a real grinder.

## Prerequisites

For prebuilt Rust packages, only the target operating system and its Bluetooth runtime requirements are needed. To build and test from source:

- Python 3 with PyYAML and `jsonschema` for contract and schema tests;
- stable Rust 1.85 or newer, with `rustfmt` and Clippy for all Rust checks;
- Node.js with built-in `fetch` for the browser suite and generic HTTP conformance client;
- JDK 17 and Android SDK API 36 for Android tests, lint, and assembly; the Gradle Wrapper and its JAR are included;
- on Linux, a C compiler, `pkg-config`, and the D-Bus development package (`libdbus-1-dev` on Debian/Ubuntu).

## Run the Rust service

### From a release package

Unpack the package for your platform, optionally verify it against `SHA256SUMS`, and run these commands from the extracted directory:

```sh
./bochoy-gateway --version
./bochoy-gateway config init
./bochoy-gateway serve
```

On Windows, use `bochoy-gateway.exe` or `.\bochoy-gateway.exe` from the extracted directory. The expected version output is `bochoy-gateway 1.0.0`.

Binary archives are intentionally minimal and contain only the executable, `LICENSE`, and the two README files. Project-relative links work from a source checkout; when using an extracted binary package, open the other linked files through the repository URL above.

### From source

From `rust/`, initialize a per-user configuration once and then start the service:

```sh
cargo run --locked -- config init
cargo run --locked -- serve
```

The default URL is `http://127.0.0.1:18080`. The generated bearer token is stored in the restricted gateway configuration and must be provisioned to each HTTP client out of band. The embedded operator UI is available at `/`; the CLI and UI use the same authenticated HTTP contract as external clients.

See `rust/README.md` for listener exposure, all CLI workflows, persistence, diagnostics, and credential rotation.

## Build and use Android

Set `JAVA_HOME` to a JDK 17 installation and `ANDROID_HOME` to the local Android SDK, then from `android/` run:

```sh
./gradlew :core:ble:testDebugUnitTest :core:gateway:testDebugUnitTest \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
./gradlew :core:ble:testReleaseUnitTest :core:gateway:testReleaseUnitTest \
  :app:testReleaseUnitTest :app:assembleRelease
```

The debug APK is generated at `app/build/outputs/apk/debug/app-debug.apk` and is a development artifact. Gradle's release assembly remains unsigned by default; the published APK is aligned and signed separately with the maintainer's local release identity. See `android/README.md` for installation, permissions, foreground-service operation, listener exposure, and the on-device operator workflow, and `docs/VERIFICATION.md` for the public certificate fingerprint and signing evidence. Never commit signing material.

## Build and test everything

From the project root:

```sh
python3 -m unittest discover -s contract/test -p '*_test.py' -v
python3 -m unittest discover -s tools/release -p 'test_*.py' -v

cargo fmt --manifest-path rust/Cargo.toml --all -- --check
cargo clippy --manifest-path rust/Cargo.toml --locked --all-targets -- -D warnings
cargo test --manifest-path rust/Cargo.toml --locked
cargo build --manifest-path rust/Cargo.toml --locked --release
```

Run both Android invocations from the previous section as well. The complete Cargo test suite invokes the browser Node suite. The native Windows/Linux workflow additionally installs platform dependencies, runs formatting, strict Clippy, all tests, an optimized build, `--version`, `--help`, and a temporary non-BLE `config init` smoke check before uploading an archive. It does not start `serve`, because a hosted runner without Bluetooth can legitimately fail adapter initialization.

## Generic HTTP conformance client

`contract/conformance/live_client.js` is a gateway-owned, dependency-free Node.js client. Given a loopback URL and test token, it validates health and wire version, performs discover/bind, establishes Ready parameters with a read-only recheck, loads complete parameters, attempts Smart Start, sends one explicit Stop, observes terminal states, and performs a final read-only recheck. Its evidence concerns the gateway HTTP/device contract only.

For explicit black-box testing, the Rust test target contains an ignored launcher that uses only fake transport and binds `127.0.0.1:18080`. From `rust/`:

```sh
cargo test --locked --test generic_client_loopback external_fake_http_service -- --ignored --nocapture
```

After its readiness lines appear, run this in a separate process from the project root:

```sh
BOCHOY_FAKE_DEVICE=1 \
BOCHOY_GATEWAY_URL=http://127.0.0.1:18080 \
BOCHOY_GATEWAY_TOKEN=gateway-external-fake-test-token-0123456789 \
node contract/conformance/live_client.js
```

The printed URL and token are synthetic test values, not production credentials. Stop the launcher with Ctrl-C. Ordinary tests never start it, and the production binary has no fake-device switch.

## Secondary development with AI tools

Read `CONTEXT.md` for domain terminology and `CLAUDE.md` for the project's non-negotiable engineering rules. Reusable prompts for coding assistants are available in two languages:

- [English AI development prompt](docs/AI_DEVELOPMENT_PROMPT.md)
- [中文 AI 二次开发提示词](docs/AI_DEVELOPMENT_PROMPT.zh-CN.md)

`AGENTS.md` provides a short repository-level entry point for compatible coding agents. Every feature or bug fix must follow strict Red-Green-Refactor: first write an automated test and observe the expected failure, then make the minimal implementation pass, and finally refactor without changing behavior. Synchronize the English and Chinese documentation when behavior or usage changes. AI output requires human review and never implies permission to commit, push, tag, publish, sign, or operate physical hardware.

## Verification and limitations

`docs/VERIFICATION.md` records current release checks, earlier standalone-migration evidence, explicit failures, and unexecuted checks. Native compilation and fake-transport tests do not prove real radio, firmware, motor, or mechanical behavior.

On 2026-12-26, the maintainer manually used the Android app on a physical Android device with a real Bochoy CRYSTAL. Connection, status reading, start, stop, and parameter adjustment passed without an observed exception. This is maintainer-reported manual evidence, not an automated test or a claim that dedicated disconnect/recovery scenarios were exercised.

Rust real-grinder behavior, Windows/Linux real Bluetooth behavior, every Android version/OEM lifecycle, and real-browser layout/accessibility/networking remain outside that manual result. The signed APK was not installed or run on a physical device; signature, metadata, and alignment checks do not extend the earlier manual Android trial to this exact package. No release artifact should be described as proven safe or validated on hardware that was not actually tested.

## Notices and license

The root, Contract, and Android first-party MIT licenses use:

```text
Copyright (c) 2026 bochoy-grinder-gateway
```

Third-party dependency notices and the reference Bochoy Grinder Android copyright are preserved in `android/THIRD_PARTY_NOTICES.md` and `tools/release/license_texts/`; they are not reassigned to this project. See `LICENSE` for the full MIT license text.
