use crate::{
    device::{BleTransport, DeviceError, DeviceManager, PhysicalState},
    diagnostics::{
        DiagnosticCategory, DiagnosticEvent, DiagnosticLevel, DiagnosticRecorder, DiagnosticSink,
        DiagnosticStore, SystemClock,
    },
    models::{
        BindingState, BindingStatus, CreateOperation, GatewayError, Operation, OperationKind,
        OperationPhase, OperationState, Ready, ServiceInfo, Status,
    },
    store::Repository,
};
use serde_json::json;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use tokio::{
    sync::{mpsc, watch, Mutex},
    task::JoinHandle,
};

pub struct Gateway {
    repository: Arc<Repository>,
    devices: Arc<DeviceManager>,
    sender: mpsc::UnboundedSender<String>,
    receiver: Mutex<Option<mpsc::UnboundedReceiver<String>>>,
    worker: Mutex<Option<JoinHandle<()>>>,
    stop_sender: watch::Sender<bool>,
    accepting: AtomicBool,
    diagnostics: Arc<DiagnosticStore>,
    recorder: Arc<DiagnosticRecorder>,
}

impl Gateway {
    pub fn new(
        repository: Arc<Repository>,
        transport: Arc<dyn BleTransport>,
    ) -> Result<Self, GatewayError> {
        Self::new_with_diagnostics(
            repository,
            transport,
            DiagnosticStore::in_memory(Arc::new(SystemClock)),
        )
    }

    pub fn new_with_diagnostics(
        repository: Arc<Repository>,
        transport: Arc<dyn BleTransport>,
        diagnostics: Arc<DiagnosticStore>,
    ) -> Result<Self, GatewayError> {
        let binding = repository.binding()?;
        let recovered = repository.recover_restart()?;
        let (sender, receiver) = mpsc::unbounded_channel();
        let (stop_sender, _) = watch::channel(false);
        let recorder = Arc::new(DiagnosticRecorder::new(diagnostics.clone()));
        transport.set_diagnostics(recorder.clone());
        let devices = Arc::new(DeviceManager::new(transport, binding));
        devices.set_diagnostics(recorder.clone());
        let gateway = Self {
            repository,
            devices,
            sender,
            receiver: Mutex::new(Some(receiver)),
            worker: Mutex::new(None),
            stop_sender,
            accepting: AtomicBool::new(true),
            diagnostics,
            recorder,
        };
        for operation_id in recovered {
            let _ = gateway.sender.send(operation_id);
        }
        Ok(gateway)
    }

    pub fn repository(&self) -> &Arc<Repository> {
        &self.repository
    }

    pub fn diagnostics(&self) -> &Arc<DiagnosticStore> {
        &self.diagnostics
    }

    pub async fn submit(
        &self,
        request: CreateOperation,
    ) -> Result<(Operation, bool), GatewayError> {
        request.validate()?;
        if !self.accepting.load(Ordering::Acquire) {
            return Err(GatewayError::new(
                "service_unavailable",
                "the gateway is shutting down",
                true,
            ));
        }
        if let Some(operation) = self.repository.accepted_request(&request)? {
            return Ok((operation, false));
        }
        if request.kind == OperationKind::SmartStart {
            let ready = self.repository.ready()?.ok_or_else(|| {
                GatewayError::conflict(
                    "parameters_not_ready",
                    "no verified parameter revision exists",
                )
            })?;
            if ready.parameters_revision != request.parameters_revision.as_deref().unwrap_or("") {
                return Err(GatewayError::conflict(
                    "stale_parameters",
                    "parametersRevision is not the current Ready revision",
                ));
            }
        }
        if request.kind == OperationKind::Bind {
            let discovery_id = request.discovery_operation_id.as_deref().unwrap_or("");
            let candidate_id = request.candidate_id.as_deref().unwrap_or("");
            let discovery = self.repository.operation(discovery_id)?;
            if discovery.map(|operation| operation.state) != Some(OperationState::Succeeded)
                || self
                    .repository
                    .candidate(discovery_id, candidate_id)?
                    .is_none()
            {
                return Err(GatewayError::invalid(
                    "bind requires a candidate from the referenced successful discover operation",
                ));
            }
        }
        let (operation, created) = self.repository.accept(&request)?;
        if request.kind == OperationKind::Stop {
            self.stop_sender.send_replace(true);
        }
        if created {
            self.sender
                .send(operation.operation_id.clone())
                .map_err(|_| {
                    GatewayError::new(
                        "internal_error",
                        "the operation executor is unavailable",
                        true,
                    )
                })?;
        }
        Ok((operation, created))
    }

