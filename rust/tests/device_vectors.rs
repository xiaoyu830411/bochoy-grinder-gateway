use async_trait::async_trait;
use bochoy_gateway::device::{
    Binding, BleConnection, BleTransport, DeviceManager, DiscoveredDevice, LoadOutcome,
    NoopJournal, Notification, TransportError,
};
use bochoy_gateway::protocol::{BootCommand, Characteristic, Parameters};
use serde_json::Value;
use std::{
    collections::{HashMap, VecDeque},
    fs,
    path::PathBuf,
    sync::{
        atomic::{AtomicU64, Ordering},
        Arc, Mutex,
    },
    time::Duration,
};
use tokio::sync::{broadcast, watch};

fn vector(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/vectors/device")
        .join(format!("{name}.json"));
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

fn parameters(value: &Value) -> Parameters {
    Parameters::new(
        value["targetGrindSetting"].as_u64().unwrap() as u16,
        value["motorSetting"].as_u64().unwrap() as u16,
        value["feedSetting"].as_u64().unwrap() as u16,
    )
    .unwrap()
}

#[derive(Clone)]
enum ReadResult {
    Value(u16),
    Bytes(Vec<u8>),
    Error(TransportError),
}

#[derive(Default)]
struct FakeState {
    values: HashMap<Characteristic, u16>,
    reads: HashMap<Characteristic, VecDeque<ReadResult>>,
    read_log: Vec<Characteristic>,
    writes: Vec<(Characteristic, u16)>,
    write_results: HashMap<Characteristic, VecDeque<Result<(), TransportError>>>,
    auto_notifications: VecDeque<u16>,
    stale_notifications_after_write: VecDeque<(u64, u16)>,
    trailing_notifications: VecDeque<u16>,
    notifications_after_confirmation: VecDeque<u16>,
    notification_errors: VecDeque<TransportError>,
    recovery_connect_errors: VecDeque<TransportError>,
    connects: usize,
    disconnects: usize,
    disconnect_errors: VecDeque<TransportError>,
    connect_errors: VecDeque<TransportError>,
    connect_errors_after_writes: VecDeque<TransportError>,
    disconnect_after_writes: bool,
    disconnected: bool,
    notifications_seen: usize,
    disconnect_notification_counts: Vec<usize>,
    initial_generation: Option<u64>,
    generation_after_read: Option<u64>,
}

#[derive(Clone)]
struct FakeTransport {
    state: Arc<Mutex<FakeState>>,
    notifications: broadcast::Sender<Notification>,
}

impl FakeTransport {
    fn new() -> Self {
        let (notifications, _) = broadcast::channel(64);
        Self {
            state: Arc::new(Mutex::new(FakeState::default())),
            notifications,
        }
    }

    fn set_values(&self, sys: u16, servo: u16, motor: u16, feed: u16) {
        let mut state = self.state.lock().unwrap();
        state.values.insert(Characteristic::SysState, sys);
        state.values.insert(Characteristic::ServoAngle, servo);
        state.values.insert(Characteristic::MtRpm, motor);
        state.values.insert(Characteristic::XdRpm, feed);
    }

    fn queue_read(&self, characteristic: Characteristic, result: ReadResult) {
        self.state
            .lock()
            .unwrap()
            .reads
            .entry(characteristic)
            .or_default()
            .push_back(result);
    }

    fn queue_snapshot(&self, snapshot: &Value) {
        self.queue_read(
            Characteristic::SysState,
            ReadResult::Value(snapshot["sys"].as_u64().unwrap() as u16),
        );
        self.queue_read(
            Characteristic::ServoAngle,
            ReadResult::Value(snapshot["servo"].as_u64().unwrap() as u16),
        );
        self.queue_read(
            Characteristic::MtRpm,
            ReadResult::Value(snapshot["motor"].as_u64().unwrap() as u16),
        );
        self.queue_read(
            Characteristic::XdRpm,
            ReadResult::Value(snapshot["feed"].as_u64().unwrap() as u16),
        );
    }

    fn writes(&self) -> Vec<(Characteristic, u16)> {
        self.state.lock().unwrap().writes.clone()
    }

    fn queue_write(&self, characteristic: Characteristic, result: Result<(), TransportError>) {
        self.state
            .lock()
            .unwrap()
            .write_results
            .entry(characteristic)
            .or_default()
            .push_back(result);
    }

    fn set_auto_notifications(&self, values: &Value) {
        self.state.lock().unwrap().auto_notifications = values
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_u64().unwrap() as u16)
            .collect();
    }

    fn disconnect_notification_counts(&self) -> Vec<usize> {
        self.state
            .lock()
            .unwrap()
            .disconnect_notification_counts
            .clone()
    }

    fn read_log(&self) -> Vec<Characteristic> {
        self.state.lock().unwrap().read_log.clone()
    }

    fn disconnects(&self) -> usize {
        self.state.lock().unwrap().disconnects
    }

    fn manager(&self) -> DeviceManager {
        DeviceManager::with_notification_gap(
            Arc::new(self.clone()),
            Some(Binding {
                display_name: "Fake CRYSTAL".into(),
                platform_device_id: "fake-device".into(),
                adapter_id: None,
            }),
            Duration::from_millis(5),
        )
    }

    fn idle_stop(&self) -> watch::Receiver<bool> {
        let (sender, receiver) = watch::channel(false);
        drop(sender);
        receiver
    }
}

