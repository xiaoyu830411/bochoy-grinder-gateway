use async_trait::async_trait;
use bochoy_gateway::{
    config::{LocalConfig, TokenManager},
    device::{
        Binding, BleConnection, BleTransport, DiscoveredDevice, Notification, TransportError,
    },
    diagnostics::{DiagnosticStore, SystemClock},
    models::{CreateOperation, OperationKind, OperationPhase, OperationState, Ready},
    protocol::{Characteristic, Parameters},
    runtime::serve_with_transport,
    service::Gateway,
    store::Repository,
};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};

#[derive(Default)]
struct Calls {
    scans: usize,
    connects: usize,
    reads: usize,
    writes: usize,
    disconnects: usize,
}

#[derive(Clone, Default)]
struct CountingTransport(Arc<Mutex<Calls>>);

struct NeverConnection(Arc<Mutex<Calls>>);

#[async_trait]
impl BleTransport for CountingTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        self.0.lock().unwrap().scans += 1;
        Ok(vec![])
    }

    async fn connect(
        &self,
        _id: &str,
        _generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.0.lock().unwrap().connects += 1;
        Ok(Box::new(NeverConnection(self.0.clone())))
    }
}

#[async_trait]
impl BleConnection for NeverConnection {
    fn generation(&self) -> u64 {
        1
    }
    fn is_connected(&self) -> bool {
        true
    }
    async fn read(&self, _characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        self.0.lock().unwrap().reads += 1;
        Err(TransportError::Other)
    }
    async fn write(
        &self,
        _characteristic: Characteristic,
        _value: u16,
    ) -> Result<(), TransportError> {
        self.0.lock().unwrap().writes += 1;
        Err(TransportError::NotWritten)
    }
    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        Err(TransportError::Disconnected)
    }
    async fn disconnect(&mut self) -> Result<(), TransportError> {
        Ok(())
    }
}

#[derive(Clone, Default)]
struct ShutdownTransport(Arc<Mutex<Calls>>, bool);

struct RunningConnection {
    generation: u64,
    calls: Arc<Mutex<Calls>>,
    connected: bool,
    fail_release: bool,
}

#[async_trait]
impl BleTransport for ShutdownTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(vec![])
    }

    async fn connect(
        &self,
        _id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.0.lock().unwrap().connects += 1;
        Ok(Box::new(RunningConnection {
            generation,
            calls: self.0.clone(),
            connected: true,
            fail_release: self.1,
        }))
    }
}

#[async_trait]
impl BleConnection for RunningConnection {
    fn generation(&self) -> u64 {
        self.generation
    }

    fn is_connected(&self) -> bool {
        self.connected
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        self.calls.lock().unwrap().reads += 1;
        let value: u16 = match characteristic {
            Characteristic::SysState => 0,
            Characteristic::ServoAngle => 830,
            Characteristic::MtRpm => 1200,
            Characteristic::XdRpm => 100,
            _ => 0,
        };
        Ok(value.to_be_bytes().to_vec())
    }

    async fn write(
        &self,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), TransportError> {
        assert_eq!((characteristic, value), (Characteristic::BootSign, 3));
        self.calls.lock().unwrap().writes += 1;
        Ok(())
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        self.connected = false;
        self.calls.lock().unwrap().disconnects += 1;
        if self.fail_release {
            Err(TransportError::Other)
        } else {
            Ok(())
        }
    }
}

#[derive(Clone, Default)]
struct InterruptedReleaseTransport(Arc<Mutex<Calls>>);

struct InterruptedReleaseConnection {
    generation: u64,
    calls: Arc<Mutex<Calls>>,
}

#[async_trait]
impl BleTransport for InterruptedReleaseTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(vec![])
    }

    async fn connect(
        &self,
        _id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        Ok(Box::new(InterruptedReleaseConnection {
            generation,
            calls: self.0.clone(),
        }))
    }
}

#[async_trait]
impl BleConnection for InterruptedReleaseConnection {
    fn generation(&self) -> u64 {
        self.generation
    }

    fn is_connected(&self) -> bool {
        true
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        let value: u16 = match characteristic {
            Characteristic::SysState => 0,
            Characteristic::ServoAngle => 830,
            Characteristic::MtRpm => 1200,
            Characteristic::XdRpm => 100,
            _ => return Err(TransportError::Other),
        };
        Ok(value.to_be_bytes().to_vec())
    }

    async fn write(
        &self,
        _characteristic: Characteristic,
        _value: u16,
    ) -> Result<(), TransportError> {
        Err(TransportError::NotWritten)
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        let attempt = {
            let mut calls = self.calls.lock().unwrap();
            calls.disconnects += 1;
            calls.disconnects
        };
        if attempt == 1 {
            std::future::pending().await
        }
        Ok(())
    }
}

