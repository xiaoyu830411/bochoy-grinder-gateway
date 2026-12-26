# Bochoy Grinder Gateway Domain Context

This document defines the domain language for the standalone Bochoy Grinder Gateway project. It applies to the authoritative Contract, the Rust and Android implementations, their operator interfaces, and generic HTTP clients. It has no external context-map or client-source dependency.

## Grinder and parameter language

**Bochoy Grinder**:
A physical CRYSTAL BLE grinder controlled through a Bluetooth Gateway. Behavior demonstrated by the real-device-tested Bochoy iOS app is the preferred reference when device-protocol sources conflict.
_Avoid_: Bochoy Grinder Emulator, generic simulated grinder

**Real-device Behavior**:
Observable grinder behavior established by the real-device-tested Bochoy iOS implementation or another explicit hardware record. It does not include unsupported assumptions inferred from an emulator.
_Avoid_: Simulation Assumption

**Simulation Assumption**:
A deliberate emulator or fake-transport behavior used as test input where Real-device Behavior is not established. It is never evidence of physical grinder behavior.
_Avoid_: protocol requirement, Real-device Behavior

**Grind Parameters**:
The complete device-native parameter set used for Parameter Loading: Target Grind Setting, Motor Setting, and Feed Setting. Feed Setting is required, not optional metadata.
_Avoid_: grind-setting-only parameters, physical-unit recipe

**Target Grind Setting**:
The requested grind-setting integer in the range 0–1500, distinct from the grinder's reported Current Grind Setting.
_Avoid_: Current Grind Setting, applied mechanical position

**Current Grind Setting**:
The grind-setting integer reported by SERVO_ANGLE. It is a device-register observation, not proof of an applied mechanical position.
_Avoid_: Target Grind Setting, measured burr position

**Motor Setting**:
The device-native motor-register integer in the range 0–1500. It is not a measured burr speed or a value with assumed physical rpm units.
_Avoid_: measured RPM, motor speed

**Feed Setting**:
The device-native feed-register integer in the range 0–150, represented by XD_RPM and loaded as part of Grind Parameters. Its mechanical meaning and physical unit are unspecified; it is not a dose weight.
_Avoid_: Feed RPM, feed rate, reference dose, optional parameter

**Parameter Loading**:
An explicit operation that applies and verifies a complete Grind Parameters snapshot. It is distinct from Smart Start and never itself authorizes grinding.
_Avoid_: Save, Start, grind-setting-only synchronization

**Parameter Adjustment**:
Device activity caused by applying a Target Grind Setting during Parameter Loading. It is not a Grind Session and must not be reported as ordinary grinding merely because SYS_STATE is 1.
_Avoid_: Grind Session, ordinary device busy state

**Parameter Revision**:
The Gateway's identifier for one complete Grind Parameters snapshot established by successful Parameter Loading or a matching zero-write Read-only Recheck. Smart Start must reference the intended revision; stale or mismatched revisions require explicit Parameter Loading rather than implicit synchronization.
_Avoid_: grind-setting-only version, permission to start without fresh checks, revision created from requested values without readback

## Observation and operation language

**Ready**:
A stable complete parameter snapshot verified against fresh device readback. It may be established by successful Parameter Loading, including a zero-write already-in-place result, or by a Read-only Recheck that proves the complete expected snapshot and Known Idle without writing. Smart Start requires Ready, a matching intended Parameter Revision, a fresh Known Idle check, and a fresh read-only comparison of all three Grind Parameters after reacquiring the physical connection. It never implicitly synchronizes parameters or treats an HTTP or GATT write acknowledgement as readiness. A mismatch requires explicit Parameter Loading.
_Avoid_: Connected, write acknowledged, mechanically proven position, unverified default parameters

**Known Idle**:
A fresh Gateway observation established only by a valid SYS_STATE value of 0. A cached connection flag, unknown value, malformed value, HTTP success, or write acknowledgement is not Known Idle.
_Avoid_: Connected, assumed idle, motor-stopped proof

**Smart Start**:
The Gateway's confirmed startup operation, executed with BOOT_SIGN=3 after readiness and fresh-idle checks. Manual and timed startup modes are not implicit substitutes, and Parameter Loading never automatically starts grinding.
_Avoid_: Manual Start, Timed Start, automatic startup after Parameter Loading

**Grind Session**:
A device run initiated by an explicit Smart Start and kept as one operation from startup through real completion at Known Idle. While the active connection is healthy, state changes come from device notifications rather than periodic active SYS reads; disconnects, uncertain writes, and explicit rechecks use bounded read-only recovery. An HTTP or GATT command acknowledgement alone does not establish or complete a Grind Session.
_Avoid_: Parameter Adjustment, timed command lease, immediate release after BOOT3 or SYS1, periodic active-grind polling

