use crate::{
    device::{
        Binding, BleConnection, BleTransport, DiscoveredDevice, Notification, TransportError,
    },
    diagnostics::{
        DiagnosticCategory, DiagnosticEvent, DiagnosticLevel, DiagnosticSink, NoopDiagnosticSink,
    },
    protocol::Characteristic,
};
use async_trait::async_trait;
use btleplug::{
    api::{Central, Manager as _, Peripheral as _, ScanFilter, ValueNotification, WriteType},
    platform::{Adapter, Manager, Peripheral},
};
use futures::{stream::FuturesUnordered, Stream, StreamExt};
use std::{
    collections::{HashMap, HashSet},
    pin::Pin,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::Duration,
};
use uuid::Uuid;

const DISCOVERY_WINDOW: Duration = Duration::from_secs(27);
const DISCOVERY_DEADLINE: Duration = Duration::from_secs(30);

pub fn matches_crystal_local_name(local_name: Option<&str>) -> bool {
    local_name
        .map(|name| name.starts_with("CRYSTAL-"))
        .unwrap_or(false)
}

const CHARACTERISTICS: [Characteristic; 6] = [
    Characteristic::MtRpm,
    Characteristic::XdRpm,
    Characteristic::BootSign,
    Characteristic::SysState,
    Characteristic::ServoAngle,
    Characteristic::TfAngle,
];

#[async_trait]
trait SetupRelease {
    async fn release(&self) -> Result<(), TransportError>;
}

#[async_trait]
impl SetupRelease for Peripheral {
    async fn release(&self) -> Result<(), TransportError> {
        btleplug::api::Peripheral::disconnect(self)
            .await
            .map_err(|_| TransportError::Other)
    }
}

struct SetupReleaseFence<T> {
    peripheral: tokio::sync::Mutex<Option<T>>,
}

impl<T> Default for SetupReleaseFence<T> {
    fn default() -> Self {
        Self {
            peripheral: tokio::sync::Mutex::new(None),
        }
    }
}

impl<T: SetupRelease + Send> SetupReleaseFence<T> {
    async fn setup_failed(&self, peripheral: T, setup_error: TransportError) -> TransportError {
        let mut unresolved = self.peripheral.lock().await;
        match peripheral.release().await {
            Ok(()) => setup_error,
            Err(_) => {
                *unresolved = Some(peripheral);
                TransportError::ReleaseUnconfirmed
            }
        }
    }

    async fn resolve(&self) -> Result<(), TransportError> {
        let mut unresolved = self.peripheral.lock().await;
        if let Some(peripheral) = unresolved.as_ref() {
            peripheral
                .release()
                .await
                .map_err(|_| TransportError::ReleaseUnconfirmed)?;
        }
        *unresolved = None;
        Ok(())
    }

