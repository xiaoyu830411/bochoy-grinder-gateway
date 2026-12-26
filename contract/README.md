# Gateway Contract test harness

This directory contains only the versioned contract, shared fixtures, and their tests. Production gateway implementations live in `../rust` and `../android`.

Run `npm test` (or `python3 -m unittest discover -s test -p '*_test.py' -v`) for every contract change. The test runner uses the existing Python 3, PyYAML and jsonschema installations and has no downloaded npm runtime dependency. The Rust and Android test suites must also consume the JSON vectors; a fixture that is never loaded by either implementation is not conformance evidence.

## Contract 1.1 diagnostics management

OpenAPI document version 1.1.0 retains wire `contractVersion: 1` and all existing service/device routes. It adds authenticated `GET/PUT /v1/diagnostics`, `DELETE /v1/diagnostics/events`, and `GET /v1/diagnostics/export`. These routes only inspect or change passive recording state, clear retained events, or return a ZIP snapshot; they never create an operation, scan, connect, probe an adapter, or access a grinder.

`schemas/diagnostics-status.json`, `diagnostics-update.json`, and `diagnostic-event.json` define the shared payloads. Diagnostic timestamps use an explicit UTC RFC 3339 pattern in addition to `format: date-time`, because a Python jsonschema installation without optional format dependencies must not silently accept malformed timestamps. Event detail objects recursively reject credential-like property names; implementations must additionally sanitize secret values and use structured field allowlists.

The six `vectors/http/diagnostics-*.json` files cover passive status, enable, disable without deleting retained events, clear without changing the switch, strict rejection of a string boolean, and empty ZIP export. Both gateway implementations must load and assert these vectors alongside the original HTTP and device vectors.
