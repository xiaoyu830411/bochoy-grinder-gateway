# Bochoy Gateway for Rust

`bochoy-gateway` is a single-process, single-grinder gateway for the Bochoy CRYSTAL protocol. It owns the BLE connection, persists high-level operations, exposes the shared authenticated HTTP contract, serves an embedded same-origin operator interface, and provides a thin command-line client. Neither the CLI nor the web interface opens a second BLE control path: every device/operation command other than `serve` and local `config init` goes through HTTP.

## Safety and verification boundary

- The service supports only the high-level operations declared in `../contract/openapi.yaml`; it is not an arbitrary GATT proxy.
- Parameter changes require a fresh strict read and use the complete `TF_ANGLE -> BOOT5 -> MT_RPM -> XD_RPM` sequence. A zero-write operation is used only when the current device values already match.
- Smart Start keeps the physical lease until a real idle notification or bounded disconnect recovery establishes the result. HTTP 202 means durable acceptance, not mechanical completion.
- Stop has priority, but unknown or stale device state never authorizes a blind BOOT4 write. A write whose result is unknown is never replayed automatically.
- If initialization fails after a physical connection was established, cleanup failure retains that exact peripheral behind a release fence. A replacement connection generation is not allowed until release of the unresolved peripheral has been confirmed.
- Automated tests use fake transports. Compiling the production `btleplug` adapter does not validate radio, firmware, motor, or mechanical behavior. No real grinder is contacted by the test suite.
- Release packages target Apple Silicon macOS, x86-64 Windows, and x86-64 Linux. Native automated tests and non-BLE smoke checks establish build and test results only; real-device behavior on each operating system must be separately executed and recorded in `../docs/VERIFICATION.md`.

## Prerequisites and build

Use current stable Rust. The crate uses edition 2021 and has a minimum declared Rust version of 1.85; the recorded verification environment is newer. From the standalone project root:

```sh
cd rust
cargo +stable build --locked
cargo +stable test --locked
```

The executable is `target/debug/bochoy-gateway`. For an optimized binary:

```sh
cargo +stable build --locked --release
```

`Cargo.lock` is checked in. `rusqlite` builds its bundled SQLite dependency and `reqwest` uses rustls.

## Configuration

Initialize a per-user configuration once:

```sh
bochoy-gateway config init
```

Defaults:

- HTTP base URL: `http://127.0.0.1:18080`
- Listen address: `127.0.0.1:18080`
- Config path: `$HOME/.config/bochoy-gateway/config.json` on macOS/Unix, `%APPDATA%\bochoy-gateway\config.json` on Windows
- SQLite database: `gateway.sqlite` beside the config file
- `clientId`: a generated UUID persisted in the config
- Bearer token: 32 random bytes encoded as 64 hexadecimal characters

On Unix, `config init` creates a new config with mode `0600` and refuses to overwrite an existing file. Normal config-init JSON output includes the path, base URL, and client ID, but never prints the token. The token is stored in the restricted config file for local clients and external HTTP client setup to provision explicitly.

Supported overrides:

- `--config <path>` or `BOCHOY_GATEWAY_CONFIG`: select another config file.
- `--base-url <url>` or `BOCHOY_GATEWAY_BASE_URL`: override the client destination.
- `BOCHOY_GATEWAY_TOKEN`: supply the Bearer token without putting it in command arguments. When this variable is set, HTTP token rotation is rejected because the environment is managed outside the service.

To use a non-loopback listen address, both the stored configuration and command must explicitly allow it:

```sh
bochoy-gateway config init --listen 0.0.0.0:18080 --allow-remote
bochoy-gateway serve --allow-remote
```

Plain HTTP is intended for loopback or a deliberately trusted LAN. Use an external TLS reverse proxy for an untrusted network. The Bearer token must not be placed in logs, shell arguments, or ordinary JSON output.

## Run the service

```sh
bochoy-gateway serve
```

The listener is bound before recovery or the device executor starts. A port conflict therefore does not trigger a scan, connection, read, write, or database recovery. Persistent operations are committed before HTTP acceptance. Stop the HTTP server with Ctrl-C. Shutdown stops new operation acceptance, terminates and joins the device executor, preserves nonterminal operations and write-intent records for restart recovery, and attempts to disconnect an available physical lease. A failed release returns `release_unconfirmed` rather than reporting successful ownership release; the unresolved lease remains fenced against ordinary I/O and replacement generations.

Routes are exactly:

- `GET /` — unauthenticated, embedded operator interface HTML; contains no credential or device data.
- `GET /ui.js` — unauthenticated, embedded operator interface browser script.
- `GET /ui.css` — unauthenticated, embedded operator interface stylesheet.
- `GET /health` — unauthenticated minimal process health only.
- `GET /v1/status` — passive; never scans or accesses BLE.
- `POST /v1/operations` — accepts `discover`, `bind`, `loadParameters`, `smartStart`, `stop`, or `recheck`.
- `GET /v1/operations/{id}` — returns the stored operation snapshot.
- `DELETE /v1/binding` — clears the binding only when no operation is active; never writes to the grinder.
- `POST /v1/credential/rotate` — immediately revokes the old token and returns the new token in this dedicated response.
- `GET /v1/diagnostics` — returns only the diagnostic recording switch, automatic-stop deadline, storage state, and retained-event statistics; performs no BLE or environment probe.
- `PUT /v1/diagnostics` — accepts exactly `{"enabled":true}` or `{"enabled":false}` and persists the switch immediately.
- `DELETE /v1/diagnostics/events` — clears retained events while preserving the recording switch.
- `GET /v1/diagnostics/export` — returns a local ZIP snapshot as `application/zip` with `Cache-Control: no-store` and `X-Content-Type-Options: nosniff`.

All `/v1` routes require `Authorization: Bearer <token>`; the public static assets do not relax that API boundary. Operation creation requires `application/json` and a body no larger than 16 KiB. The UI routes are same-origin GET assets with `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, and a Content Security Policy limited to same-origin scripts, styles, and connections. There is no CORS header, cookie login, WebSocket, SPA fallback, separate frontend process, or additional device-control route.

## Bounded discovery and source adapters

Discovery has one 30-second overall deadline covering adapter enumeration, scan start, the collection window, stop cleanup, peripheral enumeration, and property reads. Available adapters are scanned concurrently with no advertised-Service-UUID filter. A candidate's platform-available local name must begin with case-sensitive `CRYSTAL-`; unnamed or differently cased devices are rejected without excluding devices for low RSSI, missing manufacturer data, or missing advertised service UUIDs. Required service and characteristic validation still occurs after connection.

Candidates retain their source adapter internally, and bind rediscovery uses that adapter plus the opaque platform device ID. Existing bindings without an adapter source remain readable, but rediscovery must resolve exactly one matching platform ID across adapters; an ambiguous legacy match fails instead of selecting randomly. Zero candidates after normal cleanup is a successful empty discovery. Timeout, permission, adapter, and platform failures produce the existing `bluetooth_unavailable` operation error rather than an unbounded scan.

## Embedded operator interface

After starting the service with the default loopback configuration, open `http://127.0.0.1:18080/` in a browser. Obtain the existing Bearer token out of band from the restricted gateway configuration; it is never embedded in the HTML, JavaScript, or stylesheet. Paste it into the password field and select **Unlock**. Do not put the token in the URL, shell arguments, or logs.

The token is stored only under `bochoy.gateway.token` in the current tab's `sessionStorage`. A refresh in that tab can restore it; the browser removes it when the tab is closed. **Log out and clear** immediately removes the stored and in-memory credential, clears the token input and rendered device/operation data, invalidates in-flight responses, and clears polling timers. The interface does not use `localStorage`. Static assets and the operator interface do not print or display the token, and API error text is redacted before rendering as a defense in depth measure.

Opening the page performs no scan, connection, or other device operation. Unlocking (or restoring an unlocked tab) starts only passive `GET /v1/status` requests. Passive status shows the binding, physical connection and generation, active operations, current Ready revision and complete parameters, observation values and timestamp, observation basis (`liveNotification`, `activeRead`, `lastKnown`, or `none`), and the latest error. It never triggers BLE access.

All controls use the existing Gateway Contract v1 and have no additional permissions or BLE path:

- **Scan for grinders** submits `discover` only when clicked, then polls the returned operation ID. It displays operation state, phase, result, and error. A terminal success can display zero candidates; an HTTP 200/202 acceptance alone is not a successful scan.
- **Bind selected candidate** uses the opaque `candidateId` together with its original `discoveryOperationId`. It never constructs a binding from a display name or platform address. **Unbind** uses `DELETE /v1/binding`; conflict and release errors remain visible.
- **Run read-only recheck** submits `recheck` without parameter-write intent. The terminal operation displays the strict SYS/SERVO/MT/XD observation and completed phase; acceptance does not mean that the connection check succeeded.
- **Synchronize parameters** requires complete integer target, motor, and feed values in the ranges documented below. It submits one `loadParameters` operation and displays its terminal Ready revision. It never starts the grinder automatically.
- **Smart Start with current Ready** is rejected without a Ready revision in the latest passive status. The confirmation dialog names the bound device and revision. Confirmation submits `smartStart` with that current revision only; the page never implicitly synchronizes parameters or replays a stale start. The operation remains active until the gateway reports the real terminal grind result.
- **STOP GRINDER** is independent of ordinary operation polling, requires no confirmation, and remains clickable during other operations or polling failures. It submits high-priority `stop` and displays its own operation and terminal result. This software command does not stop the gateway service and is not a substitute for disconnecting power or using a mechanical emergency stop.
- The **Diagnostics** section explicitly refreshes recording status, enables or disables recording, downloads a ZIP, and clears retained events only after a separate confirmation. Every request uses the in-memory Bearer credential in the Authorization header. Download uses authenticated `fetch`, creates a browser object URL only for the returned ZIP, and revokes it after starting the save; the token never enters a URL. Logout clears diagnostics output and invalidates late diagnostics responses just as it does device responses. There is no diagnostic scan, environment-test, automatic-upload, or “run diagnostics” control.

