mod support;

use async_trait::async_trait;
use axum::{
    body::Body,
    http::{HeaderMap, Method, Request, StatusCode},
};
use bochoy_gateway::{
    config::TokenManager,
    device::{BleConnection, BleTransport, DiscoveredDevice, TransportError},
    diagnostics::{
        DiagnosticCategory, DiagnosticClock, DiagnosticEvent, DiagnosticLevel, DiagnosticStore,
    },
    http::router,
    service::Gateway,
    store::Repository,
};
use chrono::{DateTime, TimeZone, Utc};
use http_body_util::BodyExt;
use serde_json::Value;
use std::{
    path::PathBuf,
    sync::{Arc, Mutex},
};
use tower::ServiceExt;

const TOKEN: &str = "diagnostics-http-token-0123456789abcdef0123456789";

#[derive(Default)]
struct Counters {
    scans: usize,
    connections: usize,
}

#[derive(Clone, Default)]
struct CountingTransport(Arc<Mutex<Counters>>);

#[async_trait]
impl BleTransport for CountingTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        self.0.lock().unwrap().scans += 1;
        Ok(vec![])
    }

    async fn connect(
        &self,
        _platform_device_id: &str,
        _generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.0.lock().unwrap().connections += 1;
        Err(TransportError::Other)
    }
}

struct FixedClock(Mutex<DateTime<Utc>>);

impl FixedClock {
    fn new() -> Self {
        Self(Mutex::new(
            Utc.with_ymd_and_hms(2026, 12, 25, 0, 0, 0).unwrap(),
        ))
    }

    fn set(&self, hour: u32, minute: u32, second: u32) {
        *self.0.lock().unwrap() = Utc
            .with_ymd_and_hms(2026, 12, 25, hour, minute, second)
            .unwrap();
    }
}

impl DiagnosticClock for FixedClock {
    fn now(&self) -> DateTime<Utc> {
        *self.0.lock().unwrap()
    }
}

struct TestApp {
    router: axum::Router,
    gateway: Arc<Gateway>,
    store: Arc<DiagnosticStore>,
    clock: Arc<FixedClock>,
    counters: Arc<Mutex<Counters>>,
    _directory: tempfile::TempDir,
}

fn app() -> TestApp {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FixedClock::new());
    let tokens = Arc::new(TokenManager::in_memory(TOKEN));
    let store =
        DiagnosticStore::open(directory.path(), clock.clone(), tokens.secret_history()).unwrap();
    let transport = CountingTransport::default();
    let counters = transport.0.clone();
    let gateway = Arc::new(
        Gateway::new_with_diagnostics(
            Arc::new(Repository::open(":memory:").unwrap()),
            Arc::new(transport),
            store.clone(),
        )
        .unwrap(),
    );
    TestApp {
        router: router(gateway.clone(), tokens),
        gateway,
        store,
        clock,
        counters,
        _directory: directory,
    }
}

fn request(method: Method, path: &str, body: Option<Value>, token: Option<&str>) -> Request<Body> {
    let mut builder = Request::builder().method(method).uri(path);
    if body.is_some() {
        builder = builder.header("content-type", "application/json");
    }
    if let Some(token) = token {
        builder = builder.header("authorization", format!("Bearer {token}"));
    }
    builder
        .body(
            body.map(|body| Body::from(serde_json::to_vec(&body).unwrap()))
                .unwrap_or_else(Body::empty),
        )
        .unwrap()
}

async fn raw_response(
    app: axum::Router,
    request: Request<Body>,
) -> (StatusCode, HeaderMap, Vec<u8>) {
    let response = app.oneshot(request).await.unwrap();
    let status = response.status();
    let headers = response.headers().clone();
    let bytes = response
        .into_body()
        .collect()
        .await
        .unwrap()
        .to_bytes()
        .to_vec();
    (status, headers, bytes)
}

async fn response(app: axum::Router, request: Request<Body>) -> (StatusCode, Value) {
    let (status, _, bytes) = raw_response(app, request).await;
    (status, serde_json::from_slice(&bytes).unwrap())
}

fn vector(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/vectors/http")
        .join(format!("{name}.json"));
    serde_json::from_slice(&std::fs::read(path).unwrap()).unwrap()
}

fn event(name: &str) -> DiagnosticEvent {
    DiagnosticEvent::new(DiagnosticLevel::Info, DiagnosticCategory::Operation, name)
}

fn assert_vector_response(actual: &Value, expected: &Value, accounted_bytes: u64) {
    for (key, expected_value) in expected.as_object().unwrap() {
        if key == "retainedBytes" {
            // Vector totals are abstract examples; 128 bytes cannot hold a schema-complete event.
            // Check their zero/nonzero semantics and exact accounting against the real JSONL file.
            assert_eq!(
                actual[key].as_u64().unwrap() > 0,
                expected_value.as_u64().unwrap() > 0
            );
            assert_eq!(actual[key].as_u64().unwrap(), accounted_bytes);
        } else {
            assert_eq!(&actual[key], expected_value, "response field {key}");
        }
    }
    assert_eq!(
        actual.as_object().unwrap().len(),
        expected.as_object().unwrap().len()
    );
}

fn assert_passive(app: &TestApp, expected: &Value) {
    let counters = app.counters.lock().unwrap();
    assert_eq!(counters.scans, 0);
    assert_eq!(counters.connections, 0);
    assert_eq!(
        app.gateway.repository().operation_count().unwrap(),
        expected["operationsCreated"].as_u64().unwrap() as usize
    );
    assert_eq!(expected["bleInteractions"], 0);
}

