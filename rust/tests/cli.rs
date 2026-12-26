use axum::{
    body::Body,
    extract::State,
    http::{Request, StatusCode},
    response::{IntoResponse, Response},
    routing::any,
    Json, Router,
};
use bochoy_gateway::models::{
    CreateOperation, GatewayError, Operation, OperationPhase, OperationState,
};
use serde_json::{json, Value};
use std::{
    path::Path,
    process::Output,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{net::TcpListener, process::Command};

#[derive(Clone)]
struct FakeHttp {
    requests: Arc<Mutex<RequestLog>>,
    conflict: bool,
}

async fn handle(State(fake): State<FakeHttp>, request: Request<Body>) -> Response {
    fn diagnostics(enabled: bool) -> Value {
        json!({
            "contractVersion": 1,
            "enabled": enabled,
            "enabledAt": if enabled { Some("2026-12-25T00:00:00Z") } else { None },
            "recordingUntil": if enabled { Some("2026-12-26T00:00:00Z") } else { None },
            "storageState": "ok",
            "eventCount": 0,
            "retainedBytes": 0,
            "oldestEventAt": null,
            "newestEventAt": null,
            "storageError": null
        })
    }

    let method = request.method().to_string();
    let path = request.uri().path().to_string();
    let token = request
        .headers()
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .map(str::to_string);
    let bytes = axum::body::to_bytes(request.into_body(), 16 * 1024)
        .await
        .unwrap();
    fake.requests
        .lock()
        .unwrap()
        .push((method.clone(), path.clone(), token.clone()));
    if token.as_deref() == Some("Bearer bad-token") {
        return (
            StatusCode::UNAUTHORIZED,
            Json(GatewayError::new("unauthorized", "bad token", false)),
        )
            .into_response();
    }
    if path == "/health" {
        return Json(json!({"contractVersion": 1, "state": "running"})).into_response();
    }
    if path == "/v1/status" {
        return Json(json!({
            "contractVersion": 1, "service": {"state":"running","version":"test"},
            "binding": {"state":"unbound","displayName":null,"platformDeviceId":null},
            "physicalConnection": {"state":"disconnected","generation":0}, "activeOperations": [], "ready": null,
            "observation": {"basis":"none","observedAt":null,"connectionGeneration":null,
              "deviceState":"unknown","activityOrigin":"none","currentGrindSetting":null,"motorSetting":null,"feedSetting":null},
            "lastError": null
        })).into_response();
    }
    if method == "GET" && path == "/v1/diagnostics" {
        return Json(diagnostics(false)).into_response();
    }
    if method == "PUT" && path == "/v1/diagnostics" {
        let update: Value = serde_json::from_slice(&bytes).unwrap();
        return Json(diagnostics(update["enabled"].as_bool().unwrap())).into_response();
    }
    if method == "DELETE" && path == "/v1/diagnostics/events" {
        return Json(diagnostics(true)).into_response();
    }
    if method == "GET" && path == "/v1/diagnostics/export" {
        let mut empty_zip = vec![0x50, 0x4b, 0x05, 0x06];
        empty_zip.extend_from_slice(&[0; 18]);
        return Response::builder()
            .header("content-type", "application/zip")
            .body(Body::from(empty_zip))
            .unwrap();
    }
    if path == "/v1/credential/rotate" {
        return Json(json!({"token":"new-token-0123456789abcdef0123456789"})).into_response();
    }
    if method == "POST" && path == "/v1/operations" {
        let create: CreateOperation = serde_json::from_slice(&bytes).unwrap();
        if fake.conflict {
            return (
                StatusCode::CONFLICT,
                Json(GatewayError::new("operation_conflict", "conflict", false)),
            )
                .into_response();
        }
        return (StatusCode::ACCEPTED, Json(Operation::queued(&create))).into_response();
    }
    if method == "GET" && path.starts_with("/v1/operations/") {
        let id = path.rsplit('/').next().unwrap();
        let mut operation = Operation::queued(&CreateOperation {
            client_id: "client".into(),
            client_request_id: "request".into(),
            kind: bochoy_gateway::models::OperationKind::Stop,
            parameters: None,
            parameters_revision: None,
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        });
        operation.operation_id = id.into();
        if id == "failed" {
            operation.state = OperationState::Failed;
            operation.phase = OperationPhase::Completed;
            operation.error = Some(GatewayError::new("result_unconfirmed", "unknown", true));
        } else {
            operation.state = OperationState::Succeeded;
            operation.phase = OperationPhase::Completed;
        }
        return Json(operation).into_response();
    }
    StatusCode::NOT_FOUND.into_response()
}

type RequestLog = Vec<(String, String, Option<String>)>;

async fn fake_server(conflict: bool) -> (String, Arc<Mutex<RequestLog>>) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    let requests = Arc::new(Mutex::new(Vec::new()));
    let fake = FakeHttp {
        requests: requests.clone(),
        conflict,
    };
    tokio::spawn(async move {
        axum::serve(
            listener,
            Router::new().fallback(any(handle)).with_state(fake),
        )
        .await
        .unwrap();
    });
    (format!("http://{address}"), requests)
}