    #[cfg(test)]
    async fn has_unresolved(&self) -> bool {
        self.peripheral.lock().await.is_some()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct PeripheralProperties {
    pub local_name: Option<String>,
    pub name_source: Option<String>,
    pub rssi: Option<i16>,
    pub service_uuids: Vec<String>,
    pub manufacturer_data_hex: Vec<String>,
}

#[async_trait]
pub trait DiscoveryPeripheral: Send + Sync {
    fn id(&self) -> String;
    async fn properties(&self) -> Result<Option<PeripheralProperties>, TransportError>;
    async fn connect(
        self: Box<Self>,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError>;
}

#[async_trait]
pub trait DiscoveryAdapter: Send + Sync {
    fn id(&self) -> String;
    async fn start_scan(&self) -> Result<(), TransportError>;
    async fn stop_scan(&self) -> Result<(), TransportError>;
    async fn peripherals(&self) -> Result<Vec<Box<dyn DiscoveryPeripheral>>, TransportError>;
}

#[async_trait]
pub trait DiscoveryPlatform: Send + Sync {
    async fn adapters(&self) -> Result<Vec<Arc<dyn DiscoveryAdapter>>, TransportError>;
    async fn resolve_release(&self) -> Result<(), TransportError> {
        Ok(())
    }
}

pub struct AdapterTransport<P> {
    platform: P,
    diagnostics: std::sync::RwLock<Arc<dyn DiagnosticSink>>,
}

impl<P> AdapterTransport<P> {
    pub fn new(platform: P) -> Self {
        Self {
            platform,
            diagnostics: std::sync::RwLock::new(Arc::new(NoopDiagnosticSink)),
        }
    }

    pub fn set_diagnostics(&self, sink: Arc<dyn DiagnosticSink>) {
        *self.diagnostics.write().unwrap() = sink;
    }
}

struct LocatedPeripheral {
    device: DiscoveredDevice,
    peripheral: Box<dyn DiscoveryPeripheral>,
}

impl<P: DiscoveryPlatform + 'static> AdapterTransport<P> {
    async fn discover_located(&self) -> Result<Vec<LocatedPeripheral>, TransportError> {
        let diagnostics = self.diagnostics.read().unwrap().clone();
        tokio::time::timeout(DISCOVERY_DEADLINE, async {
            let adapters = self.platform.adapters().await?;
            if adapters.is_empty() {
                return Err(TransportError::Unavailable);
            }
            scan_adapters(adapters, diagnostics).await
        })
        .await
        .map_err(|_| TransportError::Unavailable)?
    }

    async fn locate(&self, binding: &Binding) -> Result<LocatedPeripheral, TransportError> {
        let diagnostics = self.diagnostics.read().unwrap().clone();
        tokio::time::timeout(DISCOVERY_DEADLINE, async {
            let adapters = self.platform.adapters().await?;
            let adapters = if let Some(adapter_id) = &binding.adapter_id {
                adapters
                    .into_iter()
                    .filter(|adapter| adapter.id() == *adapter_id)
                    .collect::<Vec<_>>()
            } else {
                adapters
            };
            if adapters.is_empty() {
                return Err(TransportError::Disconnected);
            }
            let mut matches = scan_adapters(adapters, diagnostics)
                .await?
                .into_iter()
                .filter(|located| located.device.platform_device_id == binding.platform_device_id)
                .collect::<Vec<_>>();
            if matches.len() != 1 {
                return Err(TransportError::Disconnected);
            }
            Ok(matches.remove(0))
        })
        .await
        .map_err(|_| TransportError::Unavailable)?
    }
}

async fn scan_adapters(
    adapters: Vec<Arc<dyn DiscoveryAdapter>>,
    diagnostics: Arc<dyn DiagnosticSink>,
) -> Result<Vec<LocatedPeripheral>, TransportError> {
    let mut scans = FuturesUnordered::new();
    for adapter in adapters {
        scans.push(scan_adapter(adapter, diagnostics.clone()));
    }
    let mut found = Vec::new();
    let mut failed = false;
    while let Some(result) = scans.next().await {
        match result {
            Ok(mut devices) => found.append(&mut devices),
            Err(_) => failed = true,
        }
    }
    if failed {
        return Err(TransportError::Unavailable);
    }
    found.sort_by(|left, right| {
        (&left.device.adapter_id, &left.device.platform_device_id)
            .cmp(&(&right.device.adapter_id, &right.device.platform_device_id))
    });
    Ok(found)
}

struct NearbyAggregate {
    count: usize,
    first_seen: String,
    last_seen: String,
    latest_name: Option<String>,
    name_source: Option<String>,
    minimum_rssi: Option<i16>,
    maximum_rssi: Option<i16>,
    advertisement_changed: bool,
    signature: String,
}

fn scan_stage_failed(diagnostics: &Arc<dyn DiagnosticSink>, adapter_id: &str, stage: &str) {
    let mut event = DiagnosticEvent::new(
        DiagnosticLevel::Warn,
        DiagnosticCategory::Adapter,
        "adapterScanFailed",
    );
    event.adapter_id = Some(adapter_id.to_string());
    event
        .details
        .insert("stage".into(), serde_json::json!(stage));
    let _ = diagnostics.record(event);
}

async fn scan_adapter(
    adapter: Arc<dyn DiscoveryAdapter>,
    diagnostics: Arc<dyn DiagnosticSink>,
) -> Result<Vec<LocatedPeripheral>, TransportError> {
    let adapter_id = adapter.id();
    let mut started = DiagnosticEvent::new(
        DiagnosticLevel::Info,
        DiagnosticCategory::Adapter,
        "adapterScanStarted",
    );
    started.adapter_id = Some(adapter_id.clone());
    let _ = diagnostics.record(started);
    if let Err(error) = adapter.start_scan().await {
        scan_stage_failed(&diagnostics, &adapter_id, "start");
        return Err(error);
    }
    tokio::time::sleep(DISCOVERY_WINDOW).await;
    if let Err(error) = adapter.stop_scan().await {
        scan_stage_failed(&diagnostics, &adapter_id, "stop");
        return Err(error);
    }
    let mut stopped = DiagnosticEvent::new(
        DiagnosticLevel::Info,
        DiagnosticCategory::Adapter,
        "adapterScanStopped",
    );
    stopped.adapter_id = Some(adapter_id.clone());
    let _ = diagnostics.record(stopped);
    let peripherals = match adapter.peripherals().await {
        Ok(peripherals) => peripherals,
        Err(error) => {
            scan_stage_failed(&diagnostics, &adapter_id, "peripherals");
            return Err(error);
        }
    };
    let mut named_peripherals = Vec::new();
    for peripheral in peripherals {
        match peripheral.properties().await {
            Ok(properties) => {
                named_peripherals.push((peripheral, properties.unwrap_or_default()));
            }
            Err(error) => {
                scan_stage_failed(&diagnostics, &adapter_id, "properties");
                return Err(error);
            }
        }
    }
    let mut raw_ids = HashSet::new();
    let mut seen = HashSet::new();
    let mut nearby: HashMap<String, NearbyAggregate> = HashMap::new();
    let mut found = Vec::new();
    for (peripheral, properties) in named_peripherals {
        let platform_device_id = peripheral.id();
        raw_ids.insert(platform_device_id.clone());
        let matched = matches_crystal_local_name(properties.local_name.as_deref());
        if matched && seen.insert(platform_device_id.clone()) {
            let mut observed = DiagnosticEvent::new(
                DiagnosticLevel::Info,
                DiagnosticCategory::Candidate,
                "candidateObserved",
            );
            observed.adapter_id = Some(adapter_id.clone());
            observed.platform_device_id = Some(platform_device_id.clone());
            observed
                .details
                .insert("localName".into(), serde_json::json!(properties.local_name));
            observed.details.insert(
                "nameSource".into(),
                serde_json::json!(properties.name_source),
            );
            observed
                .details
                .insert("rssi".into(), serde_json::json!(properties.rssi));
            observed.details.insert(
                "serviceUuids".into(),
                serde_json::json!(properties.service_uuids.iter().take(32).collect::<Vec<_>>()),
            );
            observed.details.insert(
                "manufacturerDataHex".into(),
                serde_json::json!(properties
                    .manufacturer_data_hex
                    .iter()
                    .take(32)
                    .collect::<Vec<_>>()),
            );
            let _ = diagnostics.record(observed);
            found.push(LocatedPeripheral {
                device: DiscoveredDevice {
                    platform_device_id,
                    display_name: properties.local_name,
                    adapter_id: Some(adapter_id.clone()),
                },
                peripheral,
            });
            continue;
        }
        if matched {
            continue;
        }
        let now = chrono::Utc::now().to_rfc3339();
        let signature = serde_json::to_string(&serde_json::json!({
            "localName": properties.local_name,
            "rssi": properties.rssi,
            "serviceUuids": properties.service_uuids,
            "manufacturerDataHex": properties.manufacturer_data_hex,
        }))
        .unwrap_or_default();
        let aggregate = nearby
            .entry(platform_device_id)
            .or_insert_with(|| NearbyAggregate {
                count: 0,
                first_seen: now.clone(),
                last_seen: now.clone(),
                latest_name: None,
                name_source: None,
                minimum_rssi: None,
                maximum_rssi: None,
                advertisement_changed: false,
                signature: signature.clone(),
            });
        aggregate.count += 1;
        aggregate.last_seen = now;
        aggregate.latest_name = properties.local_name;
        aggregate.name_source = properties.name_source;
        aggregate.minimum_rssi = match (aggregate.minimum_rssi, properties.rssi) {
            (Some(left), Some(right)) => Some(left.min(right)),
            (None, right) => right,
            (left, None) => left,
        };
        aggregate.maximum_rssi = match (aggregate.maximum_rssi, properties.rssi) {
            (Some(left), Some(right)) => Some(left.max(right)),
            (None, right) => right,
            (left, None) => left,
        };
        aggregate.advertisement_changed |= aggregate.signature != signature;
        aggregate.signature = signature;
    }
    if !nearby.is_empty() {
        let mut devices = nearby
            .into_iter()
            .map(|(platform_device_id, aggregate)| {
                serde_json::json!({
                    "platformDeviceId": platform_device_id,
                    "count": aggregate.count,
                    "firstSeenAt": aggregate.first_seen,
                    "lastSeenAt": aggregate.last_seen,
                    "latestName": aggregate.latest_name,
                    "nameSource": aggregate.name_source,
                    "minimumRssi": aggregate.minimum_rssi,
                    "maximumRssi": aggregate.maximum_rssi,
                    "advertisementChanged": aggregate.advertisement_changed,
                    "rejectionReason": if aggregate.latest_name.is_some() { "localNamePrefix" } else { "missingLocalName" },
                })
            })
            .collect::<Vec<_>>();
        devices.sort_by_key(|device| {
            device["platformDeviceId"]
                .as_str()
                .unwrap_or_default()
                .to_string()
        });
        let mut event = DiagnosticEvent::new(
            DiagnosticLevel::Debug,
            DiagnosticCategory::Candidate,
            "nearbyDevicesAggregated",
        );
        event.adapter_id = Some(adapter_id.clone());
        event
            .details
            .insert("devices".into(), serde_json::Value::Array(devices));
        let _ = diagnostics.record(event);
    }
    let mut finished = DiagnosticEvent::new(
        DiagnosticLevel::Info,
        DiagnosticCategory::Scan,
        "adapterScanFinished",
    );
    finished.adapter_id = Some(adapter_id);
    finished
        .details
        .insert("rawDeviceCount".into(), serde_json::json!(raw_ids.len()));
    finished
        .details
        .insert("matchedDeviceCount".into(), serde_json::json!(found.len()));
    let _ = diagnostics.record(finished);
    Ok(found)
}

#[async_trait]
impl<P: DiscoveryPlatform + 'static> BleTransport for AdapterTransport<P> {
    fn set_diagnostics(&self, sink: Arc<dyn DiagnosticSink>) {
        AdapterTransport::set_diagnostics(self, sink);
    }

    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(self
            .discover_located()
            .await?
            .into_iter()
            .map(|located| located.device)
            .collect())
    }