#[tokio::test]
async fn shared_diagnostics_http_vectors_drive_status_updates_disable_and_clear() {
    for name in [
        "diagnostics-enable",
        "diagnostics-disable",
        "diagnostics-clear-preserves-switch",
        "diagnostics-status-passive",
        "diagnostics-update-rejects-string",
    ] {
        let vector = vector(name);
        let app = app();
        match name {
            "diagnostics-disable" | "diagnostics-clear-preserves-switch" => {
                app.store.set_enabled(true).unwrap();
                app.clock.set(0, 1, 0);
                app.store.append(event("existing-event"));
                app.clock.set(0, 2, 0);
            }
            "diagnostics-status-passive" => {
                app.store.set_enabled(true).unwrap();
                app.clock.set(0, 1, 0);
                app.store.append(event("first"));
                app.clock.set(0, 2, 0);
                app.store.append(event("second"));
                app.clock.set(0, 3, 0);
            }
            _ => {}
        }
        let method =
            Method::from_bytes(vector["request"]["method"].as_str().unwrap().as_bytes()).unwrap();
        let body = vector["request"].get("body").cloned();
        let (status, actual) = response(
            app.router.clone(),
            request(
                method,
                vector["request"]["path"].as_str().unwrap(),
                body,
                Some(TOKEN),
            ),
        )
        .await;
        assert_eq!(
            status.as_u16(),
            vector["expected"]["httpStatus"].as_u64().unwrap() as u16,
            "{name}: {actual}"
        );
        if let Some(expected) = vector["expected"].get("response") {
            let accounted_bytes = std::fs::metadata(app._directory.path().join("events.jsonl"))
                .map(|metadata| metadata.len())
                .unwrap_or(0);
            assert_vector_response(&actual, expected, accounted_bytes);
        }
        if let Some(code) = vector["expected"].get("errorCode") {
            assert_eq!(&actual["code"], code);
        }
        assert_passive(&app, &vector["expected"]);
    }
}

#[tokio::test]
async fn shared_empty_export_vector_returns_a_valid_secure_zip_without_device_activity() {
    let vector = vector("diagnostics-export-empty");
    let app = app();
    let (status, headers, bytes) = raw_response(
        app.router.clone(),
        request(
            Method::GET,
            vector["request"]["path"].as_str().unwrap(),
            None,
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(headers["content-type"], "application/zip");
    assert_eq!(headers["cache-control"], "no-store");
    assert_eq!(headers["x-content-type-options"], "nosniff");
    assert_eq!(
        headers["content-disposition"],
        "attachment; filename=\"bochoy-diagnostics.zip\""
    );
    let directory = tempfile::tempdir().unwrap();
    let archive = directory.path().join("empty.zip");
    std::fs::write(&archive, bytes).unwrap();
    let output = support::python_command()
        .arg("-c")
        .arg(
            "import json, sys, zipfile\nwith zipfile.ZipFile(sys.argv[1]) as archive:\n assert archive.namelist() == ['events.jsonl', 'manifest.json', 'summary.txt']\n assert archive.read('events.jsonl') == b''\n assert json.loads(archive.read('manifest.json'))['eventCount'] == 0\n",
        )
        .arg(&archive)
        .output()
        .unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    assert_passive(&app, &vector["expected"]);
}

#[tokio::test]
async fn update_errors_do_not_echo_secret_field_names_and_failed_persistence_preserves_the_switch()
{
    let app = app();
    let mut body = serde_json::Map::new();
    body.insert("enabled".into(), Value::Bool(true));
    body.insert(TOKEN.into(), Value::Bool(true));
    let (status, error) = response(
        app.router.clone(),
        request(
            Method::PUT,
            "/v1/diagnostics",
            Some(Value::Object(body)),
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(!error.to_string().contains(TOKEN));

    let mut operation_body = serde_json::Map::new();
    operation_body.insert(TOKEN.into(), Value::Bool(true));
    let (status, error) = response(
        app.router.clone(),
        request(
            Method::POST,
            "/v1/operations",
            Some(Value::Object(operation_body)),
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert!(!error.to_string().contains(TOKEN));

    std::fs::create_dir(app._directory.path().join("state.json.tmp")).unwrap();
    let (status, error) = response(
        app.router.clone(),
        request(
            Method::PUT,
            "/v1/diagnostics",
            Some(serde_json::json!({"enabled": true})),
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::SERVICE_UNAVAILABLE);
    assert_eq!(error["code"], "persistence_unavailable");
    let (status, current) = response(
        app.router,
        request(Method::GET, "/v1/diagnostics", None, Some(TOKEN)),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(current["enabled"], false);
}

#[tokio::test]
async fn every_diagnostics_route_requires_bearer_and_updates_reject_unknown_fields() {
    let app = app();
    for (method, path, body) in [
        (Method::GET, "/v1/diagnostics", None),
        (
            Method::PUT,
            "/v1/diagnostics",
            Some(serde_json::json!({"enabled": true})),
        ),
        (Method::DELETE, "/v1/diagnostics/events", None),
        (Method::GET, "/v1/diagnostics/export", None),
    ] {
        let (status, error) = response(app.router.clone(), request(method, path, body, None)).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{path}");
        assert_eq!(error["code"], "unauthorized");
    }
    for body in [
        serde_json::json!({"enabled": true, "extra": false}),
        serde_json::json!({}),
    ] {
        let (status, error) = response(
            app.router.clone(),
            request(Method::PUT, "/v1/diagnostics", Some(body), Some(TOKEN)),
        )
        .await;
        assert_eq!(status, StatusCode::BAD_REQUEST);
        assert_eq!(error["code"], "invalid_request");
    }
    assert_passive(
        &app,
        &serde_json::json!({"operationsCreated": 0, "bleInteractions": 0}),
    );
}