fn config(listen: String, database_path: std::path::PathBuf) -> LocalConfig {
    LocalConfig {
        base_url: "http://127.0.0.1:18080".into(),
        client_id: "runtime-test".into(),
        listen,
        allow_remote: false,
        database_path,
        token: "runtime-test-token-0123456789abcdef".into(),
    }
}

#[tokio::test]
async fn listener_conflict_prevents_repository_recovery_and_all_ble_execution() {
    let directory = tempfile::tempdir().unwrap();
    let occupied = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let transport = CountingTransport::default();
    let calls = transport.0.clone();
    let tokens = Arc::new(TokenManager::in_memory(
        "runtime-test-token-0123456789abcdef",
    ));
    let result = tokio::time::timeout(
        Duration::from_secs(1),
        serve_with_transport(
            config(
                occupied.local_addr().unwrap().to_string(),
                directory.path().join("gateway.sqlite"),
            ),
            tokens,
            Arc::new(transport),
            std::future::pending(),
        ),
    )
    .await
    .unwrap();
    assert_eq!(result.unwrap_err().code, "invalid_request");
    assert!(!directory.path().join("gateway.sqlite").exists());
    let calls = calls.lock().unwrap();
    assert_eq!(
        (calls.scans, calls.connects, calls.reads, calls.writes),
        (0, 0, 0, 0)
    );
}

#[tokio::test]
async fn injected_runtime_starts_and_shuts_down_without_ble() {
    let directory = tempfile::tempdir().unwrap();
    let transport = CountingTransport::default();
    let calls = transport.0.clone();
    let tokens = Arc::new(TokenManager::in_memory(
        "runtime-test-token-0123456789abcdef",
    ));
    tokio::time::timeout(
        Duration::from_secs(1),
        serve_with_transport(
            config(
                "127.0.0.1:0".into(),
                directory.path().join("gateway.sqlite"),
            ),
            tokens,
            Arc::new(transport),
            async {},
        ),
    )
    .await
    .unwrap()
    .unwrap();
    assert!(directory.path().join("gateway.sqlite").exists());
    let calls = calls.lock().unwrap();
    assert_eq!(
        (calls.scans, calls.connects, calls.reads, calls.writes),
        (0, 0, 0, 0)
    );
}