    async fn connect(
        &self,
        platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        let binding = Binding {
            display_name: String::new(),
            platform_device_id: platform_device_id.into(),
            adapter_id: None,
        };
        self.connect_device(&binding, generation).await
    }

    async fn connect_device(
        &self,
        binding: &Binding,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.locate(binding)
            .await?
            .peripheral
            .connect(generation)
            .await
    }

    async fn resolve_release(&self) -> Result<(), TransportError> {
        self.platform.resolve_release().await
    }
}

pub struct BtlePlatform {
    manager: Manager,
    setup_release: Arc<SetupReleaseFence<Peripheral>>,
}

pub struct BtleTransport {
    inner: AdapterTransport<BtlePlatform>,
}

impl BtleTransport {
    pub async fn new() -> Result<Self, TransportError> {
        let manager = Manager::new()
            .await
            .map_err(|_| TransportError::Unavailable)?;
        Ok(Self {
            inner: AdapterTransport::new(BtlePlatform {
                manager,
                setup_release: Arc::new(SetupReleaseFence::default()),
            }),
        })
    }
}

#[async_trait]
impl BleTransport for BtleTransport {
    fn set_diagnostics(&self, sink: Arc<dyn DiagnosticSink>) {
        self.inner.set_diagnostics(sink);
    }

    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        self.inner.discover().await
    }

    async fn connect(
        &self,
        platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.inner.connect(platform_device_id, generation).await
    }

    async fn connect_device(
        &self,
        binding: &Binding,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.inner.connect_device(binding, generation).await
    }

    async fn resolve_release(&self) -> Result<(), TransportError> {
        self.inner.resolve_release().await
    }
}