struct FakeConnection {
    generation: Arc<AtomicU64>,
    state: Arc<Mutex<FakeState>>,
    notifications: broadcast::Receiver<Notification>,
    sender: broadcast::Sender<Notification>,
}

#[async_trait]
impl BleTransport for FakeTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(vec![])
    }

    async fn connect(
        &self,
        platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        assert_eq!(platform_device_id, "fake-device");
        self.state.lock().unwrap().connects += 1;
        if let Some(error) = self.state.lock().unwrap().connect_errors.pop_front() {
            return Err(error);
        }
        self.state.lock().unwrap().disconnected = false;
        let initial_generation = self
            .state
            .lock()
            .unwrap()
            .initial_generation
            .unwrap_or(generation);
        Ok(Box::new(FakeConnection {
            generation: Arc::new(AtomicU64::new(initial_generation)),
            state: self.state.clone(),
            notifications: self.notifications.subscribe(),
            sender: self.notifications.clone(),
        }))
    }
}

#[async_trait]
impl BleConnection for FakeConnection {
    fn generation(&self) -> u64 {
        self.generation.load(Ordering::SeqCst)
    }

    fn is_connected(&self) -> bool {
        !self.state.lock().unwrap().disconnected
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        let result = {
            let mut state = self.state.lock().unwrap();
            state.read_log.push(characteristic);
            state
                .reads
                .entry(characteristic)
                .or_default()
                .pop_front()
                .unwrap_or_else(|| {
                    ReadResult::Value(state.values.get(&characteristic).copied().unwrap_or(0))
                })
        };
        if let Some(generation) = self.state.lock().unwrap().generation_after_read.take() {
            self.generation.store(generation, Ordering::SeqCst);
        }
        if characteristic == Characteristic::SysState && matches!(&result, ReadResult::Value(1)) {
            let notifications = self
                .state
                .lock()
                .unwrap()
                .notifications_after_confirmation
                .drain(..)
                .collect::<Vec<_>>();
            for value in notifications {
                self.sender
                    .send(Notification {
                        generation: self.generation.load(Ordering::SeqCst),
                        characteristic: Characteristic::SysState,
                        bytes: value.to_be_bytes().to_vec(),
                    })
                    .ok();
            }
        }
        match result {
            ReadResult::Value(value) => Ok(value.to_be_bytes().to_vec()),
            ReadResult::Bytes(bytes) => Ok(bytes),
            ReadResult::Error(error) => Err(error),
        }
    }

    async fn write(
        &self,
        characteristic: Characteristic,
        value: u16,
    ) -> Result<(), TransportError> {
        let (result, notifications, stale, trailing) = {
            let mut state = self.state.lock().unwrap();
            state.writes.push((characteristic, value));
            let result = state
                .write_results
                .entry(characteristic)
                .or_default()
                .pop_front()
                .unwrap_or(Ok(()));
            if !matches!(result, Err(TransportError::NotWritten)) {
                if characteristic == Characteristic::TfAngle {
                    state.values.insert(Characteristic::ServoAngle, value);
                } else if characteristic == Characteristic::BootSign
                    && value == BootCommand::Apply.value()
                {
                    state.values.insert(Characteristic::SysState, 0);
                } else {
                    state.values.insert(characteristic, value);
                }
            }
            let notifications = if characteristic == Characteristic::BootSign {
                state.auto_notifications.drain(..).collect::<Vec<_>>()
            } else {
                vec![]
            };
            let (stale, trailing) = if characteristic == Characteristic::BootSign {
                (
                    state
                        .stale_notifications_after_write
                        .drain(..)
                        .collect::<Vec<_>>(),
                    state.trailing_notifications.drain(..).collect::<Vec<_>>(),
                )
            } else {
                (vec![], vec![])
            };
            (result, notifications, stale, trailing)
        };
        if characteristic == Characteristic::XdRpm
            && self.state.lock().unwrap().disconnect_after_writes
        {
            let mut state = self.state.lock().unwrap();
            state.disconnected = true;
            let errors = state
                .connect_errors_after_writes
                .drain(..)
                .collect::<Vec<_>>();
            state.connect_errors.extend(errors);
        }
        for value in notifications {
            self.sender
                .send(Notification {
                    generation: self.generation.load(Ordering::SeqCst),
                    characteristic: Characteristic::SysState,
                    bytes: value.to_be_bytes().to_vec(),
                })
                .ok();
        }
        for (generation, value) in stale {
            self.sender
                .send(Notification {
                    generation,
                    characteristic: Characteristic::SysState,
                    bytes: value.to_be_bytes().to_vec(),
                })
                .ok();
        }
        for value in trailing {
            self.sender
                .send(Notification {
                    generation: self.generation.load(Ordering::SeqCst),
                    characteristic: Characteristic::SysState,
                    bytes: value.to_be_bytes().to_vec(),
                })
                .ok();
        }
        result
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        match self.notifications.try_recv() {
            Ok(notification) => {
                self.state.lock().unwrap().notifications_seen += 1;
                return Ok(notification);
            }
            Err(broadcast::error::TryRecvError::Empty) => {}
            Err(broadcast::error::TryRecvError::Lagged(_)) => {}
            Err(broadcast::error::TryRecvError::Closed) => {
                return Err(TransportError::Disconnected)
            }
        }
        let injected_error = self.state.lock().unwrap().notification_errors.pop_front();
        if let Some(error) = injected_error {
            let mut state = self.state.lock().unwrap();
            state.disconnected = true;
            let errors = state.recovery_connect_errors.drain(..).collect::<Vec<_>>();
            state.connect_errors.extend(errors);
            return Err(error);
        }
        loop {
            match self.notifications.recv().await {
                Ok(notification) => {
                    self.state.lock().unwrap().notifications_seen += 1;
                    return Ok(notification);
                }
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => {
                    return Err(TransportError::Disconnected)
                }
            }
        }
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        let mut state = self.state.lock().unwrap();
        state.disconnects += 1;
        if let Some(error) = state.disconnect_errors.pop_front() {
            return Err(error);
        }
        let notifications_seen = state.notifications_seen;
        state
            .disconnect_notification_counts
            .push(notifications_seen);
        Ok(())
    }
}