Each new user intent receives a new `clientRequestId`. One retry of an uncertain HTTP submission reuses the identical request body and identity; operation polling always uses the original operation ID. Active operations poll every 500 ms and idle passive status every 2 seconds. Passive status and operation queries share a non-overlapping query gate; Stop submission remains independent. Hiding or leaving the page clears its timers. When a hidden page becomes visible, retained nonterminal operation IDs resume detailed polling with at most one timer per channel; terminal results, logout, and page exit clear those retained IDs. A logout does not cancel an HTTP request already accepted by the browser or gateway, but generation checks prevent its late response from restoring cleared UI state. Dynamic API values are rendered with `textContent`, and all assets are embedded with no external dependency.

Plain HTTP remains limited to loopback or a deliberately trusted LAN. A confirmation dialog does not replace Bearer authentication or the gateway's fresh device-state checks. The fake-DOM tests verify browser logic, not real browser layout, operating-system Bluetooth behavior, or physical grinder safety.

## CLI workflow

All command results are JSON on stdout; diagnostics go to stderr. The global `--json` flag is accepted for automation consistency. Operation commands return the accepted operation immediately unless `--wait` is present.

### Discover and bind one grinder

```sh
bochoy-gateway devices scan --json
bochoy-gateway operation <discover-operation-id> --wait 30 --json
```

The completed discover operation contains opaque `candidateId` values. A candidate is valid only with its originating successful discovery operation; the client never supplies a platform address directly.

```sh
bochoy-gateway devices select \
  --discovery <discover-operation-id> \
  --candidate <candidate-id> --json
bochoy-gateway devices show --json
```

The service persists one binding. To change devices, clear the binding while no operation is active through `DELETE /v1/binding`, then discover and select again.

### Verify parameters and start

`load` requires all three values. Ranges are grind `0..=1500`, motor `0..=1500`, and feed `0..=150`:

```sh
bochoy-gateway load --grind 830 --motor 1200 --feed 100 --wait 30 --json
```

A successful load returns a `parametersRevision`. This identifies a complete parameter snapshot that was verified against the physical device. Start must reference that revision; the service still performs a fresh full preflight before BOOT3.

```sh
bochoy-gateway start --parameters-revision <revision> --json
bochoy-gateway operation <start-operation-id> --wait 300 --json
```

A started operation remains active until grinding actually reaches known idle. A write acknowledgement or the first active notification is not a successful terminal result.

### Recheck and stop

```sh
bochoy-gateway recheck --json
bochoy-gateway recheck --grind 830 --motor 1200 --feed 100 --wait 30 --json
bochoy-gateway stop --wait 30 --json
bochoy-gateway status --json
bochoy-gateway operation <operation-id> --json
```

Recheck is read-only. With complete expected parameters it can create a new Ready revision only after a matching idle read. Stop requests coalesce across clients while a stop is active. Retrying an already completed stop returns the original operation without replaying it or cancelling later work.

### Wait behavior

Every operation command and `operation` accepts `--wait [seconds]`; omitting the value uses 60 seconds:

```sh
bochoy-gateway stop --wait --json
bochoy-gateway operation <operation-id> --wait 10 --json
```

A wait timeout exits only the CLI. It does not cancel the accepted operation and never sends a DELETE request. Query the same operation later to observe its durable outcome.

### Manage and export diagnostics

```sh
bochoy-gateway diagnostics status --json
bochoy-gateway diagnostics enable --json
bochoy-gateway diagnostics disable --json
bochoy-gateway diagnostics export --output <new-file.zip> --json
bochoy-gateway diagnostics clear --yes --json
```

These commands are thin clients of the same authenticated HTTP service; they do not open a local BLE or database path. Status and update commands print only the diagnostics status object. `clear` without `--yes` exits 2 before making any HTTP request. Export requires a target that does not already exist, writes and syncs a private temporary file, and commits it with a no-replacement hard link. An existing target is rejected before HTTP and is never truncated. Successful export output contains only the output path and byte count, never event content or the token.

### Rotate the credential

```sh
bochoy-gateway token rotate --json
```