async fn run(config: &Path, args: &[&str], token: Option<&str>) -> Output {
    let mut command = Command::new(env!("CARGO_BIN_EXE_bochoy-gateway"));
    command.arg("--config").arg(config).args(args).env(
        "BOCHOY_GATEWAY_TOKEN",
        token.unwrap_or("test-token-0123456789abcdef0123456789"),
    );
    tokio::time::timeout(Duration::from_secs(5), command.output())
        .await
        .unwrap()
        .unwrap()
}

async fn initialize(config: &Path, base_url: &str) {
    let output = run(config, &["config", "init", "--base-url", base_url], None).await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
}

#[tokio::test]
async fn cli_version_identifies_the_stable_release() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let output = run(&config, &["--version"], None).await;
    assert!(output.status.success());
    assert_eq!(
        String::from_utf8(output.stdout).unwrap().trim(),
        "bochoy-gateway 1.0.0"
    );
}

#[tokio::test]
async fn config_init_creates_private_persistent_identity_without_token_in_stdout() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("config.json");
    let output = run(&path, &["config", "init"], None).await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    let stdout: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(stdout["baseUrl"], "http://127.0.0.1:18080");
    assert!(stdout.get("token").is_none());
    let config: Value = serde_json::from_slice(&std::fs::read(&path).unwrap()).unwrap();
    assert_eq!(config["token"].as_str().unwrap().len(), 64);
    assert!(config["clientId"].as_str().unwrap().len() >= 32);
    assert!(!String::from_utf8_lossy(&output.stdout).contains(config["token"].as_str().unwrap()));
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(&path).unwrap().permissions().mode() & 0o777,
            0o600
        );
    }
}

#[tokio::test]
async fn operation_commands_use_only_http_and_emit_operation_json() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let output = run(
        &config,
        &[
            "load", "--grind", "830", "--motor", "1200", "--feed", "100", "--json",
        ],
        None,
    )
    .await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    let operation: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(operation["kind"], "loadParameters");
    assert_eq!(operation["state"], "queued");
    let requests = requests.lock().unwrap();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].0, "POST");
    assert_eq!(requests[0].1, "/v1/operations");
}

#[tokio::test]
async fn cli_exit_codes_cover_auth_conflict_network_and_failed_operation() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, _) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let unauthorized = run(&config, &["status", "--json"], Some("bad-token")).await;
    assert_eq!(unauthorized.status.code(), Some(3));
    assert_eq!(
        serde_json::from_slice::<Value>(&unauthorized.stdout).unwrap()["code"],
        "unauthorized"
    );
    let failed = run(&config, &["operation", "failed", "--json"], None).await;
    assert_eq!(failed.status.code(), Some(6));

    let conflict_config = directory.path().join("conflict.json");
    let (conflict_url, _) = fake_server(true).await;
    initialize(&conflict_config, &conflict_url).await;
    let conflict = run(&conflict_config, &["stop", "--json"], None).await;
    assert_eq!(conflict.status.code(), Some(4));
    assert_eq!(
        serde_json::from_slice::<Value>(&conflict.stdout).unwrap()["code"],
        "operation_conflict"
    );

    let network_config = directory.path().join("network.json");
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let unavailable_url = format!("http://{}", listener.local_addr().unwrap());
    drop(listener);
    initialize(&network_config, &unavailable_url).await;
    let unavailable = run(&network_config, &["status", "--json"], None).await;
    assert_eq!(unavailable.status.code(), Some(5));
    assert_eq!(
        serde_json::from_slice::<Value>(&unavailable.stdout).unwrap()["code"],
        "device_unreachable"
    );
}

