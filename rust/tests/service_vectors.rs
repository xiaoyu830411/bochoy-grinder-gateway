use async_trait::async_trait;
use bochoy_gateway::device::{
    Binding, BleConnection, BleTransport, DiscoveredDevice, Notification, TransportError,
    WriteJournal,
};
use bochoy_gateway::models::{CreateOperation, OperationState, Ready};
use bochoy_gateway::protocol::{BootCommand, Characteristic, Parameters};
use bochoy_gateway::service::Gateway;
use bochoy_gateway::store::Repository;
use serde_json::Value;
use std::{
    collections::HashMap,
    fs,
    path::PathBuf,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::sync::broadcast;

fn vector(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/vectors/http")
        .join(format!("{name}.json"));
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

fn request(value: &Value) -> CreateOperation {
    serde_json::from_value(value.clone()).unwrap()
}

#[derive(Default)]
struct FakeState {
    values: HashMap<Characteristic, u16>,
    writes: Vec<(Characteristic, u16)>,
    reads: usize,
    connections: usize,
    discovered: Vec<DiscoveredDevice>,
    suppress_start_notifications: bool,
    start_remains_idle: bool,
}

#[derive(Clone)]
struct FakeTransport {
    state: Arc<Mutex<FakeState>>,
    notifications: broadcast::Sender<Notification>,
}

impl FakeTransport {
    fn new() -> Self {
        let (notifications, _) = broadcast::channel(16);
        Self {
            state: Arc::new(Mutex::new(FakeState::default())),
            notifications,
        }
    }

    fn values(&self, sys: u16, servo: u16, motor: u16, feed: u16) {
        let mut state = self.state.lock().unwrap();
        state.values.insert(Characteristic::SysState, sys);
        state.values.insert(Characteristic::ServoAngle, servo);
        state.values.insert(Characteristic::MtRpm, motor);
        state.values.insert(Characteristic::XdRpm, feed);
    }

    fn writes(&self) -> Vec<(Characteristic, u16)> {
        self.state.lock().unwrap().writes.clone()
    }
}

struct FakeConnection {
    generation: u64,
    state: Arc<Mutex<FakeState>>,
    notifications: broadcast::Receiver<Notification>,
    sender: broadcast::Sender<Notification>,
}

#[async_trait]
impl BleTransport for FakeTransport {
    async fn discover(&self) -> Result<Vec<DiscoveredDevice>, TransportError> {
        Ok(self.state.lock().unwrap().discovered.clone())
    }

    async fn connect(
        &self,
        _platform_device_id: &str,
        generation: u64,
    ) -> Result<Box<dyn BleConnection>, TransportError> {
        self.state.lock().unwrap().connections += 1;
        Ok(Box::new(FakeConnection {
            generation,
            state: self.state.clone(),
            notifications: self.notifications.subscribe(),
            sender: self.notifications.clone(),
        }))
    }
}

#[async_trait]
impl BleConnection for FakeConnection {
    fn generation(&self) -> u64 {
        self.generation
    }

    fn is_connected(&self) -> bool {
        true
    }

    async fn read(&self, characteristic: Characteristic) -> Result<Vec<u8>, TransportError> {
        let mut state = self.state.lock().unwrap();
        state.reads += 1;
        Ok(state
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
        self.state
            .lock()
            .unwrap()
            .writes
            .push((characteristic, value));
        if characteristic == Characteristic::BootSign && value == BootCommand::SmartStart.value() {
            let idle = self.state.lock().unwrap().start_remains_idle;
            self.state
                .lock()
                .unwrap()
                .values
                .insert(Characteristic::SysState, if idle { 0 } else { 1 });
        }
        if characteristic == Characteristic::BootSign && value == BootCommand::Stop.value() {
            self.state
                .lock()
                .unwrap()
                .values
                .insert(Characteristic::SysState, 0);
        }
        if characteristic == Characteristic::TfAngle {
            self.state
                .lock()
                .unwrap()
                .values
                .insert(Characteristic::ServoAngle, value);
        }
        let states: &[u16] = if characteristic == Characteristic::BootSign
            && value == BootCommand::SmartStart.value()
            && self.state.lock().unwrap().start_remains_idle
        {
            &[0]
        } else if characteristic == Characteristic::BootSign
            && value == BootCommand::SmartStart.value()
        {
            if self.state.lock().unwrap().suppress_start_notifications {
                &[]
            } else {
                &[1, 0]
            }
        } else if characteristic == Characteristic::BootSign {
            &[0]
        } else {
            &[]
        };
        for state in states {
            self.sender
                .send(Notification {
                    generation: self.generation,
                    characteristic: Characteristic::SysState,
                    bytes: state.to_be_bytes().to_vec(),
                })
                .ok();
        }
        Ok(())
    }

    async fn next_notification(&mut self) -> Result<Notification, TransportError> {
        self.notifications
            .recv()
            .await
            .map_err(|_| TransportError::Disconnected)
    }

    async fn disconnect(&mut self) -> Result<(), TransportError> {
        Ok(())
    }
}

fn gateway(repository: Arc<Repository>, fake: &FakeTransport) -> Gateway {
    Gateway::new(repository, Arc::new(fake.clone())).unwrap()
}

fn bound_gateway(fake: &FakeTransport) -> Gateway {
    let repository = Arc::new(Repository::open(":memory:").unwrap());
    repository
        .save_binding(&Binding {
            display_name: "Fake".into(),
            platform_device_id: "fake-device".into(),
            adapter_id: None,
        })
        .unwrap();
    gateway(repository, fake)
}

async fn wait_terminal(gateway: &Gateway, operation_id: &str) {
    tokio::time::timeout(Duration::from_secs(1), async {
        loop {
            let operation = gateway.operation(operation_id).unwrap().unwrap();
            if operation.state.is_terminal() {
                return;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
}

#[tokio::test]
async fn shared_load_is_durable_and_accepted_before_ble_execution() {
    let vector = vector("load-accepted");
    let fake = FakeTransport::new();
    let gateway = gateway(Arc::new(Repository::open(":memory:").unwrap()), &fake);
    let (operation, created) = gateway
        .submit(request(&vector["request"]["body"]))
        .await
        .unwrap();
    assert!(created);
    assert_eq!(vector["expected"]["status"], 202);
    assert_eq!(operation.state, OperationState::Queued);
    assert_eq!(vector["expected"]["state"], "queued");
    assert!(!vector["expected"]["mechanicallyComplete"]
        .as_bool()
        .unwrap());
    assert_eq!(vector["expected"]["bleInteractionsBeforeResponse"], 0);
    assert_eq!(fake.state.lock().unwrap().connections, 0);
    assert!(vector["expected"]["persistedBeforeResponse"]
        .as_bool()
        .unwrap());
    assert_eq!(
        gateway
            .repository()
            .operation(&operation.operation_id)
            .unwrap()
            .unwrap()
            .operation_id,
        operation.operation_id
    );
}

#[tokio::test(start_paused = true)]
async fn shared_request_identity_never_replays_boot3() {
    let vector = vector("same-request-id");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    let gateway = bound_gateway(&fake);
    gateway
        .repository()
        .save_ready(&Ready {
            parameters_revision: "revision-1".into(),
            parameters: Parameters::new(830, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let body = request(&vector["request"]["body"]);
    let (first, first_created) = gateway.submit(body.clone()).await.unwrap();
    let (second, second_created) = gateway.submit(body.clone()).await.unwrap();
    assert!(first_created);
    assert!(!second_created);
    assert_eq!(
        vector["expected"]["statuses"],
        serde_json::json!([202, 200])
    );
    assert_eq!(first.operation_id, second.operation_id);
    assert_eq!(gateway.repository().operation_count().unwrap(), 1);
    gateway.start();
    wait_terminal(&gateway, &first.operation_id).await;
    let (after_completion, created) = gateway.submit(body).await.unwrap();
    assert!(!created);
    assert_eq!(after_completion.operation_id, first.operation_id);
    assert_eq!(
        fake.writes()
            .iter()
            .filter(|write| **write == (Characteristic::BootSign, 3))
            .count(),
        vector["expected"]["boot3Writes"].as_u64().unwrap() as usize
    );
    assert!(!vector["expected"]["automaticReplay"].as_bool().unwrap());
}

#[tokio::test]
async fn superseded_queued_load_cannot_be_claimed_for_execution() {
    let repository = Repository::open(":memory:").unwrap();
    let load = |id: &str, grind| CreateOperation {
        client_id: "client".into(),
        client_request_id: id.into(),
        kind: bochoy_gateway::models::OperationKind::LoadParameters,
        parameters: Some(Parameters::new(grind, 1200, 100).unwrap()),
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    };
    let (old, _) = repository.accept(&load("old-load", 830)).unwrap();
    let (new, _) = repository.accept(&load("replacement-load", 831)).unwrap();
    assert_eq!(
        repository
            .operation(&old.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Superseded
    );
    assert!(repository
        .claim_queued(&old.operation_id)
        .unwrap()
        .is_none());
    let claimed = repository.claim_queued(&new.operation_id).unwrap().unwrap();
    assert_eq!(claimed.state, OperationState::Running);
    assert!(claimed.started_at.is_some());
    assert!(repository
        .claim_queued(&new.operation_id)
        .unwrap()
        .is_none());
    assert_eq!(
        repository
            .operation(&new.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Running
    );
}

#[tokio::test]
async fn accept_copies_parameters_only_from_the_requested_ready_revision() {
    let repository = Repository::open(":memory:").unwrap();
    repository
        .save_ready(&Ready {
            parameters_revision: "revision-b".into(),
            parameters: Parameters::new(831, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let error = repository
        .accept(&CreateOperation {
            client_id: "client".into(),
            client_request_id: "start-with-stale-revision".into(),
            kind: bochoy_gateway::models::OperationKind::SmartStart,
            parameters: None,
            parameters_revision: Some("revision-a".into()),
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        })
        .unwrap_err();
    assert_eq!(error.code, "stale_parameters");
    assert_eq!(repository.operation_count().unwrap(), 0);
}

#[tokio::test(start_paused = true)]
async fn shared_ready_change_does_not_invalidate_same_request_identity() {
    let vector = vector("same-request-id-after-ready-change");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    let gateway = bound_gateway(&fake);
    let parameters = Parameters::new(830, 1200, 100).unwrap();
    gateway
        .repository()
        .save_ready(&Ready {
            parameters_revision: vector["given"]["readyBeforeFirstRequest"]
                .as_str()
                .unwrap()
                .into(),
            parameters,
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let body = request(&vector["request"]["body"]);
    let (first, created) = gateway.submit(body.clone()).await.unwrap();
    assert!(created);
    gateway.start();
    wait_terminal(&gateway, &first.operation_id).await;
    assert_eq!(
        gateway
            .operation(&first.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );

    gateway
        .repository()
        .save_ready(&Ready {
            parameters_revision: vector["given"]["readyBeforeRetry"].as_str().unwrap().into(),
            parameters: Parameters::new(831, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let (retry, created) = gateway.submit(body).await.unwrap();
    assert!(!created);
    assert!(vector["given"]["originalOperationTerminalBeforeRetry"]
        .as_bool()
        .unwrap());
    assert!(vector["request"]["repeatWithSameIdentity"]
        .as_bool()
        .unwrap());
    assert_eq!(
        vector["expected"]["statuses"],
        serde_json::json!([202, 200])
    );
    assert_eq!(retry.operation_id, first.operation_id);
    assert_eq!(gateway.repository().operation_count().unwrap(), 1);
    assert_eq!(
        fake.writes()
            .iter()
            .filter(|write| **write == (Characteristic::BootSign, 3))
            .count(),
        vector["expected"]["boot3Writes"].as_u64().unwrap() as usize
    );
    assert!(!vector["expected"]["automaticReplay"].as_bool().unwrap());
}

#[tokio::test]
async fn shared_same_key_with_different_payload_is_a_conflict() {
    let vector = vector("request-id-conflict");
    let gateway = bound_gateway(&FakeTransport::new());
    gateway
        .submit(request(&vector["request"]["previousBody"]))
        .await
        .unwrap();
    let error = gateway
        .submit(request(&vector["request"]["body"]))
        .await
        .unwrap_err();
    assert_eq!(vector["expected"]["status"], 409);
    assert_eq!(error.code, vector["expected"]["code"].as_str().unwrap());
    assert_eq!(gateway.repository().operation_count().unwrap(), 1);
}

#[tokio::test]
async fn shared_pending_load_is_superseded_without_writes() {
    let vector = vector("pending-superseded");
    let fake = FakeTransport::new();
    let gateway = bound_gateway(&fake);
    let (old, _) = gateway
        .submit(request(&vector["request"]["existingPending"]))
        .await
        .unwrap();
    let (new, created) = gateway
        .submit(request(&vector["request"]["body"]))
        .await
        .unwrap();
    assert!(created);
    assert_eq!(vector["expected"]["status"], 202);
    assert_eq!(
        gateway.operation(&old.operation_id).unwrap().unwrap().state,
        OperationState::Superseded
    );
    assert_eq!(vector["expected"]["oldState"], "superseded");
    assert_eq!(new.state, OperationState::Queued);
    assert_eq!(vector["expected"]["oldBleWrites"], 0);
    assert!(fake.writes().is_empty());
}

#[tokio::test]
async fn shared_cross_client_load_does_not_replace_active_work() {
    let vector = vector("cross-client-conflict");
    let gateway = bound_gateway(&FakeTransport::new());
    let mut active = request(&vector["request"]["body"]);
    active.client_id = vector["request"]["activeClientId"].as_str().unwrap().into();
    active.client_request_id = "active-request".into();
    let (active, _) = gateway.submit(active).await.unwrap();
    let error = gateway
        .submit(request(&vector["request"]["body"]))
        .await
        .unwrap_err();
    assert_eq!(vector["expected"]["status"], 409);
    assert_eq!(error.code, "operation_conflict");
    assert_eq!(
        gateway
            .operation(&active.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Queued
    );
}

#[tokio::test(start_paused = true)]
async fn shared_stop_requests_coalesce_across_clients_and_write_once() {
    let vector = vector("stop-coalesced");
    let fake = FakeTransport::new();
    fake.values(
        vector["request"]["freshSysState"].as_u64().unwrap() as u16,
        830,
        1200,
        100,
    );
    let gateway = bound_gateway(&fake);
    let body = request(&vector["request"]["body"]);
    let (first, first_created) = gateway.submit(body).await.unwrap();
    let mut from_other = request(&vector["request"]["body"]);
    from_other.client_id = vector["request"]["repeatFromClients"][1]
        .as_str()
        .unwrap()
        .into();
    from_other.client_request_id = "stop-from-other".into();
    let (second, second_created) = gateway.submit(from_other).await.unwrap();
    assert!(first_created);
    assert!(!second_created);
    assert_eq!(first.operation_id, second.operation_id);
    assert_eq!(
        vector["expected"]["statuses"],
        serde_json::json!([202, 200])
    );
    gateway.start();
    wait_terminal(&gateway, &first.operation_id).await;
    assert_eq!(
        fake.writes()
            .iter()
            .filter(|write| **write == (Characteristic::BootSign, 4))
            .count(),
        vector["expected"]["boot4Writes"].as_u64().unwrap() as usize
    );
    assert!(!vector["expected"]["automaticReplay"].as_bool().unwrap());
}

#[tokio::test(start_paused = true)]
async fn shared_completed_stop_retry_is_inert_for_following_recheck() {
    let vector = vector("completed-stop-retry-is-inert");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    let gateway = bound_gateway(&fake);
    let body = request(&vector["request"]["body"]);
    let (first, created) = gateway.submit(body.clone()).await.unwrap();
    assert!(created);
    gateway.start();
    wait_terminal(&gateway, &first.operation_id).await;
    assert_eq!(
        gateway
            .operation(&first.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );

    let (retry, created) = gateway.submit(body).await.unwrap();
    assert!(!created);
    assert_eq!(retry.operation_id, first.operation_id);
    assert_eq!(
        vector["expected"]["statuses"],
        serde_json::json!([202, 200])
    );
    assert_eq!(gateway.repository().operation_count().unwrap(), 1);

    let following = CreateOperation {
        client_id: "decaid-a".into(),
        client_request_id: "recheck-after-completed-stop-retry".into(),
        kind: bochoy_gateway::models::OperationKind::Recheck,
        parameters: None,
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    };
    assert_eq!(vector["given"]["thenSubmitKind"], "recheck");
    let (recheck, created) = gateway.submit(following).await.unwrap();
    assert!(
        created,
        "{}",
        vector["expected"]["followingOperationAccepted"]
    );
    wait_terminal(&gateway, &recheck.operation_id).await;
    assert_eq!(
        gateway
            .operation(&recheck.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );
    assert_eq!(
        fake.writes()
            .iter()
            .filter(|write| **write == (Characteristic::BootSign, 4))
            .count(),
        vector["expected"]["boot4Writes"].as_u64().unwrap() as usize
    );
    assert!(!vector["expected"]["automaticReplay"].as_bool().unwrap());
}

#[tokio::test]
async fn shared_restart_cancels_queued_work_without_new_writes() {
    let vector = vector("restart-not-executed");
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("gateway.sqlite");
    let fake = FakeTransport::new();
    let operation_id = {
        let repository = Arc::new(Repository::open(&path).unwrap());
        repository
            .save_binding(&Binding {
                display_name: "Fake".into(),
                platform_device_id: "fake-device".into(),
                adapter_id: None,
            })
            .unwrap();
        let gateway = gateway(repository, &fake);
        let (operation, _) = gateway
            .submit(CreateOperation {
                client_id: "client".into(),
                client_request_id: "queued-before-restart".into(),
                kind: bochoy_gateway::models::OperationKind::LoadParameters,
                parameters: Some(Parameters::new(830, 1200, 100).unwrap()),
                parameters_revision: None,
                discovery_operation_id: None,
                candidate_id: None,
                expected_parameters: None,
            })
            .await
            .unwrap();
        operation.operation_id
    };
    let repository = Arc::new(Repository::open(&path).unwrap());
    let gateway = gateway(repository, &fake);
    let operation = gateway.operation(&operation_id).unwrap().unwrap();
    assert!(vector["given"]["restart"].as_bool().unwrap());
    assert!(!vector["given"]["writeIntentRegistered"].as_bool().unwrap());
    assert_eq!(
        vector["request"]["path"],
        "/v1/operations/queued-before-restart"
    );
    assert_eq!(vector["expected"]["status"], 200);
    assert_eq!(operation.state, OperationState::Cancelled);
    assert_eq!(
        operation.error.unwrap().code,
        vector["expected"]["code"].as_str().unwrap()
    );
    assert_eq!(vector["expected"]["newBleWrites"], 0);
    assert!(fake.writes().is_empty());
}

#[tokio::test(start_paused = true)]
async fn discover_bind_and_load_form_one_persistent_single_device_flow() {
    let fake = FakeTransport::new();
    fake.state.lock().unwrap().discovered = vec![
        DiscoveredDevice {
            platform_device_id: "fake-device".into(),
            adapter_id: None,
            display_name: Some("CRYSTAL A".into()),
        },
        DiscoveredDevice {
            platform_device_id: "other-device".into(),
            adapter_id: None,
            display_name: Some("CRYSTAL B".into()),
        },
    ];
    let gateway = gateway(Arc::new(Repository::open(":memory:").unwrap()), &fake);
    let base = |kind, id: &str| CreateOperation {
        client_id: "client".into(),
        client_request_id: id.into(),
        kind,
        parameters: None,
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    };
    let (discover, _) = gateway
        .submit(base(
            bochoy_gateway::models::OperationKind::Discover,
            "discover-1",
        ))
        .await
        .unwrap();
    gateway.start();
    wait_terminal(&gateway, &discover.operation_id).await;
    let discover = gateway.operation(&discover.operation_id).unwrap().unwrap();
    assert_eq!(discover.state, OperationState::Succeeded);
    let candidates = discover.result.unwrap()["candidates"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(candidates.len(), 2);
    assert_eq!(candidates[0]["displayName"], "CRYSTAL A");
    assert!(candidates[0].get("platformDeviceId").is_none());
    let mut bind_request = base(bochoy_gateway::models::OperationKind::Bind, "bind-1");
    bind_request.discovery_operation_id = Some(discover.operation_id.clone());
    bind_request.candidate_id = Some(candidates[0]["candidateId"].as_str().unwrap().into());
    let (bind, _) = gateway.submit(bind_request).await.unwrap();
    wait_terminal(&gateway, &bind.operation_id).await;
    assert_eq!(
        gateway
            .operation(&bind.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );
    assert_eq!(
        gateway
            .repository()
            .binding()
            .unwrap()
            .unwrap()
            .platform_device_id,
        "fake-device"
    );
    assert!(fake.writes().is_empty());

    fake.values(0, 830, 1200, 100);
    let mut load_request = base(
        bochoy_gateway::models::OperationKind::LoadParameters,
        "load-ready",
    );
    load_request.parameters = Some(Parameters::new(830, 1200, 100).unwrap());
    let (load, _) = gateway.submit(load_request).await.unwrap();
    wait_terminal(&gateway, &load.operation_id).await;
    let load = gateway.operation(&load.operation_id).unwrap().unwrap();
    assert_eq!(load.state, OperationState::Succeeded);
    let revision = load.parameters_revision.unwrap();
    assert_eq!(
        gateway
            .repository()
            .ready()
            .unwrap()
            .unwrap()
            .parameters_revision,
        revision
    );
    assert_eq!(load.result.unwrap()["alreadyInPlace"], true);
}

#[tokio::test(start_paused = true)]
async fn recheck_is_read_only_and_only_matching_idle_observation_becomes_ready() {
    let fake = FakeTransport::new();
    fake.values(0, 700, 1200, 100);
    let gateway = bound_gateway(&fake);
    gateway.start();
    let request = |id: &str| CreateOperation {
        client_id: "client".into(),
        client_request_id: id.into(),
        kind: bochoy_gateway::models::OperationKind::Recheck,
        parameters: None,
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: Some(Parameters::new(830, 1200, 100).unwrap()),
    };
    let (mismatch, _) = gateway.submit(request("recheck-mismatch")).await.unwrap();
    wait_terminal(&gateway, &mismatch.operation_id).await;
    let mismatch = gateway.operation(&mismatch.operation_id).unwrap().unwrap();
    assert_eq!(mismatch.state, OperationState::Succeeded);
    assert_eq!(mismatch.result.unwrap()["ready"], false);
    assert!(gateway.repository().ready().unwrap().is_none());
    fake.values(0, 831, 1200, 100);
    let (matching, _) = gateway.submit(request("recheck-match")).await.unwrap();
    wait_terminal(&gateway, &matching.operation_id).await;
    let matching = gateway.operation(&matching.operation_id).unwrap().unwrap();
    assert_eq!(matching.result.clone().unwrap()["ready"], true);
    assert_eq!(
        matching.result.unwrap()["observation"]["currentGrindSetting"],
        831
    );
    assert!(gateway.repository().ready().unwrap().is_some());
    assert!(fake.writes().is_empty());
}

#[tokio::test(start_paused = true)]
async fn shared_newer_success_clears_status_last_error_without_ble_status_poll() {
    let vector = vector("status-error-recovery");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    fake.state.lock().unwrap().start_remains_idle = true;
    let gateway = bound_gateway(&fake);
    gateway
        .repository()
        .save_ready(&Ready {
            parameters_revision: "revision-before-failed-start".into(),
            parameters: Parameters::new(830, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let (failed, _) = gateway
        .submit(CreateOperation {
            client_id: "decaid-a".into(),
            client_request_id: "failed-start-before-recovery".into(),
            kind: bochoy_gateway::models::OperationKind::SmartStart,
            parameters: None,
            parameters_revision: Some("revision-before-failed-start".into()),
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        })
        .await
        .unwrap();
    gateway.start();
    wait_terminal(&gateway, &failed.operation_id).await;
    let failed = gateway.operation(&failed.operation_id).unwrap().unwrap();
    assert_eq!(failed.state, OperationState::Failed);
    assert_eq!(
        failed.error.unwrap().code,
        vector["given"]["terminalOutcomesOldestFirst"][0]["errorCode"]
            .as_str()
            .unwrap()
    );

    fake.state.lock().unwrap().start_remains_idle = false;
    let (recheck, _) = gateway
        .submit(CreateOperation {
            client_id: "decaid-a".into(),
            client_request_id: "successful-recheck-recovery".into(),
            kind: bochoy_gateway::models::OperationKind::Recheck,
            parameters: None,
            parameters_revision: None,
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: Some(Parameters::new(830, 1200, 100).unwrap()),
        })
        .await
        .unwrap();
    wait_terminal(&gateway, &recheck.operation_id).await;
    assert_eq!(
        gateway
            .operation(&recheck.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );
    assert_eq!(
        vector["given"]["terminalOutcomesOldestFirst"][1]["kind"],
        "recheck"
    );

    let interactions_before = {
        let state = fake.state.lock().unwrap();
        (state.connections, state.reads, state.writes.len())
    };
    let status = gateway.status().await.unwrap();
    let interactions_after = {
        let state = fake.state.lock().unwrap();
        (state.connections, state.reads, state.writes.len())
    };
    assert_eq!(vector["expected"]["status"], 200);
    assert_eq!(
        status.last_error, None,
        "a newer successful terminal operation clears lastError"
    );
    assert_eq!(interactions_after, interactions_before);
    assert_eq!(vector["expected"]["bleInteractionsForStatus"], 0);
}

#[tokio::test]
async fn stop_preempts_a_grinding_start_and_invalidates_ready() {
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    fake.state.lock().unwrap().suppress_start_notifications = true;
    let gateway = bound_gateway(&fake);
    gateway
        .repository()
        .save_ready(&Ready {
            parameters_revision: "revision-1".into(),
            parameters: Parameters::new(830, 1200, 100).unwrap(),
            verified_at: chrono::Utc::now().to_rfc3339(),
        })
        .unwrap();
    let (start, _) = gateway
        .submit(CreateOperation {
            client_id: "client-a".into(),
            client_request_id: "start-active".into(),
            kind: bochoy_gateway::models::OperationKind::SmartStart,
            parameters: None,
            parameters_revision: Some("revision-1".into()),
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        })
        .await
        .unwrap();
    gateway.start();
    tokio::time::timeout(Duration::from_secs(1), async {
        while fake.writes().is_empty() {
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let (stop, _) = gateway
        .submit(CreateOperation {
            client_id: "client-b".into(),
            client_request_id: "stop-active".into(),
            kind: bochoy_gateway::models::OperationKind::Stop,
            parameters: None,
            parameters_revision: None,
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        })
        .await
        .unwrap();
    wait_terminal(&gateway, &stop.operation_id).await;
    wait_terminal(&gateway, &start.operation_id).await;
    let start = gateway.operation(&start.operation_id).unwrap().unwrap();
    assert_eq!(start.state, OperationState::Cancelled);
    assert_eq!(start.error.unwrap().code, "cancelled_by_stop");
    assert_eq!(
        gateway
            .operation(&stop.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Succeeded
    );
    assert!(gateway.repository().ready().unwrap().is_none());
    assert_eq!(
        fake.writes(),
        vec![(Characteristic::BootSign, 3), (Characteristic::BootSign, 4)]
    );
}

#[tokio::test(start_paused = true)]
async fn restart_with_confirmed_grind_and_real_idle_restores_observation_without_replay() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("gateway.sqlite");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    let operation_id = {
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
        let gateway = gateway(repository.clone(), &fake);
        let (operation, _) = gateway
            .submit(CreateOperation {
                client_id: "client".into(),
                client_request_id: "confirmed-grind-before-restart".into(),
                kind: bochoy_gateway::models::OperationKind::SmartStart,
                parameters: None,
                parameters_revision: Some("revision-1".into()),
                discovery_operation_id: None,
                candidate_id: None,
                expected_parameters: None,
            })
            .await
            .unwrap();
        repository
            .register_write(&operation.operation_id, Characteristic::BootSign, 3)
            .unwrap();
        repository
            .register_grind_confirmation(&operation.operation_id)
            .unwrap();
        operation.operation_id
    };
    let gateway = gateway(Arc::new(Repository::open(&path).unwrap()), &fake);
    gateway.start();
    wait_terminal(&gateway, &operation_id).await;
    let operation = gateway.operation(&operation_id).unwrap().unwrap();
    assert_eq!(operation.state, OperationState::Succeeded);
    assert_eq!(operation.result.unwrap()["grindingObserved"], true);
    let status = gateway.status().await.unwrap();
    assert_eq!(
        status.observation.device_state,
        bochoy_gateway::device::ObservedDeviceState::Idle
    );
    assert_eq!(
        status.observation.basis,
        bochoy_gateway::device::ObservationBasis::LastKnown
    );
    assert_eq!(status.last_error, None);
    assert!(fake.writes().is_empty());
}

#[tokio::test(start_paused = true)]
async fn restart_with_registered_start_intent_recovers_read_only_without_replay() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("gateway.sqlite");
    let fake = FakeTransport::new();
    fake.values(0, 830, 1200, 100);
    let operation_id = {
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
        let gateway = gateway(repository.clone(), &fake);
        let (operation, _) = gateway
            .submit(CreateOperation {
                client_id: "client".into(),
                client_request_id: "unknown-before-restart".into(),
                kind: bochoy_gateway::models::OperationKind::SmartStart,
                parameters: None,
                parameters_revision: Some("revision-1".into()),
                discovery_operation_id: None,
                candidate_id: None,
                expected_parameters: None,
            })
            .await
            .unwrap();
        repository
            .register_write(&operation.operation_id, Characteristic::BootSign, 3)
            .unwrap();
        operation.operation_id
    };
    let gateway = gateway(Arc::new(Repository::open(&path).unwrap()), &fake);
    gateway.start();
    wait_terminal(&gateway, &operation_id).await;
    let operation = gateway.operation(&operation_id).unwrap().unwrap();
    assert_eq!(operation.state, OperationState::Failed);
    assert_eq!(operation.error.unwrap().code, "start_unconfirmed");
    assert!(fake.writes().is_empty());
}