async fn load(manager: &DeviceManager, target: &Parameters) -> Result<LoadOutcome, String> {
    let stop = {
        let (sender, receiver) = watch::channel(false);
        drop(sender);
        receiver
    };
    manager
        .load_parameters("op-test", target, &NoopJournal, stop)
        .await
        .map_err(|error| error.code().to_string())
}

#[tokio::test]
async fn shared_zero_write_vector_preserves_actual_servo_and_releases() {
    let vector = vector("zero-write-within-servo-tolerance");
    let fake = FakeTransport::new();
    for read in vector["given"]["reads"].as_array().unwrap() {
        let characteristic: Characteristic =
            serde_json::from_value(read["characteristic"].clone()).unwrap();
        fake.queue_read(
            characteristic,
            ReadResult::Value(read["value"].as_u64().unwrap() as u16),
        );
    }
    let outcome = load(&fake.manager(), &parameters(&vector["given"]["target"]))
        .await
        .unwrap();
    let expected_reads: Vec<Characteristic> = vector["expected"]["reads"]
        .as_array()
        .unwrap()
        .iter()
        .map(|name| serde_json::from_value(name.clone()).unwrap())
        .collect();
    assert_eq!(fake.read_log(), expected_reads);
    assert!(fake.writes().is_empty());
    assert!(outcome.already_in_place);
    assert_eq!(
        outcome.observation.current_grind_setting,
        Some(
            vector["expected"]["observedCurrentGrindSetting"]
                .as_u64()
                .unwrap() as u16
        )
    );
    assert_eq!(vector["expected"]["releaseAfter"], "OPERATION_END");
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test]
async fn shared_mismatch_vectors_require_complete_ordered_four_writes() {
    for name in [
        "full-four-write-order",
        "motor-mismatch-requires-all-four",
        "feed-mismatch-requires-all-four",
        "servo-outside-tolerance",
    ] {
        let vector = vector(name);
        let fake = FakeTransport::new();
        let preflight = &vector["given"]["preflight"];
        fake.set_values(
            preflight["sys"].as_u64().unwrap() as u16,
            preflight["servo"].as_u64().unwrap() as u16,
            preflight["motor"].as_u64().unwrap() as u16,
            preflight["feed"].as_u64().unwrap() as u16,
        );
        fake.queue_snapshot(preflight);
        if let Some(notifications) = vector["given"].get("adjustmentNotifications") {
            fake.state.lock().unwrap().auto_notifications = notifications
                .as_array()
                .unwrap()
                .iter()
                .map(|value| value.as_u64().unwrap() as u16)
                .collect();
        }
        fake.queue_snapshot(&vector["given"]["finalRead"]);
        let outcome = load(&fake.manager(), &parameters(&vector["given"]["target"]))
            .await
            .unwrap();
        let expected_writes: Vec<Characteristic> = vector["expected"]["writes"]
            .as_array()
            .unwrap()
            .iter()
            .map(|name| match name.as_str().unwrap() {
                "BOOT5" => Characteristic::BootSign,
                _ => serde_json::from_value(name.clone()).unwrap(),
            })
            .collect();
        assert_eq!(
            fake.writes()
                .iter()
                .map(|write| write.0)
                .collect::<Vec<_>>(),
            expected_writes,
            "{name}"
        );
        if let Some(values) = vector["expected"].get("writeValues") {
            let values: Vec<u16> = values
                .as_array()
                .unwrap()
                .iter()
                .map(|value| value.as_u64().unwrap() as u16)
                .collect();
            assert_eq!(
                fake.writes()
                    .iter()
                    .map(|write| write.1)
                    .collect::<Vec<_>>(),
                values
            );
        }
        assert!(!outcome.already_in_place, "{name}");
        assert_eq!(fake.disconnects(), 1, "{name}");
    }
}

#[tokio::test]
async fn shared_preflight_transport_failure_never_falls_back_to_writes() {
    let vector = vector("preflight-read-failure-zero-write");
    let fake = FakeTransport::new();
    for read in vector["given"]["reads"].as_array().unwrap() {
        let characteristic: Characteristic =
            serde_json::from_value(read["characteristic"].clone()).unwrap();
        fake.queue_read(
            characteristic,
            if read.get("error").is_some() {
                ReadResult::Error(TransportError::Other)
            } else {
                ReadResult::Value(read["value"].as_u64().unwrap() as u16)
            },
        );
    }
    let error = load(&fake.manager(), &parameters(&vector["given"]["target"]))
        .await
        .unwrap_err();
    assert_eq!(error, vector["expected"]["code"]);
    assert!(fake.writes().is_empty());
    assert!(!vector["expected"]["fallbackFourWrite"].as_bool().unwrap());
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test(start_paused = true)]
async fn unknown_apply_recovers_active_adjustment_without_continuing_write_sequence() {
    let fake = FakeTransport::new();
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":800,"motor":1200,"feed":100}));
    fake.queue_write(Characteristic::BootSign, Err(TransportError::WriteUnknown));
    fake.queue_snapshot(&serde_json::json!({"sys":1,"servo":830,"motor":1200,"feed":100}));
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":830,"motor":1200,"feed":100}));
    fake.set_auto_notifications(&serde_json::json!([0]));
    let outcome = load(&fake.manager(), &Parameters::new(830, 1200, 100).unwrap())
        .await
        .unwrap();
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(
        fake.writes(),
        vec![
            (Characteristic::TfAngle, 830),
            (Characteristic::BootSign, 5),
        ]
    );
    assert_eq!(
        fake.read_log()
            .iter()
            .filter(|c| **c == Characteristic::SysState)
            .count(),
        3
    );
}