#[tokio::test]
async fn every_device_and_operation_command_uses_the_shared_http_contract() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let cases = [
        (vec!["devices", "scan", "--json"], "discover"),
        (
            vec![
                "devices",
                "select",
                "--discovery",
                "discovery-id",
                "--candidate",
                "candidate-id",
                "--json",
            ],
            "bind",
        ),
        (
            vec!["start", "--parameters-revision", "revision-1", "--json"],
            "smartStart",
        ),
        (
            vec![
                "recheck", "--grind", "830", "--motor", "1200", "--feed", "100", "--json",
            ],
            "recheck",
        ),
        (vec!["stop", "--json"], "stop"),
    ];
    for (args, kind) in cases {
        let output = run(&config, &args, None).await;
        assert_eq!(
            output.status.code(),
            Some(0),
            "{}: {}",
            args.join(" "),
            String::from_utf8_lossy(&output.stderr)
        );
        let operation: Value = serde_json::from_slice(&output.stdout).unwrap();
        assert_eq!(operation["kind"], kind);
        assert_eq!(operation["state"], "queued");
    }
    let show = run(&config, &["devices", "show", "--json"], None).await;
    assert_eq!(show.status.code(), Some(0));
    assert_eq!(
        serde_json::from_slice::<Value>(&show.stdout).unwrap()["binding"]["state"],
        "unbound"
    );
    let requests = requests.lock().unwrap();
    assert!(requests.iter().all(|(method, path, _)| {
        (method == "POST" && path == "/v1/operations") || (method == "GET" && path == "/v1/status")
    }));
}

#[tokio::test]
async fn wait_can_observe_success_and_token_rotate_has_a_dedicated_json_response() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let waited = run(&config, &["stop", "--wait", "1", "--json"], None).await;
    assert_eq!(
        waited.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&waited.stderr)
    );
    assert_eq!(
        serde_json::from_slice::<Value>(&waited.stdout).unwrap()["state"],
        "succeeded"
    );
    assert_eq!(
        requests
            .lock()
            .unwrap()
            .iter()
            .filter(|(method, _, _)| method == "GET")
            .count(),
        1
    );

    let rotated = run(&config, &["token", "rotate", "--json"], None).await;
    assert_eq!(rotated.status.code(), Some(0));
    assert_eq!(
        serde_json::from_slice::<Value>(&rotated.stdout).unwrap()["token"],
        "new-token-0123456789abcdef0123456789"
    );
}

#[tokio::test]
async fn diagnostics_commands_use_http_and_clear_without_yes_makes_no_request() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;

    for (args, enabled) in [
        (&["diagnostics", "status", "--json"][..], false),
        (&["diagnostics", "enable", "--json"][..], true),
        (&["diagnostics", "disable", "--json"][..], false),
    ] {
        let output = run(&config, args, None).await;
        assert_eq!(output.status.code(), Some(0), "{}", args.join(" "));
        assert_eq!(
            serde_json::from_slice::<Value>(&output.stdout).unwrap()["enabled"],
            enabled
        );
    }
    let before_clear = requests.lock().unwrap().len();
    let refused = run(&config, &["diagnostics", "clear", "--json"], None).await;
    assert_eq!(refused.status.code(), Some(2));
    assert_eq!(requests.lock().unwrap().len(), before_clear);

    let cleared = run(&config, &["diagnostics", "clear", "--yes", "--json"], None).await;
    assert_eq!(cleared.status.code(), Some(0));
    assert_eq!(
        serde_json::from_slice::<Value>(&cleared.stdout).unwrap()["enabled"],
        true
    );
    let requests = requests.lock().unwrap();
    let methods_paths = requests
        .iter()
        .map(|(method, path, _)| (method.as_str(), path.as_str()))
        .collect::<Vec<_>>();
    assert_eq!(
        methods_paths,
        [
            ("GET", "/v1/diagnostics"),
            ("PUT", "/v1/diagnostics"),
            ("PUT", "/v1/diagnostics"),
            ("DELETE", "/v1/diagnostics/events"),
        ]
    );
    assert!(requests.iter().all(|(_, _, token)| {
        token.as_deref() == Some("Bearer test-token-0123456789abcdef0123456789")
    }));
}