#[tokio::test]
async fn runtime_persists_the_diagnostics_switch_beside_existing_state_without_ble() {
    let directory = tempfile::tempdir().unwrap();
    let database = directory.path().join("gateway.sqlite");
    let reservation = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let base_url = format!("http://{address}");
    let token = "runtime-test-token-0123456789abcdef";
    let tokens = Arc::new(TokenManager::in_memory(token));
    let secrets = tokens.secret_history();
    let transport = CountingTransport::default();
    let calls = transport.0.clone();
    let (shutdown, shutdown_receiver) = tokio::sync::oneshot::channel();
    let task = tokio::spawn(serve_with_transport(
        config(address.to_string(), database),
        tokens,
        Arc::new(transport),
        async move {
            let _ = shutdown_receiver.await;
        },
    ));
    let http = reqwest::Client::new();
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if let Ok(response) = http.get(format!("{base_url}/health")).send().await {
                if response.status() == reqwest::StatusCode::OK {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    let updated = http
        .put(format!("{base_url}/v1/diagnostics"))
        .bearer_auth(token)
        .json(&serde_json::json!({"enabled": true}))
        .send()
        .await
        .unwrap();
    assert_eq!(updated.status(), reqwest::StatusCode::OK);
    assert_eq!(
        updated.json::<serde_json::Value>().await.unwrap()["enabled"],
        true
    );
    shutdown.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap()
        .unwrap();

    let store = DiagnosticStore::open(
        &directory.path().join("diagnostics"),
        Arc::new(SystemClock),
        secrets,
    )
    .unwrap();
    assert!(store.status().enabled);
    let calls = calls.lock().unwrap();
    assert_eq!(
        (calls.scans, calls.connects, calls.reads, calls.writes),
        (0, 0, 0, 0)
    );
}

#[tokio::test]
async fn graceful_shutdown_preserves_active_recovery_and_releases_the_lease_once() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("gateway.sqlite");
    let repository = Arc::new(Repository::open(&path).unwrap());
    repository
        .save_binding(&Binding {
            display_name: "Fake".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        })
        .unwrap();
    repository
        .save_ready(&Ready {
            parameters_revision: "revision-1".into(),
            parameters: Parameters::new(830, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    drop(repository);

    let reservation = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let base_url = format!("http://{address}");
    let token = "runtime-test-token-0123456789abcdef";
    let transport = ShutdownTransport::default();
    let calls = transport.0.clone();
    let (shutdown, shutdown_receiver) = tokio::sync::oneshot::channel();
    let task = tokio::spawn(serve_with_transport(
        config(address.to_string(), path.clone()),
        Arc::new(TokenManager::in_memory(token)),
        Arc::new(transport),
        async move {
            let _ = shutdown_receiver.await;
        },
    ));

    let http = reqwest::Client::new();
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if let Ok(response) = http.get(format!("{base_url}/health")).send().await {
                if response.status() == reqwest::StatusCode::OK {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    let accepted = http
        .post(format!("{base_url}/v1/operations"))
        .bearer_auth(token)
        .json(&serde_json::json!({
            "clientId": "shutdown-test",
            "clientRequestId": "start-before-shutdown",
            "kind": "smartStart",
            "parametersRevision": "revision-1"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(accepted.status(), reqwest::StatusCode::ACCEPTED);
    let operation: serde_json::Value = accepted.json().await.unwrap();
    let operation_id = operation["operationId"].as_str().unwrap().to_string();
    tokio::time::timeout(Duration::from_secs(1), async {
        while calls.lock().unwrap().writes != 1 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();

    shutdown.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(calls.lock().unwrap().disconnects, 1);
    let rejected = http
        .post(format!("{base_url}/v1/operations"))
        .bearer_auth(token)
        .json(&serde_json::json!({
            "clientId": "shutdown-test",
            "clientRequestId": "after-shutdown",
            "kind": "stop"
        }))
        .send()
        .await;
    assert!(
        rejected.is_err(),
        "the closed listener must not accept new operations"
    );

    let repository = Arc::new(Repository::open(&path).unwrap());
    let operation = repository.operation(&operation_id).unwrap().unwrap();
    assert_eq!(operation.state, OperationState::Running);
    assert!(repository.write_status(&operation_id).unwrap().0);
    let recovered =
        Gateway::new(repository.clone(), Arc::new(ShutdownTransport::default())).unwrap();
    let operation = recovered.operation(&operation_id).unwrap().unwrap();
    assert_eq!(operation.state, OperationState::Queued);
    assert_eq!(operation.phase, OperationPhase::Recovering);
    assert_eq!(operation.kind, OperationKind::SmartStart);
}

#[tokio::test]
async fn shutdown_retries_a_release_interrupted_with_the_executor() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("gateway.sqlite");
    let repository = Arc::new(Repository::open(&path).unwrap());
    repository
        .save_binding(&Binding {
            display_name: "Fake".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        })
        .unwrap();
    drop(repository);

    let reservation = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let base_url = format!("http://{address}");
    let token = "runtime-test-token-0123456789abcdef";
    let transport = InterruptedReleaseTransport::default();
    let calls = transport.0.clone();
    let (shutdown, shutdown_receiver) = tokio::sync::oneshot::channel();
    let task = tokio::spawn(serve_with_transport(
        config(address.to_string(), path),
        Arc::new(TokenManager::in_memory(token)),
        Arc::new(transport),
        async move {
            let _ = shutdown_receiver.await;
        },
    ));
    let http = reqwest::Client::new();
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if let Ok(response) = http.get(format!("{base_url}/health")).send().await {
                if response.status() == reqwest::StatusCode::OK {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .unwrap();
    let accepted = http
        .post(format!("{base_url}/v1/operations"))
        .bearer_auth(token)
        .json(&serde_json::json!({
            "clientId": "shutdown-test",
            "clientRequestId": "release-in-flight",
            "kind": "recheck"
        }))
        .send()
        .await
        .unwrap();
    assert_eq!(accepted.status(), reqwest::StatusCode::ACCEPTED);
    tokio::time::timeout(Duration::from_secs(1), async {
        while calls.lock().unwrap().disconnects != 1 {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();

    shutdown.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(1), task)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(calls.lock().unwrap().disconnects, 2);
}

#[tokio::test]
async fn shutdown_surfaces_release_unconfirmed_instead_of_claiming_success() {
    let directory = tempfile::tempdir().unwrap();
    let repository = Arc::new(Repository::open(directory.path().join("gateway.sqlite")).unwrap());
    repository
        .save_binding(&Binding {
            display_name: "Fake".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        })
        .unwrap();
    let transport = ShutdownTransport(Arc::new(Mutex::new(Calls::default())), true);
    let calls = transport.0.clone();
    let gateway = Gateway::new(repository, Arc::new(transport)).unwrap();
    gateway.start();
    let request: CreateOperation = serde_json::from_value(serde_json::json!({
        "clientId": "shutdown-test",
        "clientRequestId": "failed-release",
        "kind": "recheck"
    }))
    .unwrap();
    let (operation, _) = gateway.submit(request).await.unwrap();
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            if gateway
                .operation(&operation.operation_id)
                .unwrap()
                .unwrap()
                .state
                .is_terminal()
            {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    assert_eq!(calls.lock().unwrap().disconnects, 1);

    let error = gateway.shutdown().await.unwrap_err();
    assert_eq!(error.code, "release_unconfirmed");
    assert_eq!(calls.lock().unwrap().disconnects, 2);
}
