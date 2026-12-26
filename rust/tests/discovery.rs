use async_trait::async_trait;
use bochoy_gateway::{
    ble::{
        matches_crystal_local_name, AdapterTransport, DiscoveryAdapter, DiscoveryPeripheral,
        DiscoveryPlatform, PeripheralProperties,
    },
    device::{Binding, BleConnection, BleTransport, TransportError},
    diagnostics::{DiagnosticEvent, DiagnosticSink, DiagnosticSinkError},
};
use std::{
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::Notify;

#[test]
fn crystal_local_name_matching_is_case_sensitive_and_does_not_require_a_service_uuid() {
    for accepted in ["CRYSTAL-", "CRYSTAL-XXXX", "CRYSTAL-crystal-123"] {
        assert!(
            matches_crystal_local_name(Some(accepted)),
            "{accepted:?} must match without inspecting advertised services"
        );
    }
    for rejected in [
        None,
        Some(""),
        Some("crystal-XXXX"),
        Some("Crystal-XXXX"),
        Some("X-CRYSTAL-XXXX"),
        Some(" CRYSTAL-XXXX"),
    ] {
        assert!(
            !matches_crystal_local_name(rejected),
            "{rejected:?} must not match"
        );
    }
}

#[derive(Clone, Copy, Debug, PartialEq)]
enum Hang {
    None,
    Adapters,
    Start,
    Stop,
    Peripherals,
    Properties,
}

#[derive(Clone)]
struct FakePeripheral {
    id: String,
    names: Arc<Mutex<Vec<Option<String>>>>,
    connections: Arc<Mutex<Vec<String>>>,
    hang: Hang,
}

impl FakePeripheral {
    fn new(id: &str, name: Option<&str>, connections: &Arc<Mutex<Vec<String>>>) -> Self {
        Self {
            id: id.into(),
            names: Arc::new(Mutex::new(vec![name.map(str::to_string)])),
            connections: connections.clone(),
            hang: Hang::None,
        }
    }
}

#[async_trait]
impl DiscoveryPeripheral for FakePeripheral {
    fn id(&self) -> String {
        self.id.clone()
    }

    async fn properties(&self) -> Result<Option<PeripheralProperties>, TransportError> {
        if self.hang == Hang::Properties {
            std::future::pending::<()>().await;
        }
        let mut names = self.names.lock().unwrap();
        let local_name = if names.len() > 1 {
            names.remove(0)
        } else {
            names[0].clone()
        };
        Ok(Some(PeripheralProperties {
            local_name,
            name_source: Some("platformAvailable".into()),
            ..PeripheralProperties::default()
        }))
    }

    async fn connect(
        self: Box<Self>,
        _generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.connections.lock().unwrap().push(self.id.clone());
        Err(TransportError::Disconnected)
    }
}

struct FakeAdapter {
    id: String,
    peripherals: Vec<FakePeripheral>,
    hang: Hang,
    starts: Arc<Mutex<usize>>,
    stops: Arc<Mutex<usize>>,
    started_peer: Option<Arc<Notify>>,
    notify_peer: Option<Arc<Notify>>,
}

impl FakeAdapter {
    fn new(id: &str, peripherals: Vec<FakePeripheral>) -> Self {
        Self {
            id: id.into(),
            peripherals,
            hang: Hang::None,
            starts: Arc::new(Mutex::new(0)),
            stops: Arc::new(Mutex::new(0)),
            started_peer: None,
            notify_peer: None,
        }
    }
}

#[async_trait]
impl DiscoveryAdapter for FakeAdapter {
    fn id(&self) -> String {
        self.id.clone()
    }

    async fn start_scan(&self) -> Result<(), TransportError> {
        *self.starts.lock().unwrap() += 1;
        if let Some(notify) = &self.notify_peer {
            notify.notify_one();
        }
        if let Some(started) = &self.started_peer {
            started.notified().await;
        }
        if self.hang == Hang::Start {
            std::future::pending::<()>().await;
        }
        Ok(())
    }

    async fn stop_scan(&self) -> Result<(), TransportError> {
        *self.stops.lock().unwrap() += 1;
        if self.hang == Hang::Stop {
            std::future::pending::<()>().await;
        }
        Ok(())
    }

    async fn peripherals(&self) -> Result<Vec<Box<dyn DiscoveryPeripheral>>, TransportError> {
        if self.hang == Hang::Peripherals {
            std::future::pending::<()>().await;
        }
        Ok(self
            .peripherals
            .iter()
            .cloned()
            .map(|peripheral| Box::new(peripheral) as Box<dyn DiscoveryPeripheral>)
            .collect())
    }
}

struct FakePlatform {
    adapters: Vec<Arc<dyn DiscoveryAdapter>>,
    hang: Hang,
}

#[async_trait]
impl DiscoveryPlatform for FakePlatform {
    async fn adapters(&self) -> Result<Vec<Arc<dyn DiscoveryAdapter>>, TransportError> {
        if self.hang == Hang::Adapters {
            std::future::pending::<()>().await;
        }
        Ok(self.adapters.clone())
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

fn make_transport(
    adapters: Vec<Arc<dyn DiscoveryAdapter>>,
    hang: Hang,
) -> AdapterTransport<FakePlatform> {
    AdapterTransport::new(FakePlatform { adapters, hang })
}

#[tokio::test(start_paused = true)]
async fn discovery_uses_every_adapter_concurrently_and_preserves_each_candidate_source() {
    let connections = Arc::new(Mutex::new(Vec::new()));
    let peer_started = Arc::new(Notify::new());
    let mut first = FakeAdapter::new("adapter-a", vec![]);
    first.started_peer = Some(peer_started.clone());
    let mut second = FakeAdapter::new(
        "adapter-b",
        vec![
            FakePeripheral::new(
                "device-without-services",
                Some("CRYSTAL-XXXX"),
                &connections,
            ),
            FakePeripheral::new("wrong-case", Some("crystal-XXXX"), &connections),
            FakePeripheral::new("unnamed", None, &connections),
        ],
    );
    second.notify_peer = Some(peer_started);
    let first_starts = first.starts.clone();
    let second_starts = second.starts.clone();
    let second_stops = second.stops.clone();
    let transport = make_transport(vec![Arc::new(first), Arc::new(second)], Hang::None);

    let found = transport.discover().await.unwrap();
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].platform_device_id, "device-without-services");
    assert_eq!(found[0].display_name.as_deref(), Some("CRYSTAL-XXXX"));
    assert_eq!(found[0].adapter_id.as_deref(), Some("adapter-b"));
    assert_eq!(*first_starts.lock().unwrap(), 1);
    assert_eq!(*second_starts.lock().unwrap(), 1);
    assert_eq!(*second_stops.lock().unwrap(), 1);
}

#[tokio::test(start_paused = true)]
async fn discovery_evidence_counts_raw_devices_and_aggregates_repeated_nonmatches() {
    let connections = Arc::new(Mutex::new(Vec::new()));
    let adapter = FakeAdapter::new(
        "adapter-a",
        vec![
            FakePeripheral::new("crystal", Some("CRYSTAL-XXXX"), &connections),
            FakePeripheral::new("wrong-case", Some("crystal-XXXX"), &connections),
            FakePeripheral::new("nearby", Some("Nearby one"), &connections),
            FakePeripheral::new("nearby", Some("Nearby two"), &connections),
        ],
    );
    let transport = make_transport(vec![Arc::new(adapter)], Hang::None);
    let sink = Arc::new(MemorySink::default());
    transport.set_diagnostics(sink.clone());

    assert_eq!(transport.discover().await.unwrap().len(), 1);
    let events = sink.0.lock().unwrap();
    assert!(events
        .iter()
        .any(|event| event.event == "adapterScanStarted"
            && event.adapter_id.as_deref() == Some("adapter-a")));
    assert!(events
        .iter()
        .any(|event| event.event == "adapterScanStopped"
            && event.adapter_id.as_deref() == Some("adapter-a")));
    let finished = events
        .iter()
        .find(|event| event.event == "adapterScanFinished")
        .unwrap();
    assert_eq!(finished.details["rawDeviceCount"], 3);
    assert_eq!(finished.details["matchedDeviceCount"], 1);
    let aggregate = events
        .iter()
        .find(|event| event.event == "nearbyDevicesAggregated")
        .unwrap();
    let devices = aggregate.details["devices"].as_array().unwrap();
    let nearby = devices
        .iter()
        .find(|device| device["platformDeviceId"] == "nearby")
        .unwrap();
    assert_eq!(nearby["count"], 2);
    assert_eq!(nearby["latestName"], "Nearby two");
    assert_eq!(nearby["rejectionReason"], "localNamePrefix");
}

#[tokio::test(start_paused = true)]
async fn a_later_named_result_can_match_and_normal_zero_candidates_is_success() {
    let connections = Arc::new(Mutex::new(Vec::new()));
    let empty_adapter = FakeAdapter::new("empty", vec![]);
    let empty_stops = empty_adapter.stops.clone();
    let empty = make_transport(vec![Arc::new(empty_adapter)], Hang::None);
    assert_eq!(empty.discover().await.unwrap(), vec![]);
    assert_eq!(*empty_stops.lock().unwrap(), 1);

    let later_unnamed = FakePeripheral::new("later", None, &connections);
    let later_named = FakePeripheral::new("later", Some("CRYSTAL-LATER"), &connections);
    let adapter = FakeAdapter::new(
        "adapter",
        vec![
            later_unnamed,
            later_named,
            FakePeripheral::new("duplicate-id", Some("not-a-crystal"), &connections),
            FakePeripheral::new("duplicate-id", Some("CRYSTAL-DEDUPED"), &connections),
        ],
    );
    let stops = adapter.stops.clone();
    let transport = make_transport(vec![Arc::new(adapter)], Hang::None);
    let started = tokio::time::Instant::now();
    let found = transport.discover().await.unwrap();
    assert_eq!(
        found
            .iter()
            .map(|device| device.platform_device_id.as_str())
            .collect::<Vec<_>>(),
        ["duplicate-id", "later"]
    );
    assert_eq!(*stops.lock().unwrap(), 1);
    assert!(started.elapsed() <= Duration::from_secs(30));

    let no_adapters = make_transport(vec![], Hang::None);
    assert_eq!(
        no_adapters.discover().await,
        Err(TransportError::Unavailable)
    );
}

#[tokio::test(start_paused = true)]
async fn bind_rediscovery_uses_the_source_adapter_and_legacy_ambiguity_never_selects_randomly() {
    let connections = Arc::new(Mutex::new(Vec::new()));
    let first = FakeAdapter::new(
        "adapter-a",
        vec![FakePeripheral::new(
            "same-id",
            Some("CRYSTAL-A"),
            &connections,
        )],
    );
    let second = FakeAdapter::new(
        "adapter-b",
        vec![FakePeripheral::new(
            "same-id",
            Some("CRYSTAL-B"),
            &connections,
        )],
    );
    let first_starts = first.starts.clone();
    let second_starts = second.starts.clone();
    let transport = make_transport(vec![Arc::new(first), Arc::new(second)], Hang::None);
    let sourced = Binding {
        display_name: "CRYSTAL-B".into(),
        platform_device_id: "same-id".into(),
        adapter_id: Some("adapter-b".into()),
    };
    assert_eq!(
        transport.connect_device(&sourced, 4).await.err(),
        Some(TransportError::Disconnected)
    );
    assert_eq!(*first_starts.lock().unwrap(), 0);
    assert_eq!(*second_starts.lock().unwrap(), 1);
    assert_eq!(*connections.lock().unwrap(), ["same-id"]);

    let legacy = Binding {
        adapter_id: None,
        ..sourced
    };
    assert_eq!(
        transport.connect_device(&legacy, 5).await.err(),
        Some(TransportError::Disconnected)
    );
    assert_eq!(*first_starts.lock().unwrap(), 1);
    assert_eq!(*second_starts.lock().unwrap(), 2);
    assert_eq!(*connections.lock().unwrap(), ["same-id"]);
}

#[tokio::test(start_paused = true)]
async fn every_discovery_platform_stage_is_inside_one_thirty_second_deadline() {
    for hang in [
        Hang::Adapters,
        Hang::Start,
        Hang::Stop,
        Hang::Peripherals,
        Hang::Properties,
    ] {
        let connections = Arc::new(Mutex::new(Vec::new()));
        let mut adapter = FakeAdapter::new(
            "adapter",
            vec![FakePeripheral::new(
                "device",
                Some("CRYSTAL-HANG"),
                &connections,
            )],
        );
        adapter.hang = hang;
        adapter.peripherals = adapter
            .peripherals
            .into_iter()
            .map(|mut peripheral| {
                peripheral.hang = hang;
                peripheral
            })
            .collect();
        let transport = make_transport(vec![Arc::new(adapter)], hang);
        let started = tokio::time::Instant::now();
        assert_eq!(
            transport.discover().await,
            Err(TransportError::Unavailable),
            "stage {hang:?}"
        );
        assert_eq!(started.elapsed(), Duration::from_secs(30), "stage {hang:?}");
    }
}