#[tokio::test(start_paused = true)]
async fn unknown_parameter_write_recovery_has_three_read_failure_budget() {
    let fake = FakeTransport::new();
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":800,"motor":1200,"feed":100}));
    fake.queue_write(Characteristic::XdRpm, Err(TransportError::WriteUnknown));
    for _ in 0..3 {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Error(TransportError::Other),
        );
    }
    let error = load(&fake.manager(), &Parameters::new(830, 1200, 100).unwrap())
        .await
        .unwrap_err();
    assert_eq!(error, "push_unconfirmed");
    assert_eq!(fake.writes().len(), 4);
    assert_eq!(
        fake.read_log()
            .iter()
            .filter(|c| **c == Characteristic::SysState)
            .count(),
        4
    );
}

#[tokio::test(start_paused = true)]
async fn unknown_parameter_write_recovers_by_reading_without_replaying_writes() {
    let fake = FakeTransport::new();
    fake.set_values(0, 800, 1100, 90);
    let target = Parameters::new(830, 1200, 100).unwrap();
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":800,"motor":1100,"feed":90}));
    fake.queue_write(Characteristic::XdRpm, Err(TransportError::WriteUnknown));
    fake.queue_read(Characteristic::SysState, ReadResult::Value(0));
    fake.queue_read(Characteristic::ServoAngle, ReadResult::Value(830));
    fake.queue_read(Characteristic::MtRpm, ReadResult::Value(1200));
    fake.queue_read(Characteristic::XdRpm, ReadResult::Value(100));
    let outcome = load(&fake.manager(), &target).await.unwrap();
    assert!(!outcome.already_in_place);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(outcome.observation.current_grind_setting, Some(830));
    assert_eq!(
        fake.writes(),
        vec![
            (Characteristic::TfAngle, 830),
            (Characteristic::BootSign, 5),
            (Characteristic::MtRpm, 1200),
            (Characteristic::XdRpm, 100),
        ]
    );
    let sys_reads = fake
        .read_log()
        .iter()
        .filter(|c| **c == Characteristic::SysState)
        .count();
    assert_eq!(
        sys_reads, 2,
        "one preflight and one read-only recovery snapshot"
    );
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test(start_paused = true)]
async fn shared_mismatch_budget_is_eleven_rounds_over_three_seconds() {
    let vector = vector("mismatch-eleven-round-budget");
    let fake = FakeTransport::new();
    fake.queue_snapshot(&vector["given"]["preflight"]);
    for _ in 0..vector["expected"]["verificationAttempts"].as_u64().unwrap() {
        fake.queue_snapshot(&vector["given"]["finalRead"]);
    }
    let manager = DeviceManager::with_notification_gap(
        Arc::new(fake.clone()),
        Some(Binding {
            display_name: "Fake CRYSTAL".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::ZERO,
    );
    let started = tokio::time::Instant::now();
    let error = load(&manager, &parameters(&vector["given"]["target"]))
        .await
        .unwrap_err();
    assert_eq!(error, vector["expected"]["code"]);
    assert_eq!(
        started.elapsed(),
        Duration::from_millis(
            vector["expected"]["maximumMismatchWindowMilliseconds"]
                .as_u64()
                .unwrap()
        )
    );
    assert_eq!(
        fake.read_log()
            .iter()
            .filter(|characteristic| **characteristic == Characteristic::SysState)
            .count(),
        1 + vector["expected"]["verificationAttempts"].as_u64().unwrap() as usize
    );
    assert_eq!(fake.writes().len(), 4);
    assert_eq!(vector["expected"]["additionalWritesAfterBudget"], 0);
}

#[tokio::test(start_paused = true)]
async fn shared_transport_decode_and_connect_failures_use_one_three_check_budget() {
    let vector = vector("transport-shared-three-check-budget");
    let fake = FakeTransport::new();
    fake.queue_snapshot(&vector["given"]["preflight"]);
    fake.state.lock().unwrap().disconnect_after_writes = true;
    for failure in vector["given"]["verificationFailures"].as_array().unwrap() {
        match failure.as_str().unwrap() {
            "connect" => fake
                .state
                .lock()
                .unwrap()
                .connect_errors_after_writes
                .push_back(TransportError::Other),
            "read" => fake.queue_read(
                Characteristic::SysState,
                ReadResult::Error(TransportError::Other),
            ),
            "decode" => fake.queue_read(Characteristic::SysState, ReadResult::Bytes(vec![0])),
            other => panic!("unknown shared failure {other}"),
        }
    }
    let manager = DeviceManager::with_notification_gap(
        Arc::new(fake.clone()),
        Some(Binding {
            display_name: "Fake CRYSTAL".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::ZERO,
    );
    let error = load(&manager, &parameters(&vector["given"]["target"]))
        .await
        .unwrap_err();
    assert_eq!(error, vector["expected"]["code"]);
    assert_eq!(fake.writes().len(), 4);
    assert_eq!(vector["expected"]["replayWrites"], 0);
    assert_eq!(vector["expected"]["completeFailedChecks"], 3);
    assert!(!vector["expected"]["ready"].as_bool().unwrap());
}

#[tokio::test(start_paused = true)]
async fn shared_start_confirmation_gap_uses_one_read_then_notification_only() {
    let vector = vector("start-confirmation-read-fallback");
    let fake = FakeTransport::new();
    fake.queue_snapshot(&vector["given"]["freshPrecheck"]);
    for state in vector["given"]["confirmationReads"].as_array().unwrap() {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Value(state.as_u64().unwrap() as u16),
        );
    }
    fake.state.lock().unwrap().notifications_after_confirmation = vector["given"]
        ["notificationsAfterConfirmation"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_u64().unwrap() as u16)
        .collect();
    let manager = DeviceManager::with_notification_gap(
        Arc::new(fake.clone()),
        Some(Binding {
            display_name: "Fake CRYSTAL".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::from_secs(vector["given"]["notificationGapSeconds"].as_u64().unwrap()),
    );
    let outcome = manager
        .smart_start(
            "op-start-read-fallback",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        )
        .await
        .unwrap();
    assert!(outcome.grinding_observed);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 3)]);
    assert_eq!(vector["expected"]["boot3Retries"], 0);
    let total_sys_reads = fake
        .read_log()
        .iter()
        .filter(|c| **c == Characteristic::SysState)
        .count();
    assert_eq!(total_sys_reads, 2);
    assert_eq!(vector["expected"]["activeSysReadsBeforeConfirmation"], 1);
    assert_eq!(vector["expected"]["activeSysReadsAfterConfirmation"], 0);
    assert_eq!(vector["expected"]["releaseAfter"], "KNOWN_IDLE");
}

#[tokio::test(start_paused = true)]
async fn shared_adjustment_notification_timeout_uses_bounded_read_fallback() {
    let vector = vector("adjustment-notification-timeout");
    let fake = FakeTransport::new();
    fake.queue_snapshot(&vector["given"]["preflight"]);
    for snapshot in vector["given"]["finalReads"].as_array().unwrap() {
        fake.queue_snapshot(snapshot);
    }
    let manager = DeviceManager::with_notification_gap(
        Arc::new(fake.clone()),
        Some(Binding {
            display_name: "Fake CRYSTAL".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::from_secs(vector["given"]["notificationGapSeconds"].as_u64().unwrap()),
    );
    let outcome = load(&manager, &parameters(&vector["given"]["target"]))
        .await
        .unwrap();
    assert!(!outcome.already_in_place);
    assert_eq!(
        outcome.verification_attempts,
        vector["expected"]["completeVerificationChecks"]
            .as_u64()
            .unwrap() as usize
    );
    let expected_writes: Vec<Characteristic> = vector["expected"]["writes"]
        .as_array()
        .unwrap()
        .iter()
        .map(|name| match name.as_str().unwrap() {
            "BOOT5" => Characteristic::BootSign,
            _ => serde_json::from_value(name.clone()).unwrap(),
        })
        .collect();
    assert_eq!(
        fake.writes().iter().map(|w| w.0).collect::<Vec<_>>(),
        expected_writes
    );
    assert_eq!(vector["expected"]["replayWrites"], 0);
    assert!(vector["expected"]["ready"].as_bool().unwrap());
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test(start_paused = true)]
async fn shared_stop_notification_timeout_uses_read_fallback_without_replay() {
    let vector = vector("stop-notification-read-fallback");
    let fake = FakeTransport::new();
    fake.queue_read(
        Characteristic::SysState,
        ReadResult::Value(vector["given"]["freshState"].as_u64().unwrap() as u16),
    );
    for state in vector["given"]["recoveryReads"].as_array().unwrap() {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Value(state.as_u64().unwrap() as u16),
        );
    }
    let manager = DeviceManager::with_notification_gap(
        Arc::new(fake.clone()),
        Some(Binding {
            display_name: "Fake CRYSTAL".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        }),
        Duration::from_secs(vector["given"]["notificationGapSeconds"].as_u64().unwrap()),
    );
    let outcome = manager
        .stop("op-stop-read-fallback", &NoopJournal)
        .await
        .unwrap();
    assert!(!outcome.already_idle);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 4)]);
    assert_eq!(vector["expected"]["boot4Retries"], 0);
    assert_eq!(vector["expected"]["activeRecoveryReads"], 1);
    assert_eq!(
        fake.read_log()
            .iter()
            .filter(|c| **c == Characteristic::SysState)
            .count(),
        2
    );
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test(start_paused = true)]
async fn shared_unknown_start_uses_read_only_recovery_then_waits_for_idle() {
    let vector = vector("unknown-start-read-only-recovery");
    let fake = FakeTransport::new();
    fake.queue_snapshot(&vector["given"]["freshPrecheck"]);
    for state in vector["given"]["recoveryReads"].as_array().unwrap() {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Value(state.as_u64().unwrap() as u16),
        );
    }
    fake.queue_write(Characteristic::BootSign, Err(TransportError::WriteUnknown));
    fake.set_auto_notifications(&vector["given"]["notifications"]);
    let target = Parameters::new(830, 1200, 100).unwrap();
    let manager = fake.manager();
    let outcome = manager
        .smart_start("op-start", &target, &NoopJournal, fake.idle_stop())
        .await
        .unwrap();
    assert!(outcome.grinding_observed);
    assert_eq!(
        fake.writes(),
        vec![(Characteristic::BootSign, BootCommand::SmartStart.value())]
    );
    assert_eq!(vector["expected"]["boot3Retries"], 0);
    assert!(vector["expected"]["recoveryReadOnly"].as_bool().unwrap());
    assert_eq!(fake.disconnects(), 1);
    assert_eq!(fake.disconnect_notification_counts(), vec![1]);
}

