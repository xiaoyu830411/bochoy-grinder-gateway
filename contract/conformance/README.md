# Gateway Contract v1 conformance

## Purpose

The same high-level HTTP contract and device-safety expectations apply to the Android and Rust gateways. Any generic HTTP client can use this contract. Neither gateway exposes arbitrary GATT writes or emulates a grinder GATT peripheral.

## Inputs

- `../openapi.yaml` is the normative HTTP route and payload declaration.
- `../schemas/` contains JSON Schema 2020-12 documents shared by both implementations.
- `../vectors/http/` describes request identity, conflicts, operation acceptance, stop coalescing, restart handling and passive status.
- `../vectors/device/` describes strict protocol decoding, state admission, parameter writes, recovery, generation fencing and notification-driven grinding.
- `../vectors/http/diagnostics-*.json` describes passive diagnostic status, recording enable/disable, event clearing, strict update rejection, and credential-free ZIP export. Diagnostic management must not create an operation or increment any BLE counter.

Every vector has a unique `id`, `contractVersion: 1`, `given` or request setup, and `expected` results. Implementations may add implementation-specific setup in their own tests, but may not weaken a shared expectation.

## Required implementation adapters

Each gateway test suite must load these files directly rather than copying their values into unrelated constants.

The device adapter must support a scripted fake GATT transport with:

- ordered reads and two-byte unsigned big-endian values;
- malformed lengths and unknown raw states;
- successful, definitely-not-written, and unknown-after-device-applied writes;
- notifications, transport disconnects and replacement connection generations;
- controllable notification gaps and virtual time, proving bounded read-only fallback before start confirmation, after parameter adjustment, and after Stop while preserving zero periodic SYS reads after grinding is confirmed;
- a failed release with unknown physical outcome, proving that no new generation, connection, or write occurs before the old lease is resolved;
- counters for active SYS reads, write order and physical release.

`unknownAfterDeviceApplied` is mandatory for unknown-write scenarios. A response delay or ordinary write rejection alone does not prove this branch.

The HTTP adapter must support:

- durable operation inspection before and after a simulated restart;
- duplicate request identities and distinct client IDs, including an identical Smart Start retry after the current Ready revision has changed and an identical retry of an already-completed Stop;
- an operation paused before execution to prove pending supersession has zero writes;
- ordered terminal outcomes proving that a newer successful operation clears the previous `lastError` without replaying the failed operation;
- fake device state and notifications without a real peripheral;
- scan/connect/read/write counters for passive-status assertions;
- diagnostic recording status and event fixtures, operation-creation and BLE counters for every management request, and ZIP parsing that checks `manifest.json`, `summary.txt`, sequence-ordered schema-valid `events.jsonl`, and absence of current/historical credential canaries.

Test adapters are not production endpoints and must not create a second BLE owner.

## Generic live HTTP client

`live_client.js` is owned by this Contract and uses only Node.js built-ins. It directly drives health, discover, bind, initial Read-only Recheck, complete Parameter Loading, Smart Start, and Stop through HTTP, checks operation terminal states, then performs a final Read-only Recheck to establish a fresh idle observation and confirm the disconnected physical lease. The final recheck is necessary because a cancelled Smart Start can release last and clear the observation left by Stop. The client does not load or emulate an external host client, and its result is not evidence of host registration, projection, or lifecycle behavior.

The Rust and Android default tests supply an ephemeral loopback URL and generated test token to this client. A separately started client requires `BOCHOY_FAKE_DEVICE=1`, a loopback `BOCHOY_GATEWAY_URL`, and `BOCHOY_GATEWAY_TOKEN`. For the explicit Rust launcher, start this command from `rust/` and leave it running:

```sh
cargo test --locked --test generic_client_loopback external_fake_http_service -- --ignored --nocapture
```

After its readiness output appears, run this command from the project root in another process:

```sh
BOCHOY_FAKE_DEVICE=1 \
BOCHOY_GATEWAY_URL=http://127.0.0.1:18080 \
BOCHOY_GATEWAY_TOKEN=gateway-external-fake-test-token-0123456789 \
node contract/conformance/live_client.js
```

The launcher binds only `127.0.0.1:18080`, uses only its test fake transport and the synthetic token shown above, and stops with Ctrl-C. It is ignored by ordinary tests and adds no production fake-device option.

## Evidence rules

A vector counts for an implementation only when its test runner actually reads and asserts it. Emulator, JVM, Rust, and generic HTTP client tests do not prove real CRYSTAL radio, firmware, motor, or mechanical behavior. Real-device testing requires separate explicit authorization and the user present.