#[async_trait]
impl DiscoveryPlatform for BtlePlatform {
    async fn adapters(&self) -> Result<Vec<Arc<dyn DiscoveryAdapter>>, TransportError> {
        let adapters = self
            .manager
            .adapters()
            .await
            .map_err(|_| TransportError::Unavailable)?;
        let mut result = Vec::new();
        for (index, adapter) in adapters.into_iter().enumerate() {
            let info = adapter
                .adapter_info()
                .await
                .map_err(|_| TransportError::Unavailable)?;
            result.push(Arc::new(BtleAdapter {
                id: format!("{index}:{info}"),
                adapter,
                setup_release: self.setup_release.clone(),
            }) as Arc<dyn DiscoveryAdapter>);
        }
        Ok(result)
    }

    async fn resolve_release(&self) -> Result<(), TransportError> {
        self.setup_release.resolve().await
    }
}

struct BtleAdapter {
    id: String,
    adapter: Adapter,
    setup_release: Arc<SetupReleaseFence<Peripheral>>,
}

#[async_trait]
impl DiscoveryAdapter for BtleAdapter {
    fn id(&self) -> String {
        self.id.clone()
    }

    async fn start_scan(&self) -> Result<(), TransportError> {
        self.adapter
            .start_scan(ScanFilter::default())
            .await
            .map_err(|_| TransportError::Unavailable)
    }

