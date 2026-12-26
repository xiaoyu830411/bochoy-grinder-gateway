use async_trait::async_trait;
use bochoy_gateway::{
    device::{
        Binding, BleConnection, BleTransport, DeviceManager, DiscoveredDevice, NoopJournal,
        Notification, TransportError,
    },
    diagnostics::{
        DiagnosticCategory, DiagnosticEvent, DiagnosticRecorder, DiagnosticSink,
        DiagnosticSinkError, DiagnosticStore, SystemClock,
    },
    models::{CreateOperation, OperationKind, OperationState},
    protocol::{BootCommand, Characteristic, Parameters},
    service::Gateway,
    store::Repository,
};
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::Duration,
};

#[derive(Default)]
struct State {
    values: HashMap<Characteristic, u16>,
    writes: Vec<(Characteristic, u16)>,
    disconnects: usize,
    idle_notifications: usize,
    fail_disconnect: bool,
    discover_error: Option<TransportError>,
}

#[derive(Clone, Default)]
struct FakeTransport(Arc<Mutex<State>>);

struct FakeConnection {
    generation: u64,
    state: Arc<Mutex<State>>,
    connected: bool,
}

#[async_trait]
impl BleTransport for FakeTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        if let Some(error) = self.0.lock().unwrap().discover_error {
            return Err(error);
        }
        Ok(vec![])
    }

    async fn connect(
        &self,
        _platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        Ok(Box::new(FakeConnection {
            generation,
            state: self.0.clone(),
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
        Ok(self
            .state
            .lock()
            .unwrap()
            .values
            .get(&characteristic)
            .copied()
            .unwrap_or(0)
            .to_be_bytes()
            .to_vec())
    }

    async fn write(
        &self,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), TransportError> {
        let mut state = self.state.lock().unwrap();
        state.writes.push((characteristic, value));
        if characteristic == Characteristic::TfAngle {
            state.values.insert(Characteristic::ServoAngle, value);
        }
        state.values.insert(characteristic, value);
        Ok(())
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        let notification = {
            let mut state = self.state.lock().unwrap();
            if state.idle_notifications > 0 {
                state.idle_notifications -= 1;
                Some(Notification {
                    generation: self.generation,
                    characteristic: Characteristic::SysState,
                    bytes: 0u16.to_be_bytes().to_vec(),
                })
            } else {
                None
            }
        };
        if let Some(notification) = notification {
            return Ok(notification);
        }
        std::future::pending().await
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        self.connected = false;
        let mut state = self.state.lock().unwrap();
        state.disconnects += 1;
        if state.fail_disconnect {
            Err(TransportError::Other)
        } else {
            Ok(())
        }
    }
}

#[derive(Default)]
struct MemorySink(Mutex<Vec<DiagnosticEvent>>);

impl DiagnosticSink for MemorySink {
    fn record(&self, event: DiagnosticEvent) -> Result<(), DiagnosticSinkError> {
        self.0.lock().unwrap().push(event);
        Ok(())
    }
}

struct FailingSink;

impl DiagnosticSink for FailingSink {
    fn record(&self, _event: DiagnosticEvent) -> Result<(), DiagnosticSinkError> {
        Err(DiagnosticSinkError)
    }
}

fn manager(transport: &FakeTransport) -> DeviceManager {
    DeviceManager::with_notification_gap(
        Arc::new(transport.clone()),
        Some(Binding {
            display_name: "CRYSTAL-FAKE".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::ZERO,
    )
}

fn initialize(transport: &FakeTransport) {
    let mut state = transport.0.lock().unwrap();
    state.values.insert(Characteristic::SysState, 0);
    state.values.insert(Characteristic::ServoAngle, 700);
    state.values.insert(Characteristic::MtRpm, 0);
    state.values.insert(Characteristic::XdRpm, 0);
}

async fn load(manager: &DeviceManager) -> Result<(), String> {
    let (_sender, stop) = tokio::sync::watch::channel(false);
    manager
        .load_parameters(
            "op-diagnostics",
            &Parameters::new(831, 1200, 100).unwrap(),
            &NoopJournal,
            stop,
        )
        .await
        .map(|_| ())
        .map_err(|error| error.code().to_string())
}

#[tokio::test]
async fn failing_diagnostic_sink_does_not_change_the_device_result_or_write_sequence() {
    let transport = FakeTransport::default();
    initialize(&transport);
    let manager = manager(&transport);
    manager.set_diagnostics(Arc::new(FailingSink));

    load(&manager).await.unwrap();
    assert_eq!(
        transport.0.lock().unwrap().writes,
        [
            (Characteristic::TfAngle, 831),
            (Characteristic::BootSign, BootCommand::Apply.value()),
            (Characteristic::MtRpm, 1200),
            (Characteristic::XdRpm, 100),
        ]
    );
    assert_eq!(transport.0.lock().unwrap().disconnects, 1);
}

#[tokio::test]
async fn bounded_recorder_persists_device_evidence_without_changing_the_operation_result() {
    let transport = FakeTransport::default();
    initialize(&transport);
    let manager = manager(&transport);
    let store = DiagnosticStore::in_memory(Arc::new(SystemClock));
    store.set_enabled(true).unwrap();
    let recorder = Arc::new(DiagnosticRecorder::new(store.clone()));
    manager.set_diagnostics(recorder.clone());

    load(&manager).await.unwrap();
    recorder.flush();
    assert!(store.status().event_count >= 6);
    assert_eq!(transport.0.lock().unwrap().writes.len(), 4);

    for _ in 0..2_048 {
        let _ = recorder.record(DiagnosticEvent::new(
            bochoy_gateway::diagnostics::DiagnosticLevel::Debug,
            DiagnosticCategory::Diagnostics,
            "queue-pressure",
        ));
    }
    recorder.flush();
    assert!(store.status().event_count <= 2_048 + 32);
}

#[tokio::test]
async fn passive_gatt_and_release_events_have_structured_correlation_and_bounded_values() {
    let transport = FakeTransport::default();
    initialize(&transport);
    let manager = manager(&transport);
    let sink = Arc::new(MemorySink::default());
    manager.set_diagnostics(sink.clone());

    load(&manager).await.unwrap();
    let events = sink.0.lock().unwrap();
    let read = events
        .iter()
        .find(|event| event.category == DiagnosticCategory::Gatt && event.event == "gattRead")
        .unwrap();
    assert_eq!(read.connection_generation, Some(1));
    assert_eq!(read.details["characteristic"], "sysState");
    assert!(read.details["valueHex"].as_str().unwrap().len() <= 4);
    let write = events
        .iter()
        .find(|event| event.event == "gattWrite" && event.details["characteristic"] == "tfAngle")
        .unwrap();
    assert_eq!(write.operation_id.as_deref(), Some("op-diagnostics"));
    assert_eq!(write.details["valueHex"], "033f");
    assert!(events
        .iter()
        .any(|event| event.category == DiagnosticCategory::Release
            && event.event == "releaseConfirmed"));
}

#[tokio::test]
async fn unconfirmed_release_is_logged_without_replacing_the_safety_error() {
    let transport = FakeTransport::default();
    initialize(&transport);
    transport.0.lock().unwrap().fail_disconnect = true;
    let manager = manager(&transport);
    let sink = Arc::new(MemorySink::default());
    manager.set_diagnostics(sink.clone());

    assert_eq!(load(&manager).await.unwrap_err(), "release_unconfirmed");
    let events = sink.0.lock().unwrap();
    let failed = events
        .iter()
        .find(|event| event.event == "releaseFailed")
        .unwrap();
    assert_eq!(failed.connection_generation, Some(1));
    assert_eq!(failed.details["errorCode"], "release_unconfirmed");
}

#[tokio::test]
async fn natural_notifications_are_recorded_with_bounded_gatt_values() {
    let transport = FakeTransport::default();
    initialize(&transport);
    transport.0.lock().unwrap().idle_notifications = 1;
    let manager = manager(&transport);
    let sink = Arc::new(MemorySink::default());
    manager.set_diagnostics(sink.clone());

    load(&manager).await.unwrap();
    let events = sink.0.lock().unwrap();
    let notification = events
        .iter()
        .find(|event| event.event == "notificationReceived")
        .unwrap();
    assert_eq!(notification.connection_generation, Some(1));
    assert_eq!(notification.details["characteristic"], "sysState");
    assert_eq!(notification.details["valueHex"], "0000");
}

#[tokio::test]
async fn abnormal_discovery_uses_the_existing_bluetooth_unavailable_operation_code() {
    let transport = FakeTransport::default();
    transport.0.lock().unwrap().discover_error = Some(TransportError::Unavailable);
    let manager = manager(&transport);
    let error = manager.discover().await.unwrap_err();
    assert_eq!(error.code(), "bluetooth_unavailable");
}

#[tokio::test]
async fn operation_scan_and_connection_events_share_public_operation_correlation() {
    let transport = FakeTransport::default();
    initialize(&transport);
    let repository = Arc::new(Repository::open(":memory:").unwrap());
    repository
        .save_binding(&Binding {
            display_name: "CRYSTAL-FAKE".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        })
        .unwrap();
    let store = DiagnosticStore::in_memory(Arc::new(SystemClock));
    store.set_enabled(true).unwrap();
    let gateway =
        Gateway::new_with_diagnostics(repository, Arc::new(transport), store.clone()).unwrap();
    gateway.start();

    let request = |kind, client_request_id: &str| CreateOperation {
        client_id: "diagnostics-test".into(),
        client_request_id: client_request_id.into(),
        kind,
        parameters: None,
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    };
    let (discovery, _) = gateway
        .submit(request(OperationKind::Discover, "client-discovery"))
        .await
        .unwrap();
    let (load, _) = gateway
        .submit(request(OperationKind::Recheck, "client-load"))
        .await
        .unwrap();

    let completed = tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            let discovery_done = gateway
                .operation(&discovery.operation_id)
                .unwrap()
                .unwrap()
                .state
                == OperationState::Succeeded;
            let load_done = gateway
                .operation(&load.operation_id)
                .unwrap()
                .unwrap()
                .state
                == OperationState::Succeeded;
            let events = store.snapshot().events;
            let finished = events.iter().any(|event| {
                event.event == "operationFinished"
                    && event.operation_id.as_deref() == Some(load.operation_id.as_str())
            });
            if discovery_done && load_done && finished {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await;
    assert!(
        completed.is_ok(),
        "discovery={:?} load={:?} events={:?}",
        gateway.operation(&discovery.operation_id).unwrap(),
        gateway.operation(&load.operation_id).unwrap(),
        store.snapshot().events,
    );

    let events = store.snapshot().events;
    let started = events
        .iter()
        .find(|event| {
            event.event == "operationStarted"
                && event.operation_id.as_deref() == Some(load.operation_id.as_str())
        })
        .unwrap();
    assert_eq!(started.details["clientRequestId"], "client-load");
    assert_eq!(started.details["phase"], "preflight");
    let finished = events
        .iter()
        .find(|event| {
            event.event == "operationFinished"
                && event.operation_id.as_deref() == Some(load.operation_id.as_str())
        })
        .unwrap();
    assert_eq!(finished.details["phase"], "completed");
    assert_eq!(finished.details["terminalState"], "succeeded");
    assert!(finished.elapsed_millis.is_some());
    assert!(events.iter().any(|event| {
        event.event == "scanStarted"
            && event.operation_id.as_deref() == Some(discovery.operation_id.as_str())
    }));
    let scan = events
        .iter()
        .find(|event| {
            event.event == "scanFinished"
                && event.operation_id.as_deref() == Some(discovery.operation_id.as_str())
        })
        .unwrap();
    assert_eq!(scan.details["rawDeviceCount"], 0);
    assert_eq!(scan.details["matchedDeviceCount"], 0);
    assert!(events.iter().any(|event| {
        event.event == "connectionReady"
            && event.operation_id.as_deref() == Some(load.operation_id.as_str())
            && event.connection_generation == Some(1)
    }));
}