    pub fn operation(&self, operation_id: &str) -> Result<Option<Operation>, GatewayError> {
        self.repository.operation(operation_id)
    }

    pub async fn status(&self) -> Result<Status, GatewayError> {
        let binding = self.repository.binding()?;
        let physical = self.devices.physical_connection().await;
        Ok(Status {
            contract_version: 1,
            service: ServiceInfo {
                state: if physical.state == PhysicalState::ReleaseUnconfirmed {
                    "degraded"
                } else {
                    "running"
                }
                .into(),
                version: env!("CARGO_PKG_VERSION").into(),
            },
            binding: BindingStatus {
                state: if binding.is_some() {
                    BindingState::Bound
                } else {
                    BindingState::Unbound
                },
                display_name: binding.as_ref().map(|binding| binding.display_name.clone()),
                platform_device_id: binding.map(|binding| binding.platform_device_id),
            },
            physical_connection: physical,
            active_operations: self.repository.active_operations()?,
            ready: self.repository.ready()?,
            observation: self.devices.observation().await,
            last_error: self.repository.last_error()?,
        })
    }

    pub async fn unbind(&self) -> Result<Status, GatewayError> {
        if !self.repository.active_operations()?.is_empty() {
            return Err(GatewayError::conflict(
                "operation_conflict",
                "binding cannot be cleared while an operation is active",
            ));
        }
        self.devices.unbind().await.map_err(|_| {
            GatewayError::conflict(
                "operation_conflict",
                "physical connection ownership has not been released",
            )
        })?;
        self.repository.delete_binding()?;
        self.repository.clear_ready()?;
        self.status().await
    }

    pub fn start(&self) {
        let Ok(mut slot) = self.receiver.try_lock() else {
            return;
        };
        let Some(mut receiver) = slot.take() else {
            return;
        };
        let repository = self.repository.clone();
        let devices = self.devices.clone();
        let recorder = self.recorder.clone();
        let stop_sender = self.stop_sender.clone();
        let stop = stop_sender.subscribe();
        let handle = tokio::spawn(async move {
            while let Some(operation_id) = receiver.recv().await {
                let Some(operation) = repository.operation(&operation_id).ok().flatten() else {
                    continue;
                };
                if operation.state != OperationState::Queued {
                    continue;
                }
                if operation.kind != OperationKind::Stop && *stop.borrow() {
                    if let Some(stop_operation) = active_stop(&repository) {
                        execute(
                            &repository,
                            &devices,
                            &recorder,
                            stop_operation,
                            stop_sender.subscribe(),
                        )
                        .await;
                        let _ = stop_sender.send_replace(false);
                    }
                }
                let Some(operation) = repository.claim_queued(&operation_id).ok().flatten() else {
                    continue;
                };
                let was_stop = operation.kind == OperationKind::Stop;
                execute(
                    &repository,
                    &devices,
                    &recorder,
                    operation,
                    stop_sender.subscribe(),
                )
                .await;
                if was_stop {
                    let _ = stop_sender.send_replace(false);
                }
                if let Some(stop_operation) = active_stop(&repository) {
                    execute(
                        &repository,
                        &devices,
                        &recorder,
                        stop_operation,
                        stop_sender.subscribe(),
                    )
                    .await;
                    let _ = stop_sender.send_replace(false);
                }
            }
        });
        if let Ok(mut worker) = self.worker.try_lock() {
            *worker = Some(handle);
        } else {
            handle.abort();
        }
    }

    pub async fn shutdown(&self) -> Result<(), GatewayError> {
        self.accepting.store(false, Ordering::Release);
        self.receiver.lock().await.take();
        if let Some(worker) = self.worker.lock().await.take() {
            worker.abort();
            let _ = worker.await;
        }
        let released = self.devices.shutdown().await.map_err(|error| {
            GatewayError::new(
                error.code(),
                "physical connection release could not be confirmed",
                true,
            )
        });
        self.recorder.flush();
        released
    }
}

fn active_stop(repository: &Repository) -> Option<Operation> {
    repository
        .active_operations()
        .ok()?
        .into_iter()
        .find(|operation| {
            operation.kind == OperationKind::Stop && operation.state == OperationState::Queued
        })
}