    async fn stop_scan(&self) -> Result<(), TransportError> {
        self.adapter
            .stop_scan()
            .await
            .map_err(|_| TransportError::Unavailable)
    }

    async fn peripherals(&self) -> Result<Vec<Box<dyn DiscoveryPeripheral>>, TransportError> {
        Ok(self
            .adapter
            .peripherals()
            .await
            .map_err(|_| TransportError::Unavailable)?
            .into_iter()
            .map(|peripheral| {
                Box::new(BtlePeripheral {
                    peripheral,
                    setup_release: self.setup_release.clone(),
                }) as Box<dyn DiscoveryPeripheral>
            })
            .collect())
    }
}

struct BtlePeripheral {
    peripheral: Peripheral,
    setup_release: Arc<SetupReleaseFence<Peripheral>>,
}

#[async_trait]
impl DiscoveryPeripheral for BtlePeripheral {
    fn id(&self) -> String {
        self.peripheral.id().to_string()
    }

    async fn properties(&self) -> Result<Option<PeripheralProperties>, TransportError> {
        Ok(self
            .peripheral
            .properties()
            .await
            .map_err(|_| TransportError::Unavailable)?
            .map(|properties| PeripheralProperties {
                local_name: properties.local_name,
                name_source: Some("platformAvailable".into()),
                rssi: properties.rssi,
                service_uuids: properties
                    .services
                    .iter()
                    .take(32)
                    .map(|uuid| uuid.to_string())
                    .collect(),
                manufacturer_data_hex: properties
                    .manufacturer_data
                    .iter()
                    .take(32)
                    .map(|(company, data)| {
                        format!("{company:04x}:{}", hex::encode(&data[..data.len().min(64)]))
                    })
                    .collect(),
            }))
    }

    async fn connect(
        self: Box<Self>,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        BtleConnection::connect(self.peripheral, generation, &self.setup_release)
            .await
            .map(|connection| Box::new(connection) as Box<dyn BleConnection>)
    }
}

struct BtleConnection {
    peripheral: Peripheral,
    generation: u64,
    characteristics: HashMap<Characteristic, btleplug::api::Characteristic>,
    notifications: tokio::sync::Mutex<Pin<Box<dyn Stream<Item = ValueNotification> + Send>>>,
    connected: Arc<AtomicBool>,
}

impl BtleConnection {
    async fn connect(
        peripheral: Peripheral,
        generation: u64,
        setup_release: &SetupReleaseFence<Peripheral>,
    ) -> Result<Self, TransportError> {
        if !peripheral
            .is_connected()
            .await
            .map_err(|_| TransportError::Other)?
        {
            peripheral
                .connect()
                .await
                .map_err(|_| TransportError::Disconnected)?;
        }
        let setup = async {
            peripheral
                .discover_services()
                .await
                .map_err(|_| TransportError::Other)?;
            let mut characteristics = HashMap::new();
            let available = peripheral.characteristics();
            for characteristic in CHARACTERISTICS {
                let platform = available
                    .iter()
                    .find(|candidate| candidate.uuid == characteristic.uuid())
                    .cloned()
                    .ok_or(TransportError::Other)?;
                characteristics.insert(characteristic, platform);
            }
            let system = characteristics
                .get(&Characteristic::SysState)
                .ok_or(TransportError::Other)?;
            peripheral
                .subscribe(system)
                .await
                .map_err(|_| TransportError::Other)?;
            let notifications = peripheral
                .notifications()
                .await
                .map_err(|_| TransportError::Other)?;
            Ok((characteristics, notifications))
        }
        .await;
        match setup {
            Ok((characteristics, notifications)) => Ok(Self {
                peripheral,
                generation,
                characteristics,
                notifications: tokio::sync::Mutex::new(notifications),
                connected: Arc::new(AtomicBool::new(true)),
            }),
            Err(error) => Err(setup_release.setup_failed(peripheral, error).await),
        }
    }