#[tokio::test]
async fn start_confirmation_disconnect_uses_bounded_read_recovery_without_replay() {
    let fake = FakeTransport::new();
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":830,"motor":1200,"feed":100}));
    fake.queue_read(Characteristic::SysState, ReadResult::Value(1));
    fake.state
        .lock()
        .unwrap()
        .notification_errors
        .push_back(TransportError::Disconnected);
    fake.state
        .lock()
        .unwrap()
        .notifications_after_confirmation
        .push_back(0);
    let outcome = fake
        .manager()
        .smart_start(
            "op-start-disconnected-before-confirmation",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        )
        .await
        .unwrap();
    assert!(outcome.grinding_observed);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 3)]);
    assert_eq!(fake.state.lock().unwrap().connects, 2);
}

#[tokio::test(start_paused = true)]
async fn shared_active_grind_is_notification_driven_without_sys_polling() {
    let vector = vector("active-grind-notification-no-polling");
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    fake.set_auto_notifications(&vector["given"]["notifications"]);
    let target = Parameters::new(830, 1200, 100).unwrap();
    let manager = fake.manager();
    let outcome = manager
        .smart_start("op-start", &target, &NoopJournal, fake.idle_stop())
        .await
        .unwrap();
    assert!(outcome.grinding_observed);
    let sys_reads = fake
        .read_log()
        .iter()
        .filter(|characteristic| **characteristic == Characteristic::SysState)
        .count();
    assert_eq!(
        sys_reads,
        1 + vector["expected"]["activeSysReads"].as_u64().unwrap() as usize
    );
    assert_eq!(vector["expected"]["pollingTimers"], 0);
    assert_eq!(fake.disconnect_notification_counts(), vec![4]);
    assert!(!vector["expected"]["releaseAfterBoot3Ack"]
        .as_bool()
        .unwrap());
    assert!(!vector["expected"]["releaseAfterFirstSys1"]
        .as_bool()
        .unwrap());
    assert_eq!(vector["expected"]["releaseAfter"], "KNOWN_IDLE");
}