**Unknown Write Result**:
A write that may have reached the grinder but whose response was lost, delayed, or failed. Neither an HTTP client nor the Gateway may replay it automatically; subsequent recovery observes device state and parameters without rewriting.
_Avoid_: definitely not written, successful write, safe automatic retry

**Read-only Recheck**:
A Gateway operation that obtains fresh device state and parameter observations for initial inspection, explicit refresh, or recovery after an uncertain command result. It never starts, stops, applies, or rewrites parameters.
_Avoid_: automatic command replay, resynchronization, HTTP-status-only inspection

**Device Activity of Unknown Origin**:
A freshly observed SYS_STATE=1 that cannot be attributed to this Gateway's Smart Start or Parameter Adjustment, such as activity caused by a physical button or another app. It is neither a confirmed Grind Session nor idle, but remains eligible for explicit Stop under the normal state checks.
_Avoid_: confirmed client-initiated grinding, Known Idle, inferred session history

**Accepted Operation**:
A validated high-level request that the Gateway has durably identified and accepted for serialized execution. Acceptance is distinct from completion and never by itself proves a parameter adjustment, startup, stop, or mechanical result. Outcomes remain queryable after acceptance.
_Avoid_: successful operation, completed mechanical action

**Client Request Identity**:
A client-supplied identity that lets the Gateway return the original Accepted Operation instead of creating a duplicate after a repeated request. It does not authorize automatic replay after an Unknown Write Result.
_Avoid_: permission to retry a write, ownership required for Stop

**Observation Freshness**:
The requirement that operation admission and mechanical results use newly obtained, strictly decoded device data from the current connection generation. A live notification subscription remains current without an arbitrary age timeout. A completed operation may leave a last-known display result after release, but that result never authorizes another operation. Unexpected disconnect, subscription loss, recovery exhaustion, or Gateway unavailability invalidates the display until a new observation. A requested parameter is not a device observation.
_Avoid_: HTTP health as readiness, cached state as operation evidence, requested value as readback, cross-generation verification, arbitrary display-expiry timer

## Gateway ownership and safety language

**Bluetooth Gateway**:
An independent HTTP service that owns the physical grinder's BLE connection on behalf of clients. Its Android and Rust implementations follow the same Gateway Contract, serialize client operations, apply device checks, and release the physical connection at operation completion. Neither implementation emulates the grinder's BLE GATT services.
_Avoid_: client-side component, BLE grinder emulation, shared direct access

**Gateway Contract**:
The versioned HTTP operations, status observations, parameter snapshots, operation results, error classifications, and physical-release semantics shared by generic clients and both Gateway implementations. Platform-specific details do not change this contract.
_Avoid_: platform-specific client protocol, arbitrary GATT write proxy

**Physical Connection Lease**:
The Gateway's operation-scoped ownership of the real grinder's BLE link for pairing, Parameter Loading, Smart Start, Stop, or an explicit Read-only Recheck. Its lifetime is independent of a client's logical selection. Parameter Loading is atomic and releases at completion; a confirmed Smart Start retains the lease through the Grind Session and releases only after real Known Idle or a terminal uncertain result. Releasing the lease neither stops the grinder nor by itself proves Known Idle.
_Avoid_: logical connection, fixed-duration connection, Stop, immediate release after startup confirmation, periodic active-grind polling

**Stop Preemption**:
The rule that Stop bypasses ordinary queued operations and interrupts compatible monitoring or preparation without waiting for natural grind completion. It cancels only work known not to have been written, preserves read-only recovery for an Unknown Write Result, and still requires valid device state before BOOT4. Any authenticated client may request it, and concurrent Stop requests join the existing Stop operation rather than producing another BOOT4 write.
_Avoid_: blind BOOT4 write, operation-owner-only Stop, automatic replay, bypassing state admission

**Write Admission**:
The Gateway's fresh device-state gate applied at execution time rather than inferred by an HTTP client. Fresh valid SYS_STATE=1 rejects Parameter Loading and Smart Start writes but is exactly the state in which explicit Stop may write BOOT4 once; fresh valid SYS_STATE=0 permits parameter or start prechecks and makes Stop a zero-write completion. Unknown, malformed, unreadable, or stale state permits no parameter, Apply, BOOT3, or BOOT4 write.
_Avoid_: client-side state inference, BOOT4 on unknown state, parameter writes while active, BOOT4 after a cached running state

**Bound Grinder**:
The single physical Bochoy Grinder explicitly selected for one Gateway instance. No command may target an unselected or merely service-UUID-matching device; another physical grinder requires another independently configured Gateway instance.
_Avoid_: automatic selection from multiple matches, multi-grinder routing within one instance

