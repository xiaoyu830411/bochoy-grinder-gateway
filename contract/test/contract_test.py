import json
import unittest
from pathlib import Path

import yaml
from jsonschema import Draft202012Validator, FormatChecker, RefResolver

ROOT = Path(__file__).resolve().parents[1]


def load_json(relative):
    return json.loads((ROOT / relative).read_text(encoding="utf-8"))


def load_yaml(relative):
    return yaml.safe_load((ROOT / relative).read_text(encoding="utf-8"))


def vector_files(kind):
    return sorted((ROOT / "vectors" / kind).glob("*.json"))


class ContractTest(unittest.TestCase):
    def test_openapi_declares_authenticated_high_level_contract(self):
        api = load_yaml("openapi.yaml")
        self.assertEqual(api["openapi"], "3.1.0")
        self.assertEqual(api["info"]["version"], "1.1.0")
        self.assertEqual(sorted(api["paths"]), [
            "/health", "/v1/binding", "/v1/credential/rotate",
            "/v1/diagnostics", "/v1/diagnostics/events", "/v1/diagnostics/export",
            "/v1/operations", "/v1/operations/{id}", "/v1/status",
        ])
        self.assertEqual(api["paths"]["/health"]["get"]["security"], [])
        for route in [
            "/v1/status", "/v1/operations", "/v1/operations/{id}", "/v1/binding",
            "/v1/credential/rotate", "/v1/diagnostics", "/v1/diagnostics/events",
            "/v1/diagnostics/export",
        ]:
            for operation in api["paths"][route].values():
                self.assertEqual(operation["security"], [{"bearerAuth": []}])
        self.assertEqual(sorted(api["paths"]["/v1/diagnostics"]), ["get", "put"])
        self.assertEqual(sorted(api["paths"]["/v1/diagnostics/events"]), ["delete"])
        self.assertEqual(sorted(api["paths"]["/v1/diagnostics/export"]), ["get"])
        self.assertIn(
            "application/zip",
            api["paths"]["/v1/diagnostics/export"]["get"]["responses"]["200"]["content"],
        )
        self.assertEqual(api["components"]["securitySchemes"]["bearerAuth"]["scheme"], "bearer")
        self.assertEqual(sorted(api["components"]["schemas"]["CreateOperation"]["properties"]["kind"]["enum"]), [
            "bind", "discover", "loadParameters", "recheck", "smartStart", "stop",
        ])
        self.assertNotIn("parameters", api["components"]["schemas"]["CreateOperation"]["properties"])
        request = api["paths"]["/v1/operations"]["post"]["requestBody"]["content"]["application/json"]["schema"]
        self.assertIn("CreateOperation", request["$ref"])
        self.assertIn("202", api["paths"]["/v1/operations"]["post"]["responses"])
        self.assertIn("200", api["paths"]["/v1/operations"]["post"]["responses"])

    def test_complete_parameters_require_feed_and_enforce_ranges(self):
        validate = Draft202012Validator(load_json("schemas/parameters.json"), format_checker=FormatChecker())
        valid = {"targetGrindSetting": 830, "motorSetting": 1200, "feedSetting": 100}
        self.assertEqual(list(validate.iter_errors(valid)), [])
        invalid_values = {
            "targetGrindSetting": [-1, 1501, 1.5, "830"],
            "motorSetting": [-1, 1501, 1.5, "1200"],
            "feedSetting": [-1, 151, 1.5, "100"],
        }
        for field, values in invalid_values.items():
            for value in values:
                candidate = dict(valid)
                candidate[field] = value
                self.assertTrue(list(validate.iter_errors(candidate)), f"{field} accepted {value}")
            missing = dict(valid)
            del missing[field]
            self.assertTrue(list(validate.iter_errors(missing)), f"{field} was optional")
        self.assertTrue(list(validate.iter_errors({**valid, "extra": True})))

    def test_operation_and_status_distinguish_acceptance_and_completion(self):
        operation = load_json("schemas/operation.json")
        self.assertEqual(sorted(operation["properties"]["state"]["enum"]), [
            "cancelled", "failed", "queued", "running", "succeeded", "superseded",
        ])
        self.assertNotIn("accepted", operation["properties"]["state"]["enum"])
        self.assertIn("operationId", operation["required"])
        self.assertIn("phase", operation["required"])
        self.assertIn("grinding", operation["properties"]["phase"]["enum"])
        self.assertIn("releasing", operation["properties"]["phase"]["enum"])
        status = load_json("schemas/status.json")
        self.assertEqual(sorted(status["properties"]["observation"]["properties"]["basis"]["enum"]), [
            "activeRead", "lastKnown", "liveNotification", "none",
        ])
        self.assertIn("releaseUnconfirmed", status["properties"]["physicalConnection"]["properties"]["state"]["enum"])
        self.assertIn("anyOf", status["properties"]["ready"])

    def test_error_codes_are_stable_and_have_no_credentials(self):
        error = load_json("schemas/error.json")
        codes = error["properties"]["code"]["enum"]
        for code in [
            "invalid_request", "unauthorized", "not_found", "request_id_conflict",
            "operation_conflict", "not_bound", "parameters_not_ready", "stale_parameters",
            "device_busy", "bluetooth_unavailable", "device_unreachable", "not_written",
            "write_unknown", "push_not_in_place", "push_unconfirmed", "start_unconfirmed",
            "stop_unconfirmed", "result_unconfirmed", "cancelled_by_stop",
            "not_executed_requires_retry", "release_unconfirmed", "persistence_unavailable", "internal_error",
        ]:
            self.assertIn(code, codes)
        self.assertNotIn("token", error["properties"])

    def test_http_vectors_cover_idempotency_conflicts_preemption_and_passive_status(self):
        files = vector_files("http")
        self.assertGreaterEqual(len(files), 8)
        vectors = [json.loads(path.read_text(encoding="utf-8")) for path in files]
        ids = {vector["id"] for vector in vectors}
        for identifier in [
            "load-accepted", "same-request-id", "request-id-conflict", "cross-client-conflict",
            "pending-superseded", "stop-coalesced", "status-passive", "restart-not-executed",
            "same-request-id-after-ready-change", "completed-stop-retry-is-inert",
            "status-error-recovery",
        ]:
            self.assertIn(identifier, ids)
        for vector in vectors:
            self.assertEqual(vector["contractVersion"], 1)
            self.assertIsInstance(vector["request"], dict)
            self.assertIsInstance(vector["expected"], dict)
        passive = next(vector for vector in vectors if vector["id"] == "status-passive")
        self.assertEqual(passive["expected"]["bleInteractions"], 0)
        stop = next(vector for vector in vectors if vector["id"] == "stop-coalesced")
        self.assertEqual(stop["expected"]["boot4Writes"], 1)
        recovery = next(vector for vector in vectors if vector["id"] == "status-error-recovery")
        self.assertIsNone(recovery["expected"]["lastError"])
        completed_stop = next(vector for vector in vectors if vector["id"] == "completed-stop-retry-is-inert")
        self.assertEqual(completed_stop["expected"]["boot4Writes"], 0)
        self.assertTrue(completed_stop["expected"]["followingOperationAccepted"])

    def test_operation_request_schema_enforces_kind_specific_payloads(self):
        document = load_yaml("openapi.yaml")
        schema = {**document, "$ref": "#/components/schemas/CreateOperation"}
        resolver = RefResolver((ROOT / "openapi.yaml").as_uri(), document)
        validate = Draft202012Validator(schema, resolver=resolver, format_checker=FormatChecker())
        base = {"clientId": "client-a", "clientRequestId": "request-1"}
        parameters = {"targetGrindSetting": 830, "motorSetting": 1200, "feedSetting": 100}
        valid = [
            {**base, "kind": "discover"},
            {**base, "kind": "stop"},
            {**base, "kind": "recheck", "expectedParameters": parameters},
            {**base, "kind": "loadParameters", "parameters": parameters},
            {**base, "kind": "smartStart", "parametersRevision": "revision-1"},
            {**base, "kind": "bind", "discoveryOperationId": "scan-1", "candidateId": "candidate-1"},
        ]
        for request in valid:
            self.assertEqual(list(validate.iter_errors(request)), [], request)
        invalid = [
            {**base, "kind": "loadParameters"},
            {**base, "kind": "smartStart"},
            {**base, "kind": "bind"},
            {**base, "kind": "unknown"},
            {**base, "kind": "stop", "characteristic": "BOOT_SIGN", "value": 4},
            {**base, "kind": "recheck", "expectedParameters": {"targetGrindSetting": 830}},
        ]
        for request in invalid:
            self.assertTrue(list(validate.iter_errors(request)), f"accepted {request}")
        for path in vector_files("http"):
            vector = json.loads(path.read_text(encoding="utf-8"))
            if vector["request"].get("method") == "POST" and vector["request"].get("path") == "/v1/operations":
                self.assertEqual(list(validate.iter_errors(vector["request"]["body"])), [], vector["id"])

    def test_diagnostics_status_and_update_are_strict_and_passive(self):
        status_validator = Draft202012Validator(
            load_json("schemas/diagnostics-status.json"), format_checker=FormatChecker()
        )
        valid = {
            "contractVersion": 1,
            "enabled": True,
            "enabledAt": "2026-12-25T00:00:00Z",
            "recordingUntil": "2026-12-26T00:00:00Z",
            "storageState": "ok",
            "eventCount": 2,
            "retainedBytes": 512,
            "oldestEventAt": "2026-12-25T00:01:00Z",
            "newestEventAt": "2026-12-25T00:02:00Z",
            "storageError": None,
        }
        self.assertEqual(list(status_validator.iter_errors(valid)), [])
        invalid = [
            {**valid, "contractVersion": 2},
            {**valid, "enabled": "true"},
            {**valid, "eventCount": -1},
            {**valid, "retainedBytes": -1},
            {**valid, "storageState": "unknown"},
            {**valid, "recordingUntil": "not-a-time"},
            {**valid, "extra": True},
        ]
        missing = dict(valid)
        del missing["storageState"]
        invalid.append(missing)
        for candidate in invalid:
            self.assertTrue(list(status_validator.iter_errors(candidate)), candidate)

        update_validator = Draft202012Validator(load_json("schemas/diagnostics-update.json"))
        for enabled in [True, False]:
            self.assertEqual(list(update_validator.iter_errors({"enabled": enabled})), [])
        for candidate in [{}, {"enabled": "true"}, {"enabled": 1}, {"enabled": True, "scan": True}]:
            self.assertTrue(list(update_validator.iter_errors(candidate)), candidate)

    def test_diagnostic_event_schema_rejects_credentials_recursively(self):
        validator = Draft202012Validator(
            load_json("schemas/diagnostic-event.json"), format_checker=FormatChecker()
        )
        valid = {
            "schemaVersion": 1,
            "sequence": 7,
            "timestamp": "2026-12-25T00:00:00Z",
            "level": "info",
            "category": "scan",
            "event": "scan_callback",
            "operationId": "operation-1",
            "connectionGeneration": None,
            "adapterId": "adapter-1",
            "platformDeviceId": "platform-1",
            "elapsedMillis": 125,
            "details": {
                "localName": "CRYSTAL-0000",
                "serviceUuids": [],
                "nested": {"count": 1, "observed": True},
            },
        }
        self.assertEqual(list(validator.iter_errors(valid)), [])
        invalid = [
            {**valid, "sequence": 0},
            {**valid, "category": "unknown"},
            {**valid, "token": "secret"},
            {**valid, "details": {"token": "secret"}},
            {**valid, "details": {"nested": [{"authorization": "Bearer secret"}]}},
            {**valid, "details": {"nested": {"credential": "secret"}}},
        ]
        for candidate in invalid:
            self.assertTrue(list(validator.iter_errors(candidate)), candidate)

    def test_diagnostics_http_vectors_are_passive_and_secret_free(self):
        vectors = {
            path.stem: json.loads(path.read_text(encoding="utf-8"))
            for path in vector_files("http")
            if path.stem.startswith("diagnostics-")
        }
        self.assertEqual(sorted(vectors), [
            "diagnostics-clear-preserves-switch",
            "diagnostics-disable",
            "diagnostics-enable",
            "diagnostics-export-empty",
            "diagnostics-status-passive",
            "diagnostics-update-rejects-string",
        ])
        status_validator = Draft202012Validator(
            load_json("schemas/diagnostics-status.json"), format_checker=FormatChecker()
        )
        for identifier, vector in vectors.items():
            self.assertEqual(vector["contractVersion"], 1)
            self.assertEqual(vector["expected"]["bleInteractions"], 0, identifier)
            self.assertEqual(vector["expected"]["operationsCreated"], 0, identifier)
            if "response" in vector["expected"]:
                self.assertEqual(
                    list(status_validator.iter_errors(vector["expected"]["response"])), [], identifier
                )
        self.assertEqual(vectors["diagnostics-clear-preserves-switch"]["expected"]["response"]["enabled"], True)
        self.assertEqual(vectors["diagnostics-clear-preserves-switch"]["expected"]["response"]["eventCount"], 0)
        self.assertEqual(vectors["diagnostics-update-rejects-string"]["expected"]["httpStatus"], 400)
        export = vectors["diagnostics-export-empty"]["expected"]
        self.assertEqual(export["contentType"], "application/zip")
        self.assertEqual(export["archive"]["entries"], ["events.jsonl", "manifest.json", "summary.txt"])
        self.assertEqual(export["archive"]["eventCount"], 0)
        self.assertTrue(export["archive"]["eventsSortedBySequence"])
        self.assertTrue(export["archive"]["secretsExcluded"])

    def test_json_schemas_are_valid_draft_2020_12_documents(self):
        for path in sorted((ROOT / "schemas").glob("*.json")):
            schema = json.loads(path.read_text(encoding="utf-8"))
            Draft202012Validator.check_schema(schema)

    def test_device_vectors_cover_protocol_writes_recovery_and_leases(self):
        files = vector_files("device")
        self.assertGreaterEqual(len(files), 12)
        vectors = [json.loads(path.read_text(encoding="utf-8")) for path in files]
        ids = {vector["id"] for vector in vectors}
        for identifier in [
            "decode-big-endian", "decode-rejects-length", "zero-write-within-servo-tolerance",
            "full-four-write-order", "preflight-read-failure-zero-write", "servo-outside-tolerance",
            "motor-mismatch-requires-all-four", "feed-mismatch-requires-all-four",
            "mismatch-eleven-round-budget", "transport-shared-three-check-budget",
            "unknown-start-read-only-recovery", "unknown-stop-read-only-recovery",
            "old-generation-cannot-ready", "active-grind-notification-no-polling", "stop-state-admission",
            "start-confirmation-read-fallback", "adjustment-notification-timeout",
            "stop-notification-read-fallback", "release-unconfirmed-fences-next-operation",
        ]:
            self.assertIn(identifier, ids)
        for vector in vectors:
            self.assertEqual(vector["contractVersion"], 1)
            self.assertIsInstance(vector["given"], dict)
            self.assertIsInstance(vector["expected"], dict)
        four = next(vector for vector in vectors if vector["id"] == "full-four-write-order")
        self.assertEqual(four["expected"]["writes"], ["TF_ANGLE", "BOOT5", "MT_RPM", "XD_RPM"])
        active = next(vector for vector in vectors if vector["id"] == "active-grind-notification-no-polling")
        self.assertEqual(active["expected"]["activeSysReads"], 0)
        self.assertEqual(active["expected"]["releaseAfter"], "KNOWN_IDLE")
        generation = next(vector for vector in vectors if vector["id"] == "old-generation-cannot-ready")
        self.assertFalse(generation["expected"]["ready"])
        start_fallback = next(vector for vector in vectors if vector["id"] == "start-confirmation-read-fallback")
        self.assertEqual(start_fallback["expected"]["activeSysReadsAfterConfirmation"], 0)
        self.assertEqual(start_fallback["expected"]["boot3Retries"], 0)
        adjustment_fallback = next(vector for vector in vectors if vector["id"] == "adjustment-notification-timeout")
        self.assertEqual(adjustment_fallback["expected"]["writes"], ["TF_ANGLE", "BOOT5", "MT_RPM", "XD_RPM"])
        stop_fallback = next(vector for vector in vectors if vector["id"] == "stop-notification-read-fallback")
        self.assertEqual(stop_fallback["expected"]["boot4Retries"], 0)
        release_fence = next(vector for vector in vectors if vector["id"] == "release-unconfirmed-fences-next-operation")
        self.assertEqual(release_fence["expected"]["connectAttemptsAfterReleaseFailure"], 0)
        self.assertEqual(release_fence["expected"]["writesAfterReleaseFailure"], [])


if __name__ == "__main__":
    unittest.main()