#[tokio::test(start_paused = true)]
async fn restart_parameter_recovery_waits_for_adjustment_idle_without_writes() {
    let fake = FakeTransport::new();
    fake.queue_snapshot(&serde_json::json!({"sys":1,"servo":830,"motor":1200,"feed":100}));
    fake.queue_snapshot(&serde_json::json!({"sys":0,"servo":830,"motor":1200,"feed":100}));
    fake.state
        .lock()
        .unwrap()
        .notifications_after_confirmation
        .push_back(0);
    let outcome = fake
        .manager()
        .recover_load(&Parameters::new(830, 1200, 100).unwrap(), fake.idle_stop())
        .await
        .unwrap();
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(outcome.verification_attempts, 1);
    assert!(fake.writes().is_empty());
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test]
async fn stale_generation_idle_notification_is_ignored_during_active_grind() {
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    fake.set_auto_notifications(&serde_json::json!([1]));
    fake.state
        .lock()
        .unwrap()
        .stale_notifications_after_write
        .push_back((0, 0));
    fake.state
        .lock()
        .unwrap()
        .trailing_notifications
        .push_back(0);
    let manager = fake.manager();
    let outcome = tokio::time::timeout(
        Duration::from_secs(1),
        manager.smart_start(
            "op-stale-notification",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        ),
    )
    .await
    .unwrap()
    .unwrap();
    assert!(outcome.grinding_observed);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(
        outcome.observation.basis,
        bochoy_gateway::device::ObservationBasis::LiveNotification
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 3)]);
    assert_eq!(fake.disconnect_notification_counts(), vec![3]);
}

#[tokio::test]
async fn active_grind_recovery_read_failures_exhaust_without_waiting_for_notifications() {
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    fake.set_auto_notifications(&serde_json::json!([1]));
    fake.state
        .lock()
        .unwrap()
        .notification_errors
        .push_back(TransportError::Disconnected);
    fake.queue_read(Characteristic::SysState, ReadResult::Value(0));
    for _ in 0..3 {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Error(TransportError::Other),
        );
    }
    let manager = fake.manager();
    let error = tokio::time::timeout(
        Duration::from_secs(1),
        manager.smart_start(
            "op-disconnected-grind-read-budget",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        ),
    )
    .await
    .expect("three failed recovery reads must terminate without a notification")
    .unwrap_err();
    assert_eq!(error.code(), "result_unconfirmed");
    assert_eq!(
        manager.observation().await,
        bochoy_gateway::device::Observation::none()
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 3)]);
    assert_eq!(fake.state.lock().unwrap().connects, 2);
}

