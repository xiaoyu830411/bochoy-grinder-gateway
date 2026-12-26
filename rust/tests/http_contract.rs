use async_trait::async_trait;
use axum::{
    body::Body,
    http::{HeaderMap, Method, Request, StatusCode},
};
use bochoy_gateway::{
    config::TokenManager,
    device::{BleConnection, BleTransport, DiscoveredDevice, TransportError},
    http::router,
    service::Gateway,
    store::Repository,
};
use http_body_util::BodyExt;
use serde_json::Value;
use std::{
    fs,
    path::PathBuf,
    sync::{Arc, Mutex},
};
use tower::ServiceExt;

const TOKEN: &str = "test-token-0123456789abcdef0123456789";

#[derive(Default)]
struct Counters {
    scans: usize,
    connections: usize,
    reads: usize,
    writes: usize,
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

fn test_app() -> (
    axum::Router,
    Arc<Gateway>,
    Arc<TokenManager>,
    Arc<Mutex<Counters>>,
) {
    let repository = Arc::new(Repository::open(":memory:").unwrap());
    let transport = CountingTransport::default();
    let counters = transport.0.clone();
    let gateway = Arc::new(Gateway::new(repository, Arc::new(transport)).unwrap());
    let tokens = Arc::new(TokenManager::in_memory(TOKEN));
    (
        router(gateway.clone(), tokens.clone()),
        gateway,
        tokens,
        counters,
    )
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

async fn response(app: axum::Router, request: Request<Body>) -> (StatusCode, Value) {
    let response = app.oneshot(request).await.unwrap();
    let status = response.status();
    let bytes = response.into_body().collect().await.unwrap().to_bytes();
    let value = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap()
    };
    (status, value)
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

fn vector(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/vectors/http")
        .join(format!("{name}.json"));
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

#[tokio::test]
async fn embedded_operator_ui_is_same_origin_secure_and_does_not_relax_api_auth() {
    let (app, _, _, counters) = test_app();
    for (path, content_type, marker) in [
        ("/", "text/html; charset=utf-8", "id=\"token\""),
        ("/ui.js", "text/javascript; charset=utf-8", "sessionStorage"),
        ("/ui.css", "text/css; charset=utf-8", "body"),
    ] {
        let (status, headers, bytes) =
            raw_response(app.clone(), request(Method::GET, path, None, None)).await;
        assert_eq!(status, StatusCode::OK, "{path}");
        assert_eq!(headers["content-type"], content_type, "{path}");
        assert_eq!(headers["cache-control"], "no-store", "{path}");
        assert_eq!(headers["x-content-type-options"], "nosniff", "{path}");
        let csp = headers["content-security-policy"].to_str().unwrap();
        for directive in [
            "default-src 'self'",
            "script-src 'self'",
            "style-src 'self'",
            "connect-src 'self'",
            "object-src 'none'",
            "base-uri 'none'",
            "frame-ancestors 'none'",
        ] {
            assert!(
                csp.contains(directive),
                "{path} CSP lacks {directive}: {csp}"
            );
        }
        assert!(!headers.contains_key("access-control-allow-origin"));
        let body = std::str::from_utf8(&bytes).unwrap();
        assert!(body.contains(marker), "{path} is not a usable UI asset");
        assert!(!body.contains(TOKEN), "{path} leaked the configured token");
        assert!(!body.contains("http://") && !body.contains("https://"));
        if path == "/ui.css" {
            assert!(body.contains(".stop"), "Stop must have distinct emphasis");
            assert!(
                body.contains("prefers-color-scheme"),
                "UI must respect dark mode"
            );
        }
    }

    let (status, error) =
        response(app.clone(), request(Method::GET, "/v1/status", None, None)).await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(error["code"], "unauthorized");
    let (status, _) = response(
        app,
        request(
            Method::POST,
            "/v1/devices/discover",
            Some(serde_json::json!({})),
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    let counters = counters.lock().unwrap();
    assert_eq!(
        counters.scans + counters.connections + counters.reads + counters.writes,
        0
    );
}

#[tokio::test]
async fn health_is_minimal_and_every_v1_route_requires_bearer_auth() {
    let (app, ..) = test_app();
    let (status, health) = response(app.clone(), request(Method::GET, "/health", None, None)).await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(
        health,
        serde_json::json!({"contractVersion": 1, "state": "running"})
    );
    for (method, path, body) in [
        (Method::GET, "/v1/status", None),
        (Method::GET, "/v1/operations/missing", None),
        (Method::DELETE, "/v1/binding", None),
        (Method::POST, "/v1/credential/rotate", None),
    ] {
        let (status, error) = response(app.clone(), request(method, path, body, None)).await;
        assert_eq!(status, StatusCode::UNAUTHORIZED, "{path}");
        assert_eq!(error["code"], "unauthorized");
    }
    let body = vector("load-accepted")["request"]["body"].clone();
    let (status, error) = response(
        app,
        request(Method::POST, "/v1/operations", Some(body), None),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    assert_eq!(error["code"], "unauthorized");
}

#[tokio::test]
async fn shared_status_is_passive_over_twenty_authenticated_reads() {
    let vector = vector("status-passive");
    let (app, _, _, counters) = test_app();
    for _ in 0..vector["request"]["repeat"].as_u64().unwrap() {
        let (status, body) = response(
            app.clone(),
            request(Method::GET, "/v1/status", None, Some(TOKEN)),
        )
        .await;
        assert_eq!(status, StatusCode::OK);
        assert_eq!(body["contractVersion"], 1);
        assert_eq!(body["service"]["state"], "running");
        assert!(body.get("token").is_none());
    }
    let counters = counters.lock().unwrap();
    assert_eq!(
        counters.scans,
        vector["expected"]["scanCount"].as_u64().unwrap() as usize
    );
    assert_eq!(
        counters.connections,
        vector["expected"]["connectionCount"].as_u64().unwrap() as usize
    );
    assert_eq!(
        counters.reads + counters.writes,
        vector["expected"]["bleInteractions"].as_u64().unwrap() as usize
    );
}

#[tokio::test]
async fn operations_are_persisted_then_queryable_and_conflicts_are_json() {
    let accepted = vector("load-accepted");
    let (app, gateway, _, _) = test_app();
    let (status, operation) = response(
        app.clone(),
        request(
            Method::POST,
            "/v1/operations",
            Some(accepted["request"]["body"].clone()),
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::ACCEPTED);
    assert_eq!(operation["state"], "queued");
    let operation_id = operation["operationId"].as_str().unwrap().to_string();
    assert!(gateway.operation(&operation_id).unwrap().is_some());
    let (status, fetched) = response(
        app.clone(),
        request(
            Method::GET,
            &format!("/v1/operations/{operation_id}"),
            None,
            Some(TOKEN),
        ),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(fetched["operationId"], operation_id);

    let conflict = vector("request-id-conflict");
    let (app, ..) = test_app();
    for body in [
        conflict["request"]["previousBody"].clone(),
        conflict["request"]["body"].clone(),
    ] {
        let (status, body) = response(
            app.clone(),
            request(Method::POST, "/v1/operations", Some(body), Some(TOKEN)),
        )
        .await;
        if status == StatusCode::CONFLICT {
            assert_eq!(body["code"], "request_id_conflict");
        } else {
            assert_eq!(status, StatusCode::ACCEPTED);
        }
    }
    let (status, error) = response(
        app,
        request(Method::GET, "/v1/operations/not-found", None, Some(TOKEN)),
    )
    .await;
    assert_eq!(status, StatusCode::NOT_FOUND);
    assert_eq!(error["code"], "not_found");
}

#[tokio::test]
async fn write_requests_require_json_and_the_16_kib_limit() {
    let (app, ..) = test_app();
    let body = vector("load-accepted")["request"]["body"].clone();
    let wrong_type = Request::builder()
        .method(Method::POST)
        .uri("/v1/operations")
        .header("authorization", format!("Bearer {TOKEN}"))
        .header("content-type", "text/plain")
        .body(Body::from(serde_json::to_vec(&body).unwrap()))
        .unwrap();
    let (status, error) = response(app.clone(), wrong_type).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(error["code"], "invalid_request");

    let oversized = Request::builder()
        .method(Method::POST)
        .uri("/v1/operations")
        .header("authorization", format!("Bearer {TOKEN}"))
        .header("content-type", "application/json")
        .body(Body::from(vec![b' '; 16 * 1024 + 1]))
        .unwrap();
    let (status, error) = response(app, oversized).await;
    assert_eq!(status, StatusCode::BAD_REQUEST);
    assert_eq!(error["code"], "invalid_request");
}

#[tokio::test]
async fn unbind_writes_nothing_and_rotate_immediately_revokes_old_token() {
    let (app, _, tokens, counters) = test_app();
    let (status, status_body) = response(
        app.clone(),
        request(Method::DELETE, "/v1/binding", None, Some(TOKEN)),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    assert_eq!(status_body["binding"]["state"], "unbound");
    assert_eq!(counters.lock().unwrap().writes, 0);

    let (status, rotated) = response(
        app.clone(),
        request(Method::POST, "/v1/credential/rotate", None, Some(TOKEN)),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
    let new_token = rotated["token"].as_str().unwrap();
    assert!(new_token.len() >= 32);
    assert_ne!(new_token, TOKEN);
    assert_eq!(tokens.current().await, new_token);
    let (status, _) = response(
        app.clone(),
        request(Method::GET, "/v1/status", None, Some(TOKEN)),
    )
    .await;
    assert_eq!(status, StatusCode::UNAUTHORIZED);
    let (status, _) = response(
        app,
        request(Method::GET, "/v1/status", None, Some(new_token)),
    )
    .await;
    assert_eq!(status, StatusCode::OK);
}

#[test]
fn openapi_declares_the_original_routes_plus_diagnostics_management() {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../contract/openapi.yaml");
    let api: serde_yaml::Value = serde_yaml::from_slice(&fs::read(path).unwrap()).unwrap();
    assert_eq!(api["info"]["version"].as_str(), Some("1.1.0"));
    let mut paths: Vec<String> = api["paths"]
        .as_mapping()
        .unwrap()
        .keys()
        .map(|path| path.as_str().unwrap().to_string())
        .collect();
    paths.sort();
    assert_eq!(
        paths,
        [
            "/health",
            "/v1/binding",
            "/v1/credential/rotate",
            "/v1/diagnostics",
            "/v1/diagnostics/events",
            "/v1/diagnostics/export",
            "/v1/operations",
            "/v1/operations/{id}",
            "/v1/status",
        ]
    );
}
