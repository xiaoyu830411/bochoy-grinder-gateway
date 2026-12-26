use async_trait::async_trait;
use bochoy_gateway::{
    config::{LocalConfig, TokenManager},
    device::{BleConnection, BleTransport, DiscoveredDevice, Notification, TransportError},
    protocol::{BootCommand, Characteristic},
    runtime::serve_with_transport,
};
use std::{
    collections::VecDeque,
    path::PathBuf,
    process::Stdio,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::process::Command;

#[derive(Default)]
struct FakeDevice {
    sys: u16,
    servo: u16,
    motor: u16,
    feed: u16,
    writes: Vec<(Characteristic, u16)>,
}

#[derive(Clone, Default)]
struct FakeTransport {
    device: Arc<Mutex<FakeDevice>>,
}

struct FakeConnection {
    generation: u64,
    device: Arc<Mutex<FakeDevice>>,
    notifications: Mutex<VecDeque<Notification>>,
    connected: bool,
}

impl FakeConnection {
    fn notify(&self, state: u16) {
        self.notifications.lock().unwrap().push_back(Notification {
            generation: self.generation,
            characteristic: Characteristic::SysState,
            bytes: state.to_be_bytes().to_vec(),
        });
    }
}

#[async_trait]
impl BleTransport for FakeTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(vec![DiscoveredDevice {
            platform_device_id: "contract-fake-device".into(),
            adapter_id: None,
            display_name: Some("Fake CRYSTAL".into()),
        }])
    }

    async fn connect(
        &self,
        platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        assert_eq!(platform_device_id, "contract-fake-device");
        let mut device = self.device.lock().unwrap();
        if device.motor == 0 && device.feed == 0 {
            device.servo = 830;
            device.motor = 1200;
            device.feed = 100;
        }
        drop(device);
        Ok(Box::new(FakeConnection {
            generation,
            device: self.device.clone(),
            notifications: Mutex::new(VecDeque::new()),
            connected: true,
        }))
    }
}

#[async_trait]
impl BleConnection for FakeConnection {
    fn generation(&self) -> u64 {
        self.generation
    }

    fn is_connected(&self) -> bool {
        self.connected
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        let device = self.device.lock().unwrap();
        let value = match characteristic {
            Characteristic::SysState => device.sys,
            Characteristic::ServoAngle => device.servo,
            Characteristic::MtRpm => device.motor,
            Characteristic::XdRpm => device.feed,
            _ => return Err(TransportError::Other),
        };
        Ok(value.to_be_bytes().to_vec())
    }

    async fn write(
        &self,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), TransportError> {
        let mut device = self.device.lock().unwrap();
        device.writes.push((characteristic, value));
        match (characteristic, value) {
            (Characteristic::TfAngle, value) => device.servo = value,
            (Characteristic::MtRpm, value) => device.motor = value,
            (Characteristic::XdRpm, value) => {
                device.feed = value;
                if device.sys == 1 {
                    device.sys = 0;
                    drop(device);
                    self.notify(0);
                }
            }
            (Characteristic::BootSign, value) if value == BootCommand::Apply.value() => {
                device.sys = 1;
                drop(device);
                self.notify(1);
            }
            (Characteristic::BootSign, value) if value == BootCommand::SmartStart.value() => {
                device.sys = 1;
                drop(device);
                self.notify(1);
            }
            (Characteristic::BootSign, value) if value == BootCommand::Stop.value() => {
                device.sys = 0;
                drop(device);
                self.notify(0);
            }
            _ => {}
        }
        Ok(())
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        if let Some(notification) = self.notifications.lock().unwrap().pop_front() {
            return Ok(notification);
        }
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        self.connected = false;
        Ok(())
    }
}

fn config(listen: String, database_path: PathBuf) -> LocalConfig {
    LocalConfig {
        base_url: "http://127.0.0.1:18080".into(),
        client_id: "generic-loopback-test".into(),
        listen,
        allow_remote: false,
        database_path,
        token: "generic-loopback-test-token".into(),
    }
}