#[tokio::test]
async fn active_grind_disconnect_recovers_read_only_until_real_idle() {
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    fake.set_auto_notifications(&serde_json::json!([1]));
    fake.state
        .lock()
        .unwrap()
        .notification_errors
        .push_back(TransportError::Disconnected);
    let manager = fake.manager();
    let outcome = tokio::time::timeout(
        Duration::from_secs(1),
        manager.smart_start(
            "op-disconnected-grind",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        ),
    )
    .await
    .expect("disconnect recovery must remain bounded")
    .unwrap();
    assert!(outcome.grinding_observed);
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(fake.state.lock().unwrap().connects, 2);
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 3)]);
    assert_eq!(
        fake.read_log()
            .iter()
            .filter(|c| **c == Characteristic::SysState)
            .count(),
        2
    );
}

#[tokio::test(start_paused = true)]
async fn shared_unknown_stop_never_replays_boot4() {
    let vector = vector("unknown-stop-read-only-recovery");
    let fake = FakeTransport::new();
    fake.queue_read(
        Characteristic::SysState,
        ReadResult::Value(vector["given"]["initialRead"].as_u64().unwrap() as u16),
    );
    fake.queue_write(Characteristic::BootSign, Err(TransportError::WriteUnknown));
    for state in vector["given"]["recoveryReads"].as_array().unwrap() {
        fake.queue_read(
            Characteristic::SysState,
            ReadResult::Value(state.as_u64().unwrap() as u16),
        );
    }
    let manager = fake.manager();
    let outcome = manager.stop("op-stop", &NoopJournal).await.unwrap();
    assert!(outcome.observation.device_state == bochoy_gateway::device::ObservedDeviceState::Idle);
    assert_eq!(
        fake.writes(),
        vec![(Characteristic::BootSign, BootCommand::Stop.value())]
    );
    assert_eq!(vector["expected"]["boot4Retries"], 0);
    assert!(vector["expected"]["knownIdle"].as_bool().unwrap());
    assert_eq!(fake.disconnects(), 1);
}

#[tokio::test]
async fn stop_notification_disconnect_uses_read_only_recovery_without_boot4_replay() {
    let fake = FakeTransport::new();
    fake.queue_read(Characteristic::SysState, ReadResult::Value(1));
    fake.queue_read(Characteristic::SysState, ReadResult::Value(0));
    fake.state
        .lock()
        .unwrap()
        .notification_errors
        .push_back(TransportError::Disconnected);
    let outcome = fake
        .manager()
        .stop("op-stop-disconnected", &NoopJournal)
        .await
        .unwrap();
    assert_eq!(
        outcome.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(fake.writes(), vec![(Characteristic::BootSign, 4)]);
    assert_eq!(fake.state.lock().unwrap().connects, 2);
}

#[tokio::test(start_paused = true)]
async fn shared_stop_state_admission_never_uses_stale_or_unknown_state() {
    let vector = vector("stop-state-admission");
    for (given, expected) in vector["given"]["cases"]
        .as_array()
        .unwrap()
        .iter()
        .zip(vector["expected"]["cases"].as_array().unwrap())
    {
        assert_eq!(given["name"], expected["name"]);
        let fake = FakeTransport::new();
        if let Some(raw) = given.get("freshRead") {
            fake.queue_read(
                Characteristic::SysState,
                ReadResult::Value(raw.as_u64().unwrap() as u16),
            );
        }
        if let Some(bytes) = given.get("bytes") {
            fake.queue_read(
                Characteristic::SysState,
                ReadResult::Bytes(
                    bytes
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|byte| byte.as_u64().unwrap() as u8)
                        .collect(),
                ),
            );
        }
        if given.get("error").is_some() || given.get("cached").is_some() {
            fake.queue_read(
                Characteristic::SysState,
                ReadResult::Error(TransportError::Other),
            );
        }
        fake.set_auto_notifications(&serde_json::json!([0]));
        let outcome = fake.manager().stop("op-stop", &NoopJournal).await;
        let expected_writes = expected["writes"].as_array().unwrap();
        if expected_writes.is_empty() {
            assert!(fake.writes().is_empty(), "{}", given["name"]);
            if let Some(code) = expected.get("code") {
                assert_eq!(outcome.unwrap_err().code(), code.as_str().unwrap());
            } else {
                assert!(outcome.unwrap().already_idle);
            }
        } else {
            assert_eq!(expected_writes, &vec![serde_json::json!("BOOT4")]);
            assert_eq!(
                fake.writes(),
                vec![(Characteristic::BootSign, BootCommand::Stop.value())]
            );
            assert!(outcome.is_ok());
        }
    }
}

#[tokio::test]
async fn active_start_preflight_publishes_current_unknown_origin() {
    let fake = FakeTransport::new();
    fake.set_values(1, 830, 1200, 100);
    let manager = fake.manager();
    let error = manager
        .smart_start(
            "op-active-start",
            &Parameters::new(830, 1200, 100).unwrap(),
            &NoopJournal,
            fake.idle_stop(),
        )
        .await
        .unwrap_err();
    assert_eq!(error.code(), "device_busy");
    assert!(fake.writes().is_empty());
    let observation = manager.observation().await;
    assert_eq!(
        observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Active
    );
    assert_eq!(
        observation.activity_origin,
        bochoy_gateway::device::ActivityOrigin::UnknownOrigin
    );
    assert_eq!(observation.current_grind_setting, Some(830));
}