async fn execute(
    repository: &Arc<Repository>,
    devices: &Arc<DeviceManager>,
    recorder: &Arc<DiagnosticRecorder>,
    mut operation: Operation,
    stop: watch::Receiver<bool>,
) {
    let recovering = operation.phase == OperationPhase::Recovering;
    let started = std::time::Instant::now();
    operation.state = OperationState::Running;
    if operation.started_at.is_none() {
        operation.started_at = Some(chrono::Utc::now().to_rfc3339());
    }
    operation.updated_at = chrono::Utc::now().to_rfc3339();
    if !recovering {
        operation.phase = match operation.kind {
            OperationKind::Discover => OperationPhase::Scanning,
            OperationKind::Bind => OperationPhase::Connecting,
            OperationKind::SmartStart => OperationPhase::Starting,
            OperationKind::Stop => OperationPhase::Stopping,
            OperationKind::LoadParameters | OperationKind::Recheck => OperationPhase::Preflight,
        };
    }
    if repository.save_operation(&operation).is_err() {
        return;
    }
    devices.begin_operation(&operation.operation_id);
    recorder.begin_operation(&operation.operation_id);
    let mut event = DiagnosticEvent::new(
        DiagnosticLevel::Info,
        DiagnosticCategory::Operation,
        "operationStarted",
    );
    event.operation_id = Some(operation.operation_id.clone());
    event.details.insert(
        "clientRequestId".into(),
        json!(operation.client_request_id.clone()),
    );
    event.details.insert("kind".into(), json!(operation.kind));
    event.details.insert("phase".into(), json!(operation.phase));
    let _ = recorder.record(event);
    let (_, grind_confirmed) = repository
        .write_status(&operation.operation_id)
        .unwrap_or((false, false));
    let result = match operation.kind {
        OperationKind::Discover => devices.discover().await.and_then(|found| {
            let candidates = repository
                .save_candidates(&operation.operation_id, &found)
                .map_err(|_| DeviceError::Persistence)?;
            Ok(json!({"candidates": candidates}))
        }),
        OperationKind::Bind => {
            let request = repository
                .request_for_operation(&operation.operation_id)
                .ok()
                .flatten();
            let candidate = request.as_ref().and_then(|request| {
                repository
                    .candidate(
                        request.discovery_operation_id.as_deref()?,
                        request.candidate_id.as_deref()?,
                    )
                    .ok()
                    .flatten()
            });
            if let Some(candidate) = candidate {
                let binding = crate::device::Binding {
                    display_name: candidate.display_name.unwrap_or_else(|| "CRYSTAL".into()),
                    platform_device_id: candidate.platform_device_id,
                    adapter_id: candidate.adapter_id,
                };
                devices.bind(binding.clone()).await.and_then(|observation| {
                    repository
                        .save_binding(&binding)
                        .map_err(|_| DeviceError::Persistence)?;
                    repository
                        .clear_ready()
                        .map_err(|_| DeviceError::Persistence)?;
                    Ok(json!({"observation": observation}))
                })
            } else {
                Err(DeviceError::NotBound)
            }
        }
        OperationKind::LoadParameters => {
            if let Some(target) = operation.parameters {
                let future = if recovering {
                    devices.recover_load(&target, stop.clone()).await
                } else {
                    preemptible(
                        repository,
                        &operation.operation_id,
                        stop.clone(),
                        devices.load_parameters(
                            &operation.operation_id,
                            &target,
                            repository.as_ref(),
                            stop.clone(),
                        ),
                    )
                    .await
                };
                future.and_then(|outcome| {
                    let revision = format!("rev_{}", uuid::Uuid::new_v4());
                    let ready = Ready {
                        parameters_revision: revision.clone(),
                        parameters: target,
                        verified_at: chrono::Utc::now().to_rfc3339(),
                    };
                    repository
                        .save_ready(&ready)
                        .map_err(|_| DeviceError::Persistence)?;
                    operation.parameters_revision = Some(revision.clone());
                    Ok(json!({
                        "parametersRevision": revision,
                        "alreadyInPlace": outcome.already_in_place,
                        "verificationAttempts": outcome.verification_attempts,
                        "observation": outcome.observation,
                    }))
                })
            } else {
                Err(DeviceError::NotWritten)
            }
        }
        OperationKind::SmartStart => {
            if let Some(target) = operation.parameters {
                let outcome = if recovering {
                    devices
                        .recover_start(
                            &operation.operation_id,
                            repository.as_ref(),
                            grind_confirmed,
                            stop.clone(),
                        )
                        .await
                } else {
                    preemptible(
                        repository,
                        &operation.operation_id,
                        stop.clone(),
                        devices.smart_start(
                            &operation.operation_id,
                            &target,
                            repository.as_ref(),
                            stop.clone(),
                        ),
                    )
                    .await
                };
                outcome.map(|outcome| {
                    json!({
                        "parametersRevision": operation.parameters_revision,
                        "observation": outcome.observation,
                        "grindingObserved": outcome.grinding_observed,
                    })
                })
            } else {
                Err(DeviceError::StaleParameters)
            }
        }
        OperationKind::Stop => {
            let outcome = if recovering {
                devices.recover_stop_after_restart().await
            } else {
                devices
                    .stop(&operation.operation_id, repository.as_ref())
                    .await
            };
            outcome.map(|outcome| {
                json!({
                    "alreadyIdle": outcome.already_idle,
                    "observation": outcome.observation,
                })
            })
        }
        OperationKind::Recheck => {
            let expected = operation.parameters;
            preemptible(
                repository,
                &operation.operation_id,
                stop.clone(),
                devices.recheck(expected.as_ref(), stop.clone()),
            )
            .await
            .and_then(|outcome| {
                let mut revision = None;
                if outcome.already_in_place {
                    if let Some(parameters) = expected {
                        let ready = Ready {
                            parameters_revision: format!("rev_{}", uuid::Uuid::new_v4()),
                            parameters,
                            verified_at: chrono::Utc::now().to_rfc3339(),
                        };
                        revision = Some(ready.parameters_revision.clone());
                        operation.parameters_revision = revision.clone();
                        repository
                            .save_ready(&ready)
                            .map_err(|_| DeviceError::Persistence)?;
                    }
                }
                Ok(json!({
                    "ready": outcome.already_in_place,
                    "parametersRevision": revision,
                    "observation": outcome.observation,
                }))
            })
        }
    };
    match result {
        Ok(value) => {
            operation.state = OperationState::Succeeded;
            operation.result = Some(value);
            operation.error = None;
        }
        Err(error) => {
            let stopped = matches!(error, DeviceError::Stopped);
            operation.state = if stopped {
                OperationState::Cancelled
            } else {
                OperationState::Failed
            };
            let code = error.code();
            operation.error = Some(
                GatewayError::new(code, &error.to_string(), false)
                    .for_operation(&operation.operation_id),
            );
            let _ = repository.clear_ready();
        }
    }
    operation.phase = OperationPhase::Completed;
    operation.updated_at = chrono::Utc::now().to_rfc3339();
    operation.completed_at = Some(operation.updated_at.clone());
    let _ = repository.save_operation(&operation);
    let mut event = DiagnosticEvent::new(
        if operation.state == OperationState::Succeeded {
            DiagnosticLevel::Info
        } else {
            DiagnosticLevel::Warn
        },
        DiagnosticCategory::Operation,
        "operationFinished",
    );
    event.operation_id = Some(operation.operation_id.clone());
    event.elapsed_millis = Some(started.elapsed().as_millis() as u64);
    event.details.insert("kind".into(), json!(operation.kind));
    event.details.insert("phase".into(), json!(operation.phase));
    event
        .details
        .insert("terminalState".into(), json!(operation.state));
    if let Some(error) = &operation.error {
        event
            .details
            .insert("errorCode".into(), json!(error.code.clone()));
    }
    let _ = recorder.record(event);
    recorder.end_operation();
    devices.end_operation();
}

async fn preemptible<F, T>(
    repository: &Arc<Repository>,
    operation_id: &str,
    mut stop: watch::Receiver<bool>,
    future: F,
) -> Result<T, DeviceError>
where
    F: std::future::Future<Output = Result<T, DeviceError>>,
{
    let mut future = Box::pin(future);
    loop {
        if *stop.borrow() {
            let (written, _) = repository
                .write_status(operation_id)
                .map_err(|_| DeviceError::Persistence)?;
            if !written {
                return Err(DeviceError::Stopped);
            }
            return future.await;
        }
        tokio::select! {
            result = &mut future => return result,
            _ = stop.changed() => {}
        }
    }
}