The service writes the new token to its file-backed configuration before switching the in-memory credential, then returns `{"token":"..."}`. This is the only normal JSON response that contains a token. Update all HTTP clients immediately. Rotation is unavailable when `BOCHOY_GATEWAY_TOKEN` supplies the service credential.

## Stable exit codes

| Code | Meaning |
|---:|---|
| 0 | Success, or an operation durably accepted/coalesced |
| 2 | CLI usage or configuration/request error |
| 3 | Authentication failed |
| 4 | Operation, identity, binding, or Ready-revision conflict |
| 5 | HTTP service/network or Bluetooth service unavailable |
| 6 | Accepted operation later failed, was cancelled/superseded, or has an unconfirmed result |
| 7 | Client-side `--wait` timeout; the operation remains accepted |

## Persistence and recovery

The SQLite database stores operations, request identities, discovery candidates, the single binding, the current Ready revision, write intent, and grind confirmation. The latest 100 terminal operations are retained; all unresolved operations are retained regardless of age.

At restart, work with no registered write intent is cancelled as `not_executed_requires_retry`. Work with write intent is recovered by reads only. A previously confirmed grind can complete from a real idle read without another BOOT3. Unknown writes are never replayed. The newest terminal operation supplies `status.lastError`; a newer successful operation clears an older failure so clients can recover from the new observation.

## Diagnostic recording and retention

Diagnostic recording is default-off and purely passive. Enabling, disabling, querying status, clearing, and exporting never create an Accepted Operation and never scan, connect, inspect adapters, read GATT, or write to a grinder. Once enabled, the gateway records only evidence naturally produced by operations requested through the ordinary controls: operation correlation and terminal phase, adapter/scan outcomes, bounded candidate and nearby-device observations, connections, GATT values, notifications, release, and recovery. Repeated nonmatching platform IDs are aggregated rather than logged once per advertisement.

The `diagnostics` directory beside `gateway.sqlite` contains `state.json` and `events.jsonl`. On Unix the directory is mode `0700` and files are `0600`. The enabled state and automatic-stop deadline survive service restart. Recording stops after a continuous 24-hour window; disabling or automatic expiry preserves existing events. Retention removes the oldest complete events after seven days or when JSONL exceeds 10 MiB. Sequence numbers are persisted across clear and restart, and an interrupted invalid JSONL tail is repaired before the next append.

Device code writes through a bounded, best-effort asynchronous sink. Full queues, storage errors, and cleanup failures cannot alter write order, operation outcome, or recovery. `storageState: degraded` and a cleaned `storageError` expose retention risk. Failure to persist the switch itself returns `persistence_unavailable` and leaves the prior switch unchanged.

Exports contain exactly `manifest.json`, `summary.txt`, and sequence-sorted `events.jsonl`. Structured allowlisted fields are sanitized again to remove credential-shaped keys, current and rotated token values, and inline Bearer values. Nearby-device names, platform identifiers, RSSI, and bounded advertisement/GATT bytes are intentionally retained as privacy-sensitive troubleshooting data; export is never uploaded automatically and should be shared only with a trusted recipient.

## Development checks

```sh
node --test tests/web_ui.js
cargo +stable fmt --all -- --check
cargo +stable clippy --locked --all-targets -- -D warnings
cargo +stable test --locked
cargo +stable test --locked --test generic_client_loopback
cargo +stable build --locked --release
```

The `web_ui_contract` Cargo integration target executes `node --test tests/web_ui.js`. Node.js is therefore required for the complete Cargo test suite; a missing Node executable or any failing Node test fails Cargo rather than being skipped. The browser suite uses dependency-free fake DOM, fetch, timers, confirmation dialogs, object URLs, and `sessionStorage`. It covers credential lifecycle, passive status, discovery/binding/unbinding, read-only recheck, complete parameter validation, Ready-revision Smart Start confirmation, independent Stop, serial polling, safe retry identity, timer cleanup, diagnostics status/switches/clear, authenticated ZIP download, and late-response invalidation.

The `generic_client_loopback` test requires Node.js with built-in `fetch`. It spawns the Gateway-owned `../contract/conformance/live_client.js` against an injected Rust service over loopback TCP, using a fake transport that exists only in the integration test. The production binary has no fake-hardware switch. The scenario covers discovery, binding, initial read-only recheck, the 830→831 zero-write tolerance path, Smart Start, exactly one high-level Stop, terminal operation states, and a final read-only recheck that establishes an idle observation without adding device writes. A separately invoked, ignored test in the same target provides the documented external fake HTTP service; ordinary tests neither start nor depend on it.

Tests directly load all shared JSON vectors from `../contract/vectors/`. See `../docs/VERIFICATION.md` for current stable-release checks and `../docs/MIGRATION_VERIFICATION.md` for the earlier standalone migration record and explicit unverified platforms.