**Passive Gateway Status**:
A view of Gateway health, stored observations, Accepted Operations, Parameter Revisions, and Physical Connection Leases that never itself scans for or connects to the physical grinder. It distinguishes fresh observations from last released or unreachable state; fresh idle device data requires a Read-only Recheck or another authorized operation.
_Avoid_: BLE polling disguised as HTTP status, permanent trusted idle, HTTP health as physical readiness

**Gateway Credential**:
A high-entropy bearer credential required from the CLI, browser UI, AI, automation, and every other HTTP client alike. Possession never bypasses device safety checks, and replacing it revokes the previous credential.
_Avoid_: fixed shared default, safety bypass, token in process arguments or logs

**Gateway Operator Interface**:
A user interface for explicit discovery, binding, Passive Gateway Status, Read-only Recheck, complete Parameter Loading, confirmed Smart Start, Stop Preemption, and Accepted Operation inspection. It has the same credential and Write Admission rules as every other client, owns no additional physical connection, and never presents acceptance as mechanical completion. Stopping the Gateway service is a service-lifecycle action, not a grinder Stop.
_Avoid_: second BLE owner, arbitrary GATT control, passive status causing BLE access, service Stop presented as grinder Stop

**Connected Advertising Behavior**:
Real-device Behavior confirmed by observation and the device author: the grinder stops advertising while its physical connection is held. The Gateway's Physical Connection Lease determines when the real grinder becomes discoverable again.
_Avoid_: GATT pairing rule, proof of multiple simultaneous connections

## Diagnostics and recovery language

**Diagnostic Mode**:
A user-controlled, default-disabled Gateway mode that records detailed local evidence about Bluetooth discovery and operations without authorizing a scan, connection, write, or other device action by itself. It has no diagnostic-specific environment probe or device-test action: it observes only operations explicitly performed through existing controls. Both implementations use shared event terminology. Disabling recording stops new detailed events but does not discard evidence; coarse operation errors remain available. Credentials, authorization headers, and secret configuration are never diagnostic content.
_Avoid_: always-on verbose logging, diagnostics that initiate BLE activity, token capture, automatic troubleshooting claims

**Diagnostic Export**:
A deliberately user-initiated local package containing a human-readable summary and structured diagnostic events. It is never uploaded automatically and never includes the Gateway Credential or a raw configuration/database copy. It may contain privacy-sensitive nearby-device names, platform identifiers, radio observations, and advertisement data, so the user must be warned before sharing it.
_Avoid_: telemetry upload, credential/database export, silent third-party sharing, privacy-free log file

**Restart Recovery**:
The Gateway's recovery boundary after a process stop, crash, device reboot, or Android boot restoration. Work known never to have been written requires a new explicit request; an operation with registered write intent receives only bounded Read-only Rechecks, and a previously confirmed active Grind Session resumes only operation-result recovery rather than periodic polling. No restart automatically performs a new start or replays a parameter, Apply, start, or stop write.
_Avoid_: automatic queued command execution after reboot, Unknown Write Result replay, shutdown as proof of physical stop, periodic active-grind polling

## Implementation language

**Rust Gateway**:
The macOS and Windows implementation of the Bluetooth Gateway, delivered as one command-line and HTTP-service program for people and automation, including a same-origin Gateway Operator Interface. Its CLI and web clients use the same Gateway Contract as every other client and do not bypass the running service's physical-connection ownership or safety rules.
_Avoid_: external-client component, BLE grinder emulator, direct competing BLE control path

**Android Gateway**:
The Android API 26+ implementation of the Bluetooth Gateway. Its foreground service owns the runtime and native BLE connector; its Activity uses that same runtime rather than creating another device executor. The application ID is `com.yanglinkui.bochoy.grinder.gateway`.
_Avoid_: background competing BLE owner, production fake-device mode

**Generic HTTP Conformance Client**:
The Gateway-owned Node.js process at `contract/conformance/live_client.js`. It uses only a loopback URL and synthetic test token to drive discovery, binding, initial Read-only Recheck, Parameter Loading, Smart Start, Stop, terminal-state checks, and a final Read-only Recheck that establishes a fresh idle observation against a real Gateway HTTP server with a fake transport. It proves Gateway HTTP/device behavior, not any external host's registration, projection, or lifecycle behavior.
_Avoid_: real host integration evidence, production client configuration, real-hardware test

**External Fake HTTP Service**:
The explicitly invoked, ignored Rust integration-test launcher that binds only `127.0.0.1:18080` with a synthetic test token and test-only fake transport. It lets a separately started black-box client exercise the public Contract without accessing real hardware. Ordinary tests do not start or depend on it, and production code has no corresponding fake-device switch.
_Avoid_: production CLI feature, non-loopback listener, real credential, ordinary-test dependency