#[tokio::test]
async fn diagnostics_export_creates_a_private_new_file_and_refuses_replacement() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let output_path = directory.path().join("diagnostics.zip");
    let output = run(
        &config,
        &[
            "diagnostics",
            "export",
            "--output",
            output_path.to_str().unwrap(),
            "--json",
        ],
        None,
    )
    .await;
    assert_eq!(
        output.status.code(),
        Some(0),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    let result: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(result["output"], output_path.to_str().unwrap());
    assert_eq!(result["bytes"], 22);
    let mut expected_zip = vec![0x50, 0x4b, 0x05, 0x06];
    expected_zip.extend_from_slice(&[0; 18]);
    assert_eq!(std::fs::read(&output_path).unwrap(), expected_zip);
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        assert_eq!(
            std::fs::metadata(&output_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
    }
    assert!(
        !String::from_utf8_lossy(&output.stdout).contains("test-token-0123456789abcdef0123456789")
    );

    std::fs::write(&output_path, b"keep-existing-data").unwrap();
    let second = run(
        &config,
        &[
            "diagnostics",
            "export",
            "--output",
            output_path.to_str().unwrap(),
            "--json",
        ],
        None,
    )
    .await;
    assert_eq!(second.status.code(), Some(2));
    assert_eq!(std::fs::read(&output_path).unwrap(), b"keep-existing-data");
    assert_eq!(
        requests.lock().unwrap().len(),
        1,
        "an existing target is rejected before HTTP"
    );

    let unavailable_config = directory.path().join("unavailable.json");
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let unavailable_url = format!("http://{}", listener.local_addr().unwrap());
    drop(listener);
    initialize(&unavailable_config, &unavailable_url).await;
    let failed_path = directory.path().join("failed.zip");
    let failed = run(
        &unavailable_config,
        &[
            "diagnostics",
            "export",
            "--output",
            failed_path.to_str().unwrap(),
            "--json",
        ],
        None,
    )
    .await;
    assert_eq!(failed.status.code(), Some(5));
    assert!(
        !failed_path.exists(),
        "a failed HTTP export leaves no success-looking file"
    );
}

#[tokio::test]
async fn incomplete_or_out_of_range_parameters_exit_with_usage_error() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    initialize(&config, "http://127.0.0.1:18080").await;
    for args in [
        &["load", "--grind", "830", "--motor", "1200"][..],
        &[
            "load", "--grind", "1501", "--motor", "1200", "--feed", "100",
        ][..],
        &["recheck", "--grind", "830", "--motor", "1200"][..],
    ] {
        let output = run(&config, args, None).await;
        assert_eq!(output.status.code(), Some(2), "{}", args.join(" "));
    }
}

#[tokio::test]
async fn devices_scan_wait_timeout_is_non_cancelling() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let output = run(&config, &["devices", "scan", "--wait", "0", "--json"], None).await;
    assert_eq!(output.status.code(), Some(7));
    assert_eq!(
        serde_json::from_slice::<Value>(&output.stdout).unwrap()["kind"],
        "discover"
    );
    let requests = requests.lock().unwrap();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].0, "POST");
}

#[tokio::test]
async fn wait_timeout_exits_seven_without_cancelling_the_operation() {
    let directory = tempfile::tempdir().unwrap();
    let config = directory.path().join("config.json");
    let (base_url, requests) = fake_server(false).await;
    initialize(&config, &base_url).await;
    let output = run(&config, &["stop", "--wait", "0", "--json"], None).await;
    assert_eq!(output.status.code(), Some(7));
    let operation: Value = serde_json::from_slice(&output.stdout).unwrap();
    assert_eq!(operation["state"], "queued");
    assert!(String::from_utf8_lossy(&output.stderr).contains("remains"));
    let requests = requests.lock().unwrap();
    assert_eq!(requests.len(), 1);
    assert_eq!(requests[0].0, "POST");
    assert!(requests.iter().all(|request| request.0 != "DELETE"));
}