#[tokio::test]
async fn active_preflight_publishes_current_unknown_origin_before_rejecting_writes() {
    let fake = FakeTransport::new();
    fake.set_values(1, 830, 1200, 100);
    let manager = fake.manager();
    let error = load(&manager, &Parameters::new(831, 1200, 100).unwrap())
        .await
        .unwrap_err();
    assert_eq!(error, "device_busy");
    assert!(fake.writes().is_empty());
    let observation = manager.observation().await;
    assert_eq!(
        observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Active
    );
    assert_eq!(
        observation.activity_origin,
        bochoy_gateway::device::ActivityOrigin::UnknownOrigin
    );
    assert_eq!(
        observation.basis,
        bochoy_gateway::device::ObservationBasis::LastKnown
    );
    assert_eq!(observation.current_grind_setting, Some(830));
    assert_eq!(observation.motor_setting, Some(1200));
    assert_eq!(observation.feed_setting, Some(100));
    assert_eq!(observation.connection_generation, None);
}

#[tokio::test(start_paused = true)]
async fn shared_release_unconfirmed_fences_next_operation() {
    let vector = vector("release-unconfirmed-fences-next-operation");
    let fake = FakeTransport::new();
    let fresh = &vector["given"]["firstOperation"]["freshSnapshot"];
    fake.set_values(
        fresh["sys"].as_u64().unwrap() as u16,
        fresh["servo"].as_u64().unwrap() as u16,
        fresh["motor"].as_u64().unwrap() as u16,
        fresh["feed"].as_u64().unwrap() as u16,
    );
    fake.state
        .lock()
        .unwrap()
        .disconnect_errors
        .push_back(TransportError::Other);
    let manager = fake.manager();
    let expected = parameters(&vector["given"]["firstOperation"]["expectedParameters"]);
    let first = manager
        .recheck(Some(&expected), fake.idle_stop())
        .await
        .unwrap_err();
    assert_eq!(
        first.code(),
        vector["expected"]["firstCode"].as_str().unwrap()
    );
    assert_eq!(
        manager.physical_connection().await.state,
        bochoy_gateway::device::PhysicalState::ReleaseUnconfirmed
    );
    assert_eq!(
        manager.observation().await.device_state,
        bochoy_gateway::device::ObservedDeviceState::Unknown
    );
    assert_eq!(
        vector["expected"]["observationAfterReleaseFailure"],
        "unknown"
    );
    let generation = manager.physical_connection().await.generation;
    let connects_after_failure = fake.state.lock().unwrap().connects;
    let reads_after_first = fake.read_log().len();

    let target = parameters(&vector["given"]["secondOperation"]["target"]);
    let blocked = load(&manager, &target).await.unwrap_err();
    assert_eq!(blocked, vector["expected"]["secondCode"].as_str().unwrap());
    assert_eq!(fake.state.lock().unwrap().connects, connects_after_failure);
    assert_eq!(vector["expected"]["connectAttemptsAfterReleaseFailure"], 0);
    assert_eq!(fake.read_log().len(), reads_after_first);
    assert!(fake.writes().is_empty());
    assert_eq!(
        vector["expected"]["writesAfterReleaseFailure"],
        serde_json::json!([])
    );
    assert_eq!(manager.physical_connection().await.generation, generation);
    assert!(!vector["expected"]["newGenerationBeforeReleaseResolved"]
        .as_bool()
        .unwrap());

    // The blocked second call safely retried and confirmed release; a later explicit
    // operation may establish a new generation and perform the normal four writes.
    let recovered = load(&manager, &Parameters::new(832, 1200, 100).unwrap())
        .await
        .unwrap();
    assert!(!recovered.already_in_place);
    assert_eq!(
        fake.state.lock().unwrap().connects,
        connects_after_failure + 1
    );
}

#[tokio::test]
async fn failed_reconnect_invalidates_last_known_observation() {
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    let manager = fake.manager();
    let target = Parameters::new(830, 1200, 100).unwrap();
    let first = load(&manager, &target).await.unwrap();
    assert!(first.already_in_place);
    assert_eq!(
        manager.observation().await.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );

    fake.state
        .lock()
        .unwrap()
        .connect_errors
        .push_back(TransportError::Other);
    let error = load(&manager, &target).await.unwrap_err();
    assert_eq!(error, "device_unreachable");
    let observation = manager.observation().await;
    assert_eq!(observation, bochoy_gateway::device::Observation::none());
}

#[tokio::test(start_paused = true)]
async fn shared_old_generation_matching_read_cannot_create_ready_or_publish() {
    let vector = vector("old-generation-cannot-ready");
    let fake = FakeTransport::new();
    fake.set_values(0, 830, 1200, 100);
    {
        let mut state = fake.state.lock().unwrap();
        state.initial_generation = Some(vector["given"]["readGeneration"].as_u64().unwrap());
        state.generation_after_read = Some(
            vector["given"]["generationBeforeReadReturns"]
                .as_u64()
                .unwrap(),
        );
    }
    assert!(vector["given"]["lateMatchingRead"].as_bool().unwrap());
    let manager = fake.manager();
    let before = manager.observation().await;
    let error = load(&manager, &Parameters::new(830, 1200, 100).unwrap())
        .await
        .unwrap_err();
    assert_eq!(error, vector["expected"]["code"]);
    assert!(!vector["expected"]["ready"].as_bool().unwrap());
    assert!(!vector["expected"]["publishFromOldGeneration"]
        .as_bool()
        .unwrap());
    assert_eq!(manager.observation().await, before);
    assert_eq!(
        manager.physical_connection().await.generation,
        vector["given"]["generationBeforeReadReturns"]
            .as_u64()
            .unwrap()
    );
}
