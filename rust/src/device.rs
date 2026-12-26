use crate::diagnostics::{
    DiagnosticCategory, DiagnosticEvent, DiagnosticLevel, DiagnosticSink, NoopDiagnosticSink,
};
use crate::protocol::{
    decode_system_state, decode_u16, BootCommand, Characteristic, Parameters, SystemState,
};
use async_trait::async_trait;
use chrono::Utc;
use serde::{Deserialize, Serialize};
use std::{sync::Arc, time::Duration};
use thiserror::Error;
use tokio::sync::{watch, Mutex, RwLock};

#[derive(Debug, Error, Clone, Copy, PartialEq, Eq)]
pub enum TransportError {
    #[error("the write definitely did not reach the device")]
    NotWritten,
    #[error("the write result is unknown")]
    WriteUnknown,
    #[error("the physical connection disconnected")]
    Disconnected,
    #[error("Bluetooth is unavailable")]
    Unavailable,
    #[error("physical connection release could not be confirmed")]
    ReleaseUnconfirmed,
    #[error("transport failure")]
    Other,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiscoveredDevice {
    pub platform_device_id: String,
    pub display_name: Option<String>,
    pub adapter_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Binding {
    pub display_name: String,
    pub platform_device_id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub adapter_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Notification {
    pub generation: u64,
    pub characteristic: Characteristic,
    pub bytes: Vec<u8>,
}

#[async_trait]
pub trait BleConnection: Send {
    fn generation(&self) -> u64;
    fn is_connected(&self) -> bool;
    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError>;
    async fn write(&self, characteristic: Characteristic, value: u16)
        -> Result<(), TransportError>;
    async fn next_notification(&mut self) -> Result<Notification, TransportError>;
    async fn disconnect(&mut self) -> Result<(), TransportError>;
}

#[async_trait]
pub trait BleTransport: Send + Sync {
    fn set_diagnostics(&self, _sink: Arc<dyn DiagnosticSink>) {}
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError>;
    async fn connect(
        &self,
        platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError>;
    async fn connect_device(
        &self,
        binding: &Binding,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.connect(&binding.platform_device_id, generation).await
    }
    async fn resolve_release(&self) -> Result<(), TransportError> {
        Ok(())
    }
}

#[derive(Debug, Error)]
pub enum DeviceError {
    #[error("no grinder is bound")]
    NotBound,
    #[error("the device is active")]
    DeviceBusy,
    #[error("the device could not be reached")]
    Unreachable,
    #[error("Bluetooth is unavailable")]
    BluetoothUnavailable,
    #[error("a strict read failed before writing")]
    NotWritten,
    #[error("a write result is unknown")]
    WriteUnknown,
    #[error("the connection generation changed")]
    GenerationChanged,
    #[error("the operation was interrupted by stop")]
    Stopped,
    #[error("parameters were not applied")]
    PushNotInPlace,
    #[error("parameter application could not be confirmed")]
    PushUnconfirmed,
    #[error("smart start was not confirmed")]
    StartUnconfirmed,
    #[error("stop was not confirmed")]
    StopUnconfirmed,
    #[error("the operation result is unconfirmed")]
    ResultUnconfirmed,
    #[error("the ready parameters do not match the device")]
    StaleParameters,
    #[error("physical release could not be confirmed")]
    ReleaseUnconfirmed,
    #[error("the write intent could not be persisted")]
    Persistence,
}

impl DeviceError {
    pub const fn code(&self) -> &'static str {
        match self {
            Self::NotBound => "not_bound",
            Self::DeviceBusy => "device_busy",
            Self::Unreachable => "device_unreachable",
            Self::BluetoothUnavailable => "bluetooth_unavailable",
            Self::NotWritten => "not_written",
            Self::WriteUnknown => "write_unknown",
            Self::GenerationChanged => "result_unconfirmed",
            Self::Stopped => "cancelled_by_stop",
            Self::PushNotInPlace => "push_not_in_place",
            Self::PushUnconfirmed => "push_unconfirmed",
            Self::StartUnconfirmed => "start_unconfirmed",
            Self::StopUnconfirmed => "stop_unconfirmed",
            Self::ResultUnconfirmed => "result_unconfirmed",
            Self::StaleParameters => "stale_parameters",
            Self::ReleaseUnconfirmed => "release_unconfirmed",
            Self::Persistence => "persistence_unavailable",
        }
    }
}

pub trait WriteJournal: Send + Sync {
    fn register_write(
        &self,
        operation_id: &str,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), DeviceError>;

    fn register_grind_confirmation(&self, _operation_id: &str) -> Result<(), DeviceError> {
        Ok(())
    }
}

pub struct NoopJournal;

impl WriteJournal for NoopJournal {
    fn register_write(
        &self,
        _operation_id: &str,
        _characteristic: Characteristic,
        _value: u16,
    ) -> Result<(), DeviceError> {
        Ok(())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ObservationBasis {
    LiveNotification,
    ActiveRead,
    LastKnown,
    None,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ObservedDeviceState {
    Idle,
    Active,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum ActivityOrigin {
    None,
    ParameterAdjustment,
    SmartStart,
    UnknownOrigin,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Observation {
    pub basis: ObservationBasis,
    pub observed_at: Option<String>,
    pub connection_generation: Option<u64>,
    pub device_state: ObservedDeviceState,
    pub activity_origin: ActivityOrigin,
    pub current_grind_setting: Option<u16>,
    pub motor_setting: Option<u16>,
    pub feed_setting: Option<u16>,
}

impl Observation {
    pub fn none() -> Self {
        Self {
            basis: ObservationBasis::None,
            observed_at: None,
            connection_generation: None,
            device_state: ObservedDeviceState::Unknown,
            activity_origin: ActivityOrigin::None,
            current_grind_setting: None,
            motor_setting: None,
            feed_setting: None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum PhysicalState {
    Disconnected,
    Connecting,
    Connected,
    Disconnecting,
    ReleaseUnconfirmed,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PhysicalConnection {
    pub state: PhysicalState,
    pub generation: u64,
}

#[derive(Debug)]
pub struct LoadOutcome {
    pub observation: Observation,
    pub already_in_place: bool,
    pub verification_attempts: usize,
}

#[derive(Debug)]
pub struct StartOutcome {
    pub observation: Observation,
    pub grinding_observed: bool,
}

#[derive(Debug)]
pub struct StopOutcome {
    pub observation: Observation,
    pub already_idle: bool,
}

struct Lease {
    connection: Box<dyn BleConnection>,
    generation: u64,
}

struct DeviceInner {
    transport: Arc<dyn BleTransport>,
    binding: Option<Binding>,
    lease: Option<Lease>,
    next_generation: u64,
}

struct Snapshot {
    generation: u64,
    state: SystemState,
    servo: u16,
    motor: u16,
    feed: u16,
}

fn diagnostic_characteristic(characteristic: Characteristic) -> &'static str {
    match characteristic {
        Characteristic::MtRpm => "mtRpm",
        Characteristic::XdRpm => "xdRpm",
        Characteristic::BootSign => "bootSign",
        Characteristic::SysState => "sysState",
        Characteristic::ServoAngle => "servoAngle",
        Characteristic::TfAngle => "tfAngle",
    }
}

pub struct DeviceManager {
    inner: Mutex<DeviceInner>,
    observation: RwLock<Observation>,
    physical: RwLock<PhysicalConnection>,
    notification_gap: Duration,
    diagnostics: std::sync::RwLock<Arc<dyn DiagnosticSink>>,
    diagnostic_operation: std::sync::RwLock<Option<String>>,
}

impl DeviceManager {
    pub fn new(transport: Arc<dyn BleTransport>, binding: Option<Binding>) -> Self {
        Self::with_notification_gap(transport, binding, Duration::from_secs(5))
    }

    pub fn with_notification_gap(
        transport: Arc<dyn BleTransport>,
        binding: Option<Binding>,
        notification_gap: Duration,
    ) -> Self {
        Self {
            inner: Mutex::new(DeviceInner {
                transport,
                binding,
                lease: None,
                next_generation: 0,
            }),
            observation: RwLock::new(Observation::none()),
            physical: RwLock::new(PhysicalConnection {
                state: PhysicalState::Disconnected,
                generation: 0,
            }),
            notification_gap,
            diagnostics: std::sync::RwLock::new(Arc::new(NoopDiagnosticSink)),
            diagnostic_operation: std::sync::RwLock::new(None),
        }
    }

    pub fn set_diagnostics(&self, sink: Arc<dyn DiagnosticSink>) {
        *self.diagnostics.write().unwrap() = sink;
    }

    pub(crate) fn begin_operation(&self, operation_id: &str) {
        *self.diagnostic_operation.write().unwrap() = Some(operation_id.to_string());
    }

    pub(crate) fn end_operation(&self) {
        *self.diagnostic_operation.write().unwrap() = None;
    }

    fn diagnostic(&self, mut event: DiagnosticEvent) {
        if event.operation_id.is_none() {
            event.operation_id = self.diagnostic_operation.read().unwrap().clone();
        }
        let _ = self.diagnostics.read().unwrap().record(event);
    }

    pub async fn observation(&self) -> Observation {
        self.observation.read().await.clone()
    }

    pub async fn physical_connection(&self) -> PhysicalConnection {
        self.physical.read().await.clone()
    }

    pub async fn unbind(&self) -> Result<(), DeviceError> {
        let mut inner = self.inner.lock().await;
        if inner.lease.is_some() {
            return Err(DeviceError::ReleaseUnconfirmed);
        }
        inner.binding = None;
        *self.observation.write().await = Observation::none();
        Ok(())
    }

    pub async fn shutdown(&self) -> Result<(), DeviceError> {
        let mut inner = self.inner.lock().await;
        self.release(&mut inner).await
    }

    async fn ensure_connected(&self, inner: &mut DeviceInner) -> Result<u64, DeviceError> {
        if self.physical.read().await.state == PhysicalState::ReleaseUnconfirmed {
            self.release(inner).await?;
            return Err(DeviceError::ReleaseUnconfirmed);
        }
        if let Some(lease) = &inner.lease {
            if lease.connection.is_connected() {
                return Ok(lease.generation);
            }
            let stale_generation = lease.generation;
            inner.lease = None;
            *self.observation.write().await = Observation::none();
            *self.physical.write().await = PhysicalConnection {
                state: PhysicalState::Disconnected,
                generation: stale_generation,
            };
        }
        let binding = inner.binding.clone().ok_or(DeviceError::NotBound)?;
        inner.next_generation += 1;
        let generation = inner.next_generation;
        *self.physical.write().await = PhysicalConnection {
            state: PhysicalState::Connecting,
            generation,
        };
        let mut connecting = DiagnosticEvent::new(
            DiagnosticLevel::Info,
            DiagnosticCategory::Connection,
            "connectionStarted",
        );
        connecting.connection_generation = Some(generation);
        connecting.adapter_id = binding.adapter_id.clone();
        connecting.platform_device_id = Some(binding.platform_device_id.clone());
        self.diagnostic(connecting);
        let connection = inner
            .transport
            .connect_device(&binding, generation)
            .await
            .map_err(|error| match error {
                TransportError::ReleaseUnconfirmed => DeviceError::ReleaseUnconfirmed,
                _ => DeviceError::Unreachable,
            });
        let connection = match connection {
            Ok(connection) => connection,
            Err(error) => {
                *self.observation.write().await = Observation::none();
                *self.physical.write().await = PhysicalConnection {
                    state: if matches!(&error, DeviceError::ReleaseUnconfirmed) {
                        PhysicalState::ReleaseUnconfirmed
                    } else {
                        PhysicalState::Disconnected
                    },
                    generation,
                };
                let mut failed = DiagnosticEvent::new(
                    DiagnosticLevel::Warn,
                    DiagnosticCategory::Connection,
                    "connectionFailed",
                );
                failed.connection_generation = Some(generation);
                failed.adapter_id = binding.adapter_id.clone();
                failed.platform_device_id = Some(binding.platform_device_id.clone());
                failed
                    .details
                    .insert("errorCode".into(), serde_json::json!(error.code()));
                self.diagnostic(failed);
                return Err(error);
            }
        };
        let actual_generation = connection.generation();
        inner.next_generation = inner.next_generation.max(actual_generation);
        inner.lease = Some(Lease {
            connection,
            generation: actual_generation,
        });
        *self.physical.write().await = PhysicalConnection {
            state: PhysicalState::Connected,
            generation: actual_generation,
        };
        let mut ready = DiagnosticEvent::new(
            DiagnosticLevel::Info,
            DiagnosticCategory::Connection,
            "connectionReady",
        );
        ready.connection_generation = Some(actual_generation);
        ready.adapter_id = binding.adapter_id;
        ready.platform_device_id = Some(binding.platform_device_id);
        ready.details.insert(
            "serviceDiscovery".into(),
            serde_json::json!("requiredCharacteristicsValidated"),
        );
        self.diagnostic(ready);
        Ok(actual_generation)
    }

    async fn read_raw(
        &self,
        inner: &mut DeviceInner,
        characteristic: Characteristic,
    ) -> Result<(u64, Vec<u8>), DeviceError> {
        let generation = inner
            .lease
            .as_ref()
            .ok_or(DeviceError::Unreachable)?
            .generation;
        let result = inner
            .lease
            .as_ref()
            .expect("lease checked")
            .connection
            .read(characteristic)
            .await;
        let lease = inner.lease.as_ref().ok_or(DeviceError::GenerationChanged)?;
        if lease.generation != generation || lease.connection.generation() != generation {
            return Err(DeviceError::GenerationChanged);
        }
        let mut event =
            DiagnosticEvent::new(DiagnosticLevel::Debug, DiagnosticCategory::Gatt, "gattRead");
        event.connection_generation = Some(generation);
        event.details.insert(
            "characteristic".into(),
            serde_json::json!(diagnostic_characteristic(characteristic)),
        );
        match &result {
            Ok(bytes) => {
                event.details.insert(
                    "valueHex".into(),
                    serde_json::json!(hex::encode(&bytes[..bytes.len().min(64)])),
                );
                event
                    .details
                    .insert("truncated".into(), serde_json::json!(bytes.len() > 64));
                event
                    .details
                    .insert("result".into(), serde_json::json!("ok"));
            }
            Err(_) => {
                event.level = DiagnosticLevel::Warn;
                event
                    .details
                    .insert("result".into(), serde_json::json!("error"));
            }
        }
        self.diagnostic(event);
        result
            .map(|bytes| (generation, bytes))
            .map_err(|_| DeviceError::NotWritten)
    }

    async fn read_u16(
        &self,
        inner: &mut DeviceInner,
        characteristic: Characteristic,
    ) -> Result<(u64, u16), DeviceError> {
        let (generation, bytes) = self.read_raw(inner, characteristic).await?;
        let value = decode_u16(&bytes).map_err(|_| DeviceError::NotWritten)?;
        Ok((generation, value))
    }

    async fn read_snapshot(&self, inner: &mut DeviceInner) -> Result<Snapshot, DeviceError> {
        self.ensure_connected(inner).await?;
        let (generation, raw_state) = self.read_raw(inner, Characteristic::SysState).await?;
        let state = decode_system_state(&raw_state).map_err(|_| DeviceError::NotWritten)?;
        let (_, servo) = self.read_u16(inner, Characteristic::ServoAngle).await?;
        let (_, motor) = self.read_u16(inner, Characteristic::MtRpm).await?;
        let (_, feed) = self.read_u16(inner, Characteristic::XdRpm).await?;
        if inner.lease.as_ref().map(|lease| lease.generation) != Some(generation) {
            return Err(DeviceError::GenerationChanged);
        }
        Ok(Snapshot {
            generation,
            state,
            servo,
            motor,
            feed,
        })
    }

    fn observation_from(snapshot: &Snapshot, origin: ActivityOrigin) -> Observation {
        Observation {
            basis: ObservationBasis::ActiveRead,
            observed_at: Some(Utc::now().to_rfc3339()),
            connection_generation: Some(snapshot.generation),
            device_state: match snapshot.state {
                SystemState::Idle => ObservedDeviceState::Idle,
                SystemState::Active => ObservedDeviceState::Active,
            },
            activity_origin: origin,
            current_grind_setting: Some(snapshot.servo),
            motor_setting: Some(snapshot.motor),
            feed_setting: Some(snapshot.feed),
        }
    }

    fn matches(target: &Parameters, snapshot: &Snapshot) -> bool {
        target.target_grind_setting.abs_diff(snapshot.servo) <= 1
            && target.motor_setting == snapshot.motor
            && target.feed_setting == snapshot.feed
    }

    async fn wait_for_stop(stop: &mut watch::Receiver<bool>) {
        if *stop.borrow() {
            return;
        }
        if stop.changed().await.is_err() {
            std::future::pending::<()>().await;
        }
    }

    async fn write(
        &self,
        inner: &mut DeviceInner,
        operation_id: &str,
        journal: &dyn WriteJournal,
        characteristic: Characteristic,
        value: u16,
        stop: &watch::Receiver<bool>,
    ) -> Result<(), DeviceError> {
        if *stop.borrow() {
            return Err(DeviceError::Stopped);
        }
        journal.register_write(operation_id, characteristic, value)?;
        let generation = inner
            .lease
            .as_ref()
            .ok_or(DeviceError::Unreachable)?
            .generation;
        let result = inner
            .lease
            .as_ref()
            .expect("lease checked")
            .connection
            .write(characteristic, value)
            .await;
        let current = inner
            .lease
            .as_ref()
            .map(|lease| {
                lease.generation == generation && lease.connection.generation() == generation
            })
            .unwrap_or(false);
        if !current {
            return Err(DeviceError::GenerationChanged);
        }
        let mut event = DiagnosticEvent::new(
            DiagnosticLevel::Debug,
            DiagnosticCategory::Gatt,
            "gattWrite",
        );
        event.operation_id = Some(operation_id.to_string());
        event.connection_generation = Some(generation);
        event.details.insert(
            "characteristic".into(),
            serde_json::json!(diagnostic_characteristic(characteristic)),
        );
        event.details.insert(
            "valueHex".into(),
            serde_json::json!(hex::encode(value.to_be_bytes())),
        );
        match result {
            Ok(()) if *stop.borrow() => Err(DeviceError::Stopped),
            Ok(()) => {
                event
                    .details
                    .insert("result".into(), serde_json::json!("ok"));
                self.diagnostic(event);
                Ok(())
            }
            Err(TransportError::WriteUnknown) => {
                event.level = DiagnosticLevel::Warn;
                event
                    .details
                    .insert("result".into(), serde_json::json!("unknown"));
                self.diagnostic(event);
                Err(DeviceError::WriteUnknown)
            }
            Err(_) => {
                event.level = DiagnosticLevel::Warn;
                event
                    .details
                    .insert("result".into(), serde_json::json!("error"));
                self.diagnostic(event);
                Err(DeviceError::NotWritten)
            }
        }
    }

    async fn diagnostic_notification(
        &self,
        lease: &mut Lease,
        generation: u64,
    ) -> Result<Notification, TransportError> {
        let result = lease.connection.next_notification().await;
        match &result {
            Ok(notification) => {
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Debug,
                    DiagnosticCategory::Notification,
                    "notificationReceived",
                );
                event.connection_generation = Some(generation);
                event.details.insert(
                    "notificationGeneration".into(),
                    serde_json::json!(notification.generation),
                );
                event.details.insert(
                    "characteristic".into(),
                    serde_json::json!(diagnostic_characteristic(notification.characteristic)),
                );
                event.details.insert(
                    "valueHex".into(),
                    serde_json::json!(hex::encode(
                        &notification.bytes[..notification.bytes.len().min(64)]
                    )),
                );
                event.details.insert(
                    "truncated".into(),
                    serde_json::json!(notification.bytes.len() > 64),
                );
                self.diagnostic(event);
            }
            Err(error) => {
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Warn,
                    DiagnosticCategory::Connection,
                    "connectionDisconnected",
                );
                event.connection_generation = Some(generation);
                event.details.insert(
                    "transportCode".into(),
                    serde_json::json!(format!("{error:?}")),
                );
                self.diagnostic(event);
            }
        }
        result
    }

    async fn wait_for_adjustment(
        &self,
        inner: &mut DeviceInner,
        stop: &mut watch::Receiver<bool>,
    ) -> Result<(), DeviceError> {
        loop {
            let generation = inner
                .lease
                .as_ref()
                .ok_or(DeviceError::Unreachable)?
                .generation;
            let notification = tokio::select! {
                _ = Self::wait_for_stop(stop) => return Err(DeviceError::Stopped),
                notification = self.diagnostic_notification(inner.lease.as_mut().expect("lease checked"), generation) => notification,
                _ = tokio::time::sleep(self.notification_gap) => return Ok(()),
            };
            let notification = notification.map_err(|_| DeviceError::PushUnconfirmed)?;
            if notification.generation != generation
                || notification.characteristic != Characteristic::SysState
            {
                continue;
            }
            match decode_system_state(&notification.bytes) {
                Ok(SystemState::Active) => {
                    let mut observation = self.observation.read().await.clone();
                    observation.basis = ObservationBasis::LiveNotification;
                    observation.device_state = ObservedDeviceState::Active;
                    observation.activity_origin = ActivityOrigin::ParameterAdjustment;
                    observation.observed_at = Some(Utc::now().to_rfc3339());
                    observation.connection_generation = Some(generation);
                    *self.observation.write().await = observation;
                }
                Ok(SystemState::Idle) => return Ok(()),
                Err(_) => return Err(DeviceError::PushUnconfirmed),
            }
        }
    }

    async fn release(&self, inner: &mut DeviceInner) -> Result<(), DeviceError> {
        let Some(lease) = inner.lease.as_mut() else {
            let physical = self.physical.read().await.clone();
            if physical.state == PhysicalState::ReleaseUnconfirmed {
                inner
                    .transport
                    .resolve_release()
                    .await
                    .map_err(|_| DeviceError::ReleaseUnconfirmed)?;
                *self.physical.write().await = PhysicalConnection {
                    state: PhysicalState::Disconnected,
                    generation: physical.generation,
                };
            }
            return Ok(());
        };
        let generation = lease.connection.generation();
        *self.physical.write().await = PhysicalConnection {
            state: PhysicalState::Disconnecting,
            generation,
        };
        let result = lease.connection.disconnect().await;
        match result {
            Ok(()) => {
                inner.lease = None;
                let mut observation = self.observation.read().await.clone();
                if observation.device_state != ObservedDeviceState::Unknown {
                    observation.basis = ObservationBasis::LastKnown;
                    observation.connection_generation = None;
                    *self.observation.write().await = observation;
                }
                *self.physical.write().await = PhysicalConnection {
                    state: PhysicalState::Disconnected,
                    generation,
                };
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Info,
                    DiagnosticCategory::Release,
                    "releaseConfirmed",
                );
                event.connection_generation = Some(generation);
                event
                    .details
                    .insert("result".into(), serde_json::json!("ok"));
                self.diagnostic(event);
                Ok(())
            }
            Err(_) => {
                *self.observation.write().await = Observation::none();
                *self.physical.write().await = PhysicalConnection {
                    state: PhysicalState::ReleaseUnconfirmed,
                    generation,
                };
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Error,
                    DiagnosticCategory::Release,
                    "releaseFailed",
                );
                event.connection_generation = Some(generation);
                event.details.insert(
                    "errorCode".into(),
                    serde_json::json!(DeviceError::ReleaseUnconfirmed.code()),
                );
                self.diagnostic(event);
                Err(DeviceError::ReleaseUnconfirmed)
            }
        }
    }

    pub async fn load_parameters(
        &self,
        operation_id: &str,
        target: &Parameters,
        journal: &dyn WriteJournal,
        mut stop: watch::Receiver<bool>,
    ) -> Result<LoadOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = self
            .load_parameters_inner(&mut inner, operation_id, target, journal, &mut stop)
            .await;
        if matches!(result, Err(DeviceError::Stopped)) {
            return result;
        }
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(release)) => Err(release),
            (result, Ok(())) => result,
        }
    }

    async fn recover_load_snapshot(
        &self,
        inner: &mut DeviceInner,
        target: &Parameters,
        stop: &mut watch::Receiver<bool>,
    ) -> Result<LoadOutcome, DeviceError> {
        let mut waited_for_adjustment = false;
        let mut failed_checks = 0usize;
        loop {
            let snapshot = match self.read_snapshot(inner).await {
                Ok(snapshot) => snapshot,
                Err(DeviceError::Stopped) => return Err(DeviceError::Stopped),
                Err(DeviceError::GenerationChanged) => return Err(DeviceError::GenerationChanged),
                Err(_) => {
                    failed_checks += 1;
                    if failed_checks == 3 {
                        *self.observation.write().await = Observation::none();
                        return Err(DeviceError::PushUnconfirmed);
                    }
                    continue;
                }
            };
            let origin = if snapshot.state == SystemState::Active {
                ActivityOrigin::ParameterAdjustment
            } else {
                ActivityOrigin::None
            };
            let observation = Self::observation_from(&snapshot, origin);
            *self.observation.write().await = observation.clone();
            if snapshot.state == SystemState::Active {
                if waited_for_adjustment {
                    return Err(DeviceError::PushUnconfirmed);
                }
                waited_for_adjustment = true;
                self.wait_for_adjustment(inner, stop).await?;
                continue;
            }
            if !Self::matches(target, &snapshot) {
                return Err(DeviceError::PushNotInPlace);
            }
            return Ok(LoadOutcome {
                observation,
                already_in_place: false,
                verification_attempts: 1,
            });
        }
    }

    async fn load_parameters_inner(
        &self,
        inner: &mut DeviceInner,
        operation_id: &str,
        target: &Parameters,
        journal: &dyn WriteJournal,
        stop: &mut watch::Receiver<bool>,
    ) -> Result<LoadOutcome, DeviceError> {
        let preflight = self.read_snapshot(inner).await?;
        let origin = if preflight.state == SystemState::Active {
            ActivityOrigin::UnknownOrigin
        } else {
            ActivityOrigin::None
        };
        *self.observation.write().await = Self::observation_from(&preflight, origin);
        if preflight.state == SystemState::Active {
            return Err(DeviceError::DeviceBusy);
        }
        if Self::matches(target, &preflight) {
            return Ok(LoadOutcome {
                observation: Self::observation_from(&preflight, ActivityOrigin::None),
                already_in_place: true,
                verification_attempts: 0,
            });
        }
        for (characteristic, value) in [
            (Characteristic::TfAngle, target.target_grind_setting),
            (Characteristic::BootSign, BootCommand::Apply.value()),
            (Characteristic::MtRpm, target.motor_setting),
            (Characteristic::XdRpm, target.feed_setting),
        ] {
            match self
                .write(inner, operation_id, journal, characteristic, value, stop)
                .await
            {
                Ok(()) => {}
                Err(DeviceError::WriteUnknown) => {
                    return self.recover_load_snapshot(inner, target, stop).await;
                }
                Err(error) => return Err(error),
            }
        }
        self.wait_for_adjustment(inner, stop).await?;
        let mut mismatch_attempts = 0usize;
        let mut failed_checks = 0usize;
        loop {
            if *stop.borrow() {
                return Err(DeviceError::Stopped);
            }
            match self.read_snapshot(inner).await {
                Ok(final_read)
                    if final_read.state == SystemState::Idle
                        && Self::matches(target, &final_read) =>
                {
                    let observation = Self::observation_from(&final_read, ActivityOrigin::None);
                    *self.observation.write().await = observation.clone();
                    return Ok(LoadOutcome {
                        observation,
                        already_in_place: false,
                        verification_attempts: mismatch_attempts + 1,
                    });
                }
                Ok(_) => {
                    mismatch_attempts += 1;
                    if mismatch_attempts == 11 {
                        return Err(DeviceError::PushNotInPlace);
                    }
                    tokio::select! {
                        _ = Self::wait_for_stop(stop) => return Err(DeviceError::Stopped),
                        _ = tokio::time::sleep(Duration::from_millis(300)) => {}
                    }
                }
                Err(DeviceError::Stopped) => return Err(DeviceError::Stopped),
                Err(DeviceError::GenerationChanged) => return Err(DeviceError::GenerationChanged),
                Err(_) => {
                    failed_checks += 1;
                    if failed_checks == 3 {
                        return Err(DeviceError::PushUnconfirmed);
                    }
                }
            }
        }
    }

    async fn read_state(&self, inner: &mut DeviceInner) -> Result<(u64, SystemState), DeviceError> {
        let generation = self.ensure_connected(inner).await?;
        let (_, bytes) = self.read_raw(inner, Characteristic::SysState).await?;
        let state = decode_system_state(&bytes).map_err(|_| DeviceError::NotWritten)?;
        Ok((generation, state))
    }

    async fn update_state_observation(
        &self,
        generation: u64,
        state: SystemState,
        basis: ObservationBasis,
        origin: ActivityOrigin,
    ) -> Observation {
        let mut observation = self.observation.read().await.clone();
        if observation.connection_generation != Some(generation) {
            observation.current_grind_setting = None;
            observation.motor_setting = None;
            observation.feed_setting = None;
        }
        observation.basis = basis;
        observation.observed_at = Some(Utc::now().to_rfc3339());
        observation.connection_generation = Some(generation);
        observation.device_state = match state {
            SystemState::Idle => ObservedDeviceState::Idle,
            SystemState::Active => ObservedDeviceState::Active,
        };
        observation.activity_origin = if state == SystemState::Idle {
            ActivityOrigin::None
        } else {
            origin
        };
        *self.observation.write().await = observation.clone();
        observation
    }

    async fn notification_state(
        &self,
        inner: &mut DeviceInner,
        stop: &mut watch::Receiver<bool>,
    ) -> Result<(u64, SystemState), DeviceError> {
        let generation = inner
            .lease
            .as_ref()
            .ok_or(DeviceError::Unreachable)?
            .generation;
        let notification = tokio::select! {
            _ = Self::wait_for_stop(stop) => return Err(DeviceError::Stopped),
            notification = self.diagnostic_notification(inner.lease.as_mut().expect("lease checked"), generation) => notification,
        };
        let notification = notification.map_err(|error| match error {
            TransportError::Disconnected => DeviceError::Unreachable,
            _ => DeviceError::ResultUnconfirmed,
        })?;
        if notification.generation != generation
            || notification.characteristic != Characteristic::SysState
        {
            return Err(DeviceError::GenerationChanged);
        }
        let state =
            decode_system_state(&notification.bytes).map_err(|_| DeviceError::ResultUnconfirmed)?;
        Ok((generation, state))
    }

    async fn wait_for_grind(
        &self,
        inner: &mut DeviceInner,
        stop: &mut watch::Receiver<bool>,
        operation_id: &str,
        journal: &dyn WriteJournal,
        mut confirmed: bool,
    ) -> Result<StartOutcome, DeviceError> {
        let mut failed_start_checks = 0usize;
        let mut recovery_failures = 0usize;
        let mut grinding_observed = confirmed;
        loop {
            if *stop.borrow() {
                return Err(DeviceError::Stopped);
            }
            if !confirmed {
                let generation = inner
                    .lease
                    .as_ref()
                    .ok_or(DeviceError::Unreachable)?
                    .generation;
                let notification = tokio::select! {
                    _ = Self::wait_for_stop(stop) => return Err(DeviceError::Stopped),
                    notification = self.diagnostic_notification(inner.lease.as_mut().expect("lease checked"), generation) => notification,
                    _ = tokio::time::sleep(self.notification_gap) => {
                        match self.read_state(inner).await {
                            Ok((_, SystemState::Active)) => {
                                confirmed = true;
                                grinding_observed = true;
                                journal.register_grind_confirmation(operation_id)?;
                                self.update_state_observation(
                                    generation,
                                    SystemState::Active,
                                    ObservationBasis::ActiveRead,
                                    ActivityOrigin::SmartStart,
                                ).await;
                                continue;
                            }
                            Ok((_, SystemState::Idle)) => return Err(DeviceError::StartUnconfirmed),
                            Err(_) => {
                                failed_start_checks += 1;
                                if failed_start_checks == 3 {
                                    return Err(DeviceError::ResultUnconfirmed);
                                }
                                continue;
                            }
                        }
                    }
                };
                let notification = match notification {
                    Ok(notification) => notification,
                    Err(TransportError::Disconnected) => {
                        *self.observation.write().await = Observation::none();
                        loop {
                            match self.read_state(inner).await {
                                Ok((generation, SystemState::Active)) => {
                                    confirmed = true;
                                    grinding_observed = true;
                                    journal.register_grind_confirmation(operation_id)?;
                                    self.update_state_observation(
                                        generation,
                                        SystemState::Active,
                                        ObservationBasis::ActiveRead,
                                        ActivityOrigin::SmartStart,
                                    )
                                    .await;
                                    break;
                                }
                                Ok((_, SystemState::Idle)) => {
                                    return Err(DeviceError::StartUnconfirmed)
                                }
                                Err(_) => {
                                    failed_start_checks += 1;
                                    if failed_start_checks == 3 {
                                        return Err(DeviceError::ResultUnconfirmed);
                                    }
                                }
                            }
                        }
                        continue;
                    }
                    Err(_) => return Err(DeviceError::ResultUnconfirmed),
                };
                if notification.generation != generation
                    || notification.characteristic != Characteristic::SysState
                {
                    continue;
                }
                match decode_system_state(&notification.bytes) {
                    Ok(SystemState::Active) => {
                        confirmed = true;
                        grinding_observed = true;
                        self.update_state_observation(
                            generation,
                            SystemState::Active,
                            ObservationBasis::LiveNotification,
                            ActivityOrigin::SmartStart,
                        )
                        .await;
                    }
                    Ok(SystemState::Idle) => return Err(DeviceError::StartUnconfirmed),
                    Err(_) => return Err(DeviceError::ResultUnconfirmed),
                }
                continue;
            }

            // Once grinding is confirmed this branch has no timer and no periodic SYS read.
            // A reported disconnect alone triggers bounded read-only recovery.
            let (generation, state) = match self.notification_state(inner, stop).await {
                Ok(notification) => notification,
                Err(DeviceError::Unreachable) => {
                    *self.observation.write().await = Observation::none();
                    loop {
                        match self.read_state(inner).await {
                            Ok((generation, state)) => {
                                let observation = self
                                    .update_state_observation(
                                        generation,
                                        state,
                                        ObservationBasis::ActiveRead,
                                        ActivityOrigin::SmartStart,
                                    )
                                    .await;
                                if state == SystemState::Idle {
                                    return Ok(StartOutcome {
                                        observation,
                                        grinding_observed,
                                    });
                                }
                                recovery_failures = 0;
                                break;
                            }
                            Err(_) => {
                                recovery_failures += 1;
                                if recovery_failures == 3 {
                                    return Err(DeviceError::ResultUnconfirmed);
                                }
                            }
                        }
                    }
                    continue;
                }
                Err(DeviceError::GenerationChanged) => continue,
                Err(error) => return Err(error),
            };
            let observation = self
                .update_state_observation(
                    generation,
                    state,
                    ObservationBasis::LiveNotification,
                    ActivityOrigin::SmartStart,
                )
                .await;
            if state == SystemState::Idle {
                return Ok(StartOutcome {
                    observation,
                    grinding_observed,
                });
            }
        }
    }

    pub async fn smart_start(
        &self,
        operation_id: &str,
        target: &Parameters,
        journal: &dyn WriteJournal,
        mut stop: watch::Receiver<bool>,
    ) -> Result<StartOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = async {
            let preflight = self.read_snapshot(&mut inner).await?;
            let origin = if preflight.state == SystemState::Active {
                ActivityOrigin::UnknownOrigin
            } else {
                ActivityOrigin::None
            };
            *self.observation.write().await = Self::observation_from(&preflight, origin);
            if preflight.state == SystemState::Active {
                return Err(DeviceError::DeviceBusy);
            }
            if !Self::matches(target, &preflight) {
                return Err(DeviceError::StaleParameters);
            }
            match self
                .write(
                    &mut inner,
                    operation_id,
                    journal,
                    Characteristic::BootSign,
                    BootCommand::SmartStart.value(),
                    &stop,
                )
                .await
            {
                Ok(()) => {
                    self.wait_for_grind(&mut inner, &mut stop, operation_id, journal, false)
                        .await
                }
                Err(DeviceError::WriteUnknown) => {
                    let mut failures = 0usize;
                    loop {
                        match self.read_state(&mut inner).await {
                            Ok((generation, SystemState::Active)) => {
                                self.update_state_observation(
                                    generation,
                                    SystemState::Active,
                                    ObservationBasis::ActiveRead,
                                    ActivityOrigin::SmartStart,
                                )
                                .await;
                                journal.register_grind_confirmation(operation_id)?;
                                return self
                                    .wait_for_grind(
                                        &mut inner,
                                        &mut stop,
                                        operation_id,
                                        journal,
                                        true,
                                    )
                                    .await;
                            }
                            Ok((_, SystemState::Idle)) => {
                                return Err(DeviceError::StartUnconfirmed)
                            }
                            Err(_) => {
                                failures += 1;
                                if failures == 3 {
                                    return Err(DeviceError::ResultUnconfirmed);
                                }
                            }
                        }
                    }
                }
                Err(error) => Err(error),
            }
        }
        .await;
        if matches!(result, Err(DeviceError::Stopped)) {
            return result;
        }
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(release)) => Err(release),
            (result, Ok(())) => result,
        }
    }

    async fn stop_observation(
        &self,
        inner: &mut DeviceInner,
        state: SystemState,
        basis: ObservationBasis,
    ) -> Result<Observation, DeviceError> {
        let generation = inner
            .lease
            .as_ref()
            .ok_or(DeviceError::Unreachable)?
            .generation;
        Ok(self
            .update_state_observation(generation, state, basis, ActivityOrigin::UnknownOrigin)
            .await)
    }

    async fn recover_stop(
        &self,
        inner: &mut DeviceInner,
        mut wait_for_notification: bool,
    ) -> Result<Observation, DeviceError> {
        let mut failures = 0usize;
        loop {
            if wait_for_notification {
                let generation = inner
                    .lease
                    .as_ref()
                    .ok_or(DeviceError::Unreachable)?
                    .generation;
                let notification = tokio::select! {
                    notification = self.diagnostic_notification(inner.lease.as_mut().expect("lease checked"), generation) => notification,
                    _ = tokio::time::sleep(self.notification_gap) => {
                        match self.read_state(inner).await {
                            Ok((_, state)) => {
                                let observation = self.stop_observation(inner, state, ObservationBasis::ActiveRead).await?;
                                if state == SystemState::Idle {
                                    return Ok(observation);
                                }
                                failures += 1;
                                if failures == 3 {
                                    return Err(DeviceError::StopUnconfirmed);
                                }
                                continue;
                            }
                            Err(_) => {
                                failures += 1;
                                if failures == 3 {
                                    return Err(DeviceError::StopUnconfirmed);
                                }
                                continue;
                            }
                        }
                    }
                };
                let notification = match notification {
                    Ok(notification) => notification,
                    Err(TransportError::Disconnected) => {
                        *self.observation.write().await = Observation::none();
                        wait_for_notification = false;
                        continue;
                    }
                    Err(_) => return Err(DeviceError::StopUnconfirmed),
                };
                if notification.generation != generation
                    || notification.characteristic != Characteristic::SysState
                {
                    continue;
                }
                let state = decode_system_state(&notification.bytes)
                    .map_err(|_| DeviceError::StopUnconfirmed)?;
                let observation = self
                    .stop_observation(inner, state, ObservationBasis::LiveNotification)
                    .await?;
                if state == SystemState::Idle {
                    return Ok(observation);
                }
                continue;
            }
            match self.read_state(inner).await {
                Ok((_, state)) => {
                    let observation = self
                        .stop_observation(inner, state, ObservationBasis::ActiveRead)
                        .await?;
                    if state == SystemState::Idle {
                        return Ok(observation);
                    }
                    failures += 1;
                    if failures == 3 {
                        return Err(DeviceError::StopUnconfirmed);
                    }
                }
                Err(_) => {
                    failures += 1;
                    if failures == 3 {
                        return Err(DeviceError::StopUnconfirmed);
                    }
                }
            }
        }
    }

    pub async fn stop(
        &self,
        operation_id: &str,
        journal: &dyn WriteJournal,
    ) -> Result<StopOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = async {
            let (_, state) = self.read_state(&mut inner).await?;
            match state {
                SystemState::Idle => Ok(StopOutcome {
                    observation: self
                        .stop_observation(
                            &mut inner,
                            SystemState::Idle,
                            ObservationBasis::ActiveRead,
                        )
                        .await?,
                    already_idle: true,
                }),
                SystemState::Active => {
                    let (_sender, stop) = watch::channel(false);
                    let write = self
                        .write(
                            &mut inner,
                            operation_id,
                            journal,
                            Characteristic::BootSign,
                            BootCommand::Stop.value(),
                            &stop,
                        )
                        .await;
                    let observation = match write {
                        Ok(()) => self.recover_stop(&mut inner, true).await?,
                        Err(DeviceError::WriteUnknown) => {
                            self.recover_stop(&mut inner, false).await?
                        }
                        Err(error) => return Err(error),
                    };
                    Ok(StopOutcome {
                        observation,
                        already_idle: false,
                    })
                }
            }
        }
        .await;
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(release)) => Err(release),
            (result, Ok(())) => result,
        }
    }

    pub async fn discover(&self) -> Result<Vec<DiscoveredDevice>, DeviceError> {
        let transport = self.inner.lock().await.transport.clone();
        let started = std::time::Instant::now();
        self.diagnostic(DiagnosticEvent::new(
            DiagnosticLevel::Info,
            DiagnosticCategory::Scan,
            "scanStarted",
        ));
        let result = transport
            .discover()
            .await
            .map_err(|_| DeviceError::BluetoothUnavailable);
        match &result {
            Ok(found) => {
                for candidate in found {
                    let mut event = DiagnosticEvent::new(
                        DiagnosticLevel::Info,
                        DiagnosticCategory::Candidate,
                        "candidateMatched",
                    );
                    event.adapter_id = candidate.adapter_id.clone();
                    event.platform_device_id = Some(candidate.platform_device_id.clone());
                    event.details.insert(
                        "displayName".into(),
                        serde_json::json!(candidate.display_name),
                    );
                    event
                        .details
                        .insert("nameSource".into(), serde_json::json!("advertisedOrCached"));
                    self.diagnostic(event);
                }
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Info,
                    DiagnosticCategory::Scan,
                    "scanFinished",
                );
                event.elapsed_millis = Some(started.elapsed().as_millis() as u64);
                event
                    .details
                    .insert("rawDeviceCount".into(), serde_json::json!(found.len()));
                event
                    .details
                    .insert("matchedDeviceCount".into(), serde_json::json!(found.len()));
                event
                    .details
                    .insert("stopped".into(), serde_json::json!(true));
                self.diagnostic(event);
            }
            Err(error) => {
                let mut event = DiagnosticEvent::new(
                    DiagnosticLevel::Warn,
                    DiagnosticCategory::Scan,
                    "scanFailed",
                );
                event.elapsed_millis = Some(started.elapsed().as_millis() as u64);
                event
                    .details
                    .insert("errorCode".into(), serde_json::json!(error.code()));
                self.diagnostic(event);
            }
        }
        result
    }

    pub async fn bind(&self, binding: Binding) -> Result<Observation, DeviceError> {
        let mut inner = self.inner.lock().await;
        if inner.lease.is_some() {
            return Err(DeviceError::DeviceBusy);
        }
        let previous = inner.binding.replace(binding);
        let result = async {
            let snapshot = self.read_snapshot(&mut inner).await?;
            let observation = Self::observation_from(
                &snapshot,
                if snapshot.state == SystemState::Active {
                    ActivityOrigin::UnknownOrigin
                } else {
                    ActivityOrigin::None
                },
            );
            *self.observation.write().await = observation.clone();
            Ok(observation)
        }
        .await;
        let release = self.release(&mut inner).await;
        match (result, release) {
            (Ok(observation), Ok(())) => Ok(observation),
            (Ok(_), Err(error)) => Err(error),
            (Err(error), release) => {
                inner.binding = previous;
                let _ = release;
                Err(error)
            }
        }
    }

    pub async fn recheck(
        &self,
        expected: Option<&Parameters>,
        stop: watch::Receiver<bool>,
    ) -> Result<LoadOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = async {
            if *stop.borrow() {
                return Err(DeviceError::Stopped);
            }
            let snapshot = self.read_snapshot(&mut inner).await?;
            let observation = Self::observation_from(
                &snapshot,
                if snapshot.state == SystemState::Active {
                    ActivityOrigin::UnknownOrigin
                } else {
                    ActivityOrigin::None
                },
            );
            *self.observation.write().await = observation.clone();
            Ok(LoadOutcome {
                already_in_place: snapshot.state == SystemState::Idle
                    && expected
                        .map(|target| Self::matches(target, &snapshot))
                        .unwrap_or(false),
                verification_attempts: 0,
                observation,
            })
        }
        .await;
        if matches!(result, Err(DeviceError::Stopped)) {
            return result;
        }
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(error)) => Err(error),
            (result, Ok(())) => result,
        }
    }

    pub async fn recover_load(
        &self,
        target: &Parameters,
        mut stop: watch::Receiver<bool>,
    ) -> Result<LoadOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = if *stop.borrow() {
            Err(DeviceError::Stopped)
        } else {
            self.recover_load_snapshot(&mut inner, target, &mut stop)
                .await
        };
        if matches!(result, Err(DeviceError::Stopped)) {
            return result;
        }
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(error)) => Err(error),
            (result, Ok(())) => result,
        }
    }

    pub async fn recover_start(
        &self,
        operation_id: &str,
        journal: &dyn WriteJournal,
        confirmed_before_restart: bool,
        mut stop: watch::Receiver<bool>,
    ) -> Result<StartOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = async {
            let snapshot = self.read_snapshot(&mut inner).await?;
            let observation = Self::observation_from(
                &snapshot,
                if snapshot.state == SystemState::Active {
                    ActivityOrigin::SmartStart
                } else {
                    ActivityOrigin::None
                },
            );
            *self.observation.write().await = observation.clone();
            match snapshot.state {
                SystemState::Idle if confirmed_before_restart => Ok(StartOutcome {
                    observation,
                    grinding_observed: true,
                }),
                SystemState::Idle => Err(DeviceError::StartUnconfirmed),
                SystemState::Active => {
                    journal.register_grind_confirmation(operation_id)?;
                    self.wait_for_grind(&mut inner, &mut stop, operation_id, journal, true)
                        .await
                }
            }
        }
        .await;
        if matches!(result, Err(DeviceError::Stopped)) {
            return result;
        }
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(error)) => Err(error),
            (result, Ok(())) => result,
        }
    }

    pub async fn recover_stop_after_restart(&self) -> Result<StopOutcome, DeviceError> {
        let mut inner = self.inner.lock().await;
        let result = async {
            let (_, state) = self.read_state(&mut inner).await?;
            let observation = match state {
                SystemState::Idle => {
                    self.stop_observation(&mut inner, state, ObservationBasis::ActiveRead)
                        .await?
                }
                SystemState::Active => self.recover_stop(&mut inner, false).await?,
            };
            Ok(StopOutcome {
                observation,
                already_idle: false,
            })
        }
        .await;
        let release = self.release(&mut inner).await;
        match (result, release) {
            (_, Err(error)) => Err(error),
            (result, Ok(())) => result,
        }
    }
}