    fn characteristic(
        &self,
        characteristic: Characteristic,
    ) -> Result<&btleplug::api::Characteristic, TransportError> {
        self.characteristics
            .get(&characteristic)
            .ok_or(TransportError::Other)
    }
}

#[async_trait]
impl BleConnection for BtleConnection {
    fn generation(&self) -> u64 {
        self.generation
    }

    fn is_connected(&self) -> bool {
        self.connected.load(Ordering::SeqCst)
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        if !self.is_connected() {
            return Err(TransportError::Disconnected);
        }
        self.peripheral
            .read(self.characteristic(characteristic)?)
            .await
            .map_err(|error| {
                if matches!(error, btleplug::Error::NotConnected) {
                    self.connected.store(false, Ordering::SeqCst);
                    TransportError::Disconnected
                } else {
                    TransportError::Other
                }
            })
    }

    async fn write(
        &self,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), TransportError> {
        if !self.is_connected() {
            return Err(TransportError::Disconnected);
        }
        self.peripheral
            .write(
                self.characteristic(characteristic)?,
                &value.to_be_bytes(),
                WriteType::WithResponse,
            )
            .await
            .map_err(write_error)
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        loop {
            let notification = self.notifications.lock().await.next().await;
            let Some(notification) = notification else {
                self.connected.store(false, Ordering::SeqCst);
                return Err(TransportError::Disconnected);
            };
            if let Some(notification) = notification_from(notification, self.generation) {
                return Ok(notification);
            }
        }
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        self.connected.store(false, Ordering::SeqCst);
        self.peripheral
            .disconnect()
            .await
            .map_err(|_| TransportError::Other)
    }
}

pub fn notification_from(notification: ValueNotification, generation: u64) -> Option<Notification> {
    let characteristic = characteristic_from_uuid(notification.uuid)?;
    Some(Notification {
        generation,
        characteristic,
        bytes: notification.value,
    })
}

pub fn write_error(_error: btleplug::Error) -> TransportError {
    // A platform error after submission does not prove that firmware did not apply it.
    TransportError::WriteUnknown
}

fn characteristic_from_uuid(uuid: Uuid) -> Option<Characteristic> {
    CHARACTERISTICS
        .into_iter()
        .find(|characteristic| characteristic.uuid() == uuid)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        collections::VecDeque,
        sync::{Arc, Mutex},
    };

    struct FakePeripheral {
        attempts: Arc<Mutex<usize>>,
        release_results: Mutex<VecDeque<Result<(), TransportError>>>,
    }

    #[async_trait]
    impl SetupRelease for FakePeripheral {
        async fn release(&self) -> Result<(), TransportError> {
            *self.attempts.lock().unwrap() += 1;
            self.release_results
                .lock()
                .unwrap()
                .pop_front()
                .unwrap_or(Ok(()))
        }
    }

    #[tokio::test]
    async fn failed_setup_release_remains_fenced_until_retry_succeeds() {
        let attempts = Arc::new(Mutex::new(0));
        let peripheral = FakePeripheral {
            attempts: attempts.clone(),
            release_results: Mutex::new(VecDeque::from([
                Err(TransportError::Other),
                Err(TransportError::Other),
                Ok(()),
            ])),
        };
        let fence = SetupReleaseFence::default();

        assert_eq!(
            fence.setup_failed(peripheral, TransportError::Other).await,
            TransportError::ReleaseUnconfirmed
        );
        assert!(fence.has_unresolved().await);
        assert_eq!(*attempts.lock().unwrap(), 1);

        assert_eq!(
            fence.resolve().await,
            Err(TransportError::ReleaseUnconfirmed)
        );
        assert!(fence.has_unresolved().await);
        assert_eq!(*attempts.lock().unwrap(), 2);

        assert_eq!(fence.resolve().await, Ok(()));
        assert!(!fence.has_unresolved().await);
        assert_eq!(*attempts.lock().unwrap(), 3);

        assert_eq!(fence.resolve().await, Ok(()));
        assert_eq!(*attempts.lock().unwrap(), 3);
    }
}