#[tokio::test]
async fn generic_http_client_completes_against_rust_http_and_fake_transport() {
    let directory = tempfile::tempdir().unwrap();
    let reservation = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let address = reservation.local_addr().unwrap();
    drop(reservation);
    let base_url = format!("http://{address}");
    let token = "generic-loopback-test-token";
    let transport = FakeTransport::default();
    let device = transport.device.clone();
    let (shutdown, shutdown_receiver) = tokio::sync::oneshot::channel();
    let server = tokio::spawn(serve_with_transport(
        config(address.to_string(), directory.path().join("gateway.sqlite")),
        Arc::new(TokenManager::in_memory(token)),
        Arc::new(transport),
        async move {
            let _ = shutdown_receiver.await;
        },
    ));

    let http = reqwest::Client::new();
    tokio::time::timeout(Duration::from_secs(2), async {
        loop {
            if let Ok(response) = http.get(format!("{base_url}/health")).send().await {
                if response.status() == reqwest::StatusCode::OK {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .unwrap();

    let script = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/conformance/live_client.js")
        .canonicalize()
        .unwrap();
    let mut command = Command::new("node");
    command
        .arg(script)
        .env("BOCHOY_FAKE_DEVICE", "1")
        .env("BOCHOY_GATEWAY_URL", &base_url)
        .env("BOCHOY_GATEWAY_TOKEN", token)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    let output = tokio::time::timeout(Duration::from_secs(20), command.output())
        .await
        .expect("generic HTTP client timed out")
        .unwrap();
    let stdout = String::from_utf8(output.stdout).unwrap();
    let stderr = String::from_utf8(output.stderr).unwrap();
    assert!(
        output.status.success(),
        "generic HTTP client failed with status {:?}: {stderr}",
        output.status.code()
    );
    let report: serde_json::Value = serde_json::from_str(stdout.trim()).unwrap();
    assert_eq!(report["result"], "ok");
    assert_eq!(report["client"], "generic-http-contract");
    assert_eq!(report["stops"], 1);
    assert_eq!(report["operations"]["discover"], "succeeded");
    assert_eq!(report["operations"]["bind"], "succeeded");
    assert_eq!(report["operations"]["recheck"], "succeeded");
    assert_eq!(report["operations"]["loadParameters"], "succeeded");
    assert_eq!(report["operations"]["smartStart"], "cancelled");
    assert_eq!(report["operations"]["stop"], "succeeded");

    shutdown.send(()).unwrap();
    tokio::time::timeout(Duration::from_secs(2), server)
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    let writes = &device.lock().unwrap().writes;
    assert!(
        !writes.contains(&(Characteristic::TfAngle, 831)),
        "830 to 831 must use the shared +/-1 zero-write path: {writes:?}"
    );
    assert!(!writes.iter().any(|(characteristic, value)| {
        *characteristic == Characteristic::BootSign && *value == BootCommand::Apply.value()
    }));
    assert!(writes.contains(&(Characteristic::BootSign, BootCommand::SmartStart.value())));
    assert!(writes.contains(&(Characteristic::BootSign, BootCommand::Stop.value())));
}

#[ignore = "explicit external fake HTTP service"]
#[tokio::test]
async fn external_fake_http_service() {
    let directory = tempfile::tempdir().unwrap();
    let address = "127.0.0.1:18080";
    let base_url = format!("http://{address}");
    let token = "gateway-external-fake-test-token-0123456789";
    let server = tokio::spawn(serve_with_transport(
        config(address.into(), directory.path().join("gateway.sqlite")),
        Arc::new(TokenManager::in_memory(token)),
        Arc::new(FakeTransport::default()),
        async move {
            tokio::signal::ctrl_c().await.unwrap();
        },
    ));

    let http = reqwest::Client::new();
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            if let Ok(response) = http.get(format!("{base_url}/health")).send().await {
                if response.status() == reqwest::StatusCode::OK {
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
    })
    .await
    .expect("external fake HTTP service did not start");

    println!("BOCHOY_GATEWAY_URL={base_url}");
    println!("BOCHOY_GATEWAY_TOKEN={token}");
    println!("Synthetic fake transport only; press Ctrl-C to stop.");
    server.await.unwrap().unwrap();
}
