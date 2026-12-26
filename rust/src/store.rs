use crate::{
    device::{Binding, DeviceError, WriteJournal},
    models::{
        Candidate, CreateOperation, GatewayError, Operation, OperationKind, OperationPhase,
        OperationState, Ready,
    },
    protocol::Characteristic,
};
use rusqlite::{Connection, OptionalExtension, Transaction};
use std::{path::Path, sync::Mutex};

pub struct Repository {
    connection: Mutex<Connection>,
}

impl Repository {
    pub fn open(path: impl AsRef<Path>) -> Result<Self, GatewayError> {
        let connection = Connection::open(path).map_err(persistence_error)?;
        connection
            .execute_batch(
                "PRAGMA foreign_keys = ON;
                 PRAGMA journal_mode = WAL;
                 CREATE TABLE IF NOT EXISTS operations (
                   sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                   operation_id TEXT NOT NULL UNIQUE,
                   client_id TEXT NOT NULL,
                   client_request_id TEXT NOT NULL,
                   request_json TEXT NOT NULL,
                   operation_json TEXT NOT NULL,
                   terminal INTEGER NOT NULL,
                   write_intent INTEGER NOT NULL DEFAULT 0,
                   grind_confirmed INTEGER NOT NULL DEFAULT 0
                 );
                 CREATE TABLE IF NOT EXISTS request_keys (
                   client_id TEXT NOT NULL,
                   client_request_id TEXT NOT NULL,
                   operation_id TEXT NOT NULL REFERENCES operations(operation_id) ON DELETE CASCADE,
                   request_json TEXT NOT NULL,
                   PRIMARY KEY (client_id, client_request_id)
                 );
                 CREATE TABLE IF NOT EXISTS candidates (
                   candidate_id TEXT PRIMARY KEY,
                   discovery_operation_id TEXT NOT NULL,
                   display_name TEXT,
                   platform_device_id TEXT NOT NULL
                 );
                 CREATE TABLE IF NOT EXISTS binding (
                   singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
                   display_name TEXT NOT NULL,
                   platform_device_id TEXT NOT NULL
                 );
                 CREATE TABLE IF NOT EXISTS ready (
                   singleton INTEGER PRIMARY KEY CHECK(singleton = 1),
                   revision TEXT NOT NULL,
                   parameters_json TEXT NOT NULL,
                   verified_at TEXT NOT NULL
                 );",
            )
            .map_err(persistence_error)?;
        for (table, column) in [("candidates", "adapter_id"), ("binding", "adapter_id")] {
            let has_column = connection
                .prepare(&format!("PRAGMA table_info({table})"))
                .map_err(persistence_error)?
                .query_map([], |row| row.get::<_, String>(1))
                .map_err(persistence_error)?
                .collect::<Result<Vec<_>, _>>()
                .map_err(persistence_error)?
                .contains(&column.to_string());
            if !has_column {
                connection
                    .execute(&format!("ALTER TABLE {table} ADD COLUMN {column} TEXT"), [])
                    .map_err(persistence_error)?;
            }
        }
        Ok(Self {
            connection: Mutex::new(connection),
        })
    }

    pub fn operation(&self, operation_id: &str) -> Result<Option<Operation>, GatewayError> {
        let connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let json = connection
            .query_row(
                "SELECT operation_json FROM operations WHERE operation_id = ?1",
                [operation_id],
                |row| row.get::<_, String>(0),
            )
            .optional()
            .map_err(persistence_error)?;
        json.map(|json| serde_json::from_str(&json).map_err(persistence_error))
            .transpose()
    }

    pub fn operation_count(&self) -> Result<usize, GatewayError> {
        let connection = self.connection.lock().map_err(|_| persistence_lock())?;
        connection
            .query_row("SELECT COUNT(*) FROM operations", [], |row| row.get(0))
            .map_err(persistence_error)
    }

    pub fn active_operations(&self) -> Result<Vec<Operation>, GatewayError> {
        let connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let rows = connection
            .prepare("SELECT operation_json FROM operations WHERE terminal=0 ORDER BY sequence")
            .map_err(persistence_error)?
            .query_map([], |row| row.get::<_, String>(0))
            .map_err(persistence_error)?
            .collect::<Result<Vec<_>, _>>()
            .map_err(persistence_error)?;
        rows.into_iter()
            .map(|json| serde_json::from_str(&json).map_err(persistence_error))
            .collect()
    }

    pub fn save_candidates(
        &self,
        discovery_operation_id: &str,
        devices: &[crate::device::DiscoveredDevice],
    ) -> Result<Vec<Candidate>, GatewayError> {
        let mut connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let transaction = connection.transaction().map_err(persistence_error)?;
        transaction
            .execute(
                "DELETE FROM candidates WHERE discovery_operation_id=?1",
                [discovery_operation_id],
            )
            .map_err(persistence_error)?;
        let mut candidates = Vec::new();
        for device in devices {
            let candidate = Candidate {
                candidate_id: format!("cand_{}", uuid::Uuid::new_v4()),
                display_name: device.display_name.clone(),
                platform_device_id: device.platform_device_id.clone(),
                adapter_id: device.adapter_id.clone(),
            };
            transaction
                .execute(
                    "INSERT INTO candidates(candidate_id, discovery_operation_id, display_name, platform_device_id, adapter_id)
                     VALUES(?1, ?2, ?3, ?4, ?5)",
                    rusqlite::params![
                        candidate.candidate_id,
                        discovery_operation_id,
                        candidate.display_name,
                        candidate.platform_device_id,
                        candidate.adapter_id
                    ],
                )
                .map_err(persistence_error)?;
            candidates.push(candidate);
        }
        transaction.commit().map_err(persistence_error)?;
        Ok(candidates)
    }

    pub fn candidate(
        &self,
        discovery_operation_id: &str,
        candidate_id: &str,
    ) -> Result<Option<Candidate>, GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT candidate_id, display_name, platform_device_id, adapter_id FROM candidates
                 WHERE discovery_operation_id=?1 AND candidate_id=?2",
                [discovery_operation_id, candidate_id],
                |row| {
                    Ok(Candidate {
                        candidate_id: row.get(0)?,
                        display_name: row.get(1)?,
                        platform_device_id: row.get(2)?,
                        adapter_id: row.get(3)?,
                    })
                },
            )
            .optional()
            .map_err(persistence_error)
    }

    pub fn request_for_operation(
        &self,
        operation_id: &str,
    ) -> Result<Option<CreateOperation>, GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT request_json FROM operations WHERE operation_id=?1",
                [operation_id],
                |row| row.get::<_, String>(0),
            )
            .optional()
            .map_err(persistence_error)?
            .map(|json| serde_json::from_str(&json).map_err(persistence_error))
            .transpose()
    }

    pub fn write_status(&self, operation_id: &str) -> Result<(bool, bool), GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT write_intent, grind_confirmed FROM operations WHERE operation_id=?1",
                [operation_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()
            .map_err(persistence_error)?
            .ok_or_else(|| persistence_message("operation not found"))
    }

    pub fn save_binding(&self, binding: &Binding) -> Result<(), GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .execute(
                "INSERT INTO binding(singleton, display_name, platform_device_id, adapter_id) VALUES(1, ?1, ?2, ?3)
                 ON CONFLICT(singleton) DO UPDATE SET display_name=excluded.display_name,
                   platform_device_id=excluded.platform_device_id, adapter_id=excluded.adapter_id",
                rusqlite::params![binding.display_name, binding.platform_device_id, binding.adapter_id],
            )
            .map_err(persistence_error)?;
        Ok(())
    }

    pub fn delete_binding(&self) -> Result<(), GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .execute("DELETE FROM binding", [])
            .map_err(persistence_error)?;
        Ok(())
    }

    pub fn last_error(&self) -> Result<Option<GatewayError>, GatewayError> {
        let json = self
            .connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT operation_json FROM operations WHERE terminal=1
                 ORDER BY sequence DESC LIMIT 1",
                [],
                |row| row.get::<_, String>(0),
            )
            .optional()
            .map_err(persistence_error)?;
        json.map(|json| {
            let operation: Operation = serde_json::from_str(&json).map_err(persistence_error)?;
            Ok(operation.error)
        })
        .transpose()
        .map(Option::flatten)
    }

    pub fn binding(&self) -> Result<Option<Binding>, GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT display_name, platform_device_id, adapter_id FROM binding WHERE singleton=1",
                [],
                |row| {
                    Ok(Binding {
                        display_name: row.get(0)?,
                        platform_device_id: row.get(1)?,
                        adapter_id: row.get(2)?,
                    })
                },
            )
            .optional()
            .map_err(persistence_error)
    }

    pub fn save_ready(&self, ready: &Ready) -> Result<(), GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .execute(
                "INSERT INTO ready(singleton, revision, parameters_json, verified_at)
                 VALUES(1, ?1, ?2, ?3)
                 ON CONFLICT(singleton) DO UPDATE SET revision=excluded.revision,
                   parameters_json=excluded.parameters_json, verified_at=excluded.verified_at",
                rusqlite::params![
                    ready.parameters_revision,
                    serde_json::to_string(&ready.parameters).map_err(persistence_error)?,
                    ready.verified_at
                ],
            )
            .map_err(persistence_error)?;
        Ok(())
    }

    pub fn ready(&self) -> Result<Option<Ready>, GatewayError> {
        let row = self
            .connection
            .lock()
            .map_err(|_| persistence_lock())?
            .query_row(
                "SELECT revision, parameters_json, verified_at FROM ready WHERE singleton=1",
                [],
                |row| {
                    Ok((
                        row.get::<_, String>(0)?,
                        row.get::<_, String>(1)?,
                        row.get::<_, String>(2)?,
                    ))
                },
            )
            .optional()
            .map_err(persistence_error)?;
        row.map(|(revision, parameters, verified_at)| {
            Ok(Ready {
                parameters_revision: revision,
                parameters: serde_json::from_str(&parameters).map_err(persistence_error)?,
                verified_at,
            })
        })
        .transpose()
    }

    pub fn clear_ready(&self) -> Result<(), GatewayError> {
        self.connection
            .lock()
            .map_err(|_| persistence_lock())?
            .execute("DELETE FROM ready", [])
            .map_err(persistence_error)?;
        Ok(())
    }

    pub fn accepted_request(
        &self,
        request: &CreateOperation,
    ) -> Result<Option<Operation>, GatewayError> {
        let request_json = serde_json::to_string(request).map_err(persistence_error)?;
        let connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let identity = connection
            .query_row(
                "SELECT operation_id, request_json FROM request_keys
                 WHERE client_id=?1 AND client_request_id=?2",
                rusqlite::params![request.client_id, request.client_request_id],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )
            .optional()
            .map_err(persistence_error)?;
        let Some((operation_id, original_json)) = identity else {
            return Ok(None);
        };
        if original_json != request_json {
            return Err(GatewayError::conflict(
                "request_id_conflict",
                "the request identity was already used with a different payload",
            ));
        }
        connection
            .query_row(
                "SELECT operation_json FROM operations WHERE operation_id=?1",
                [operation_id],
                |row| row.get::<_, String>(0),
            )
            .optional()
            .map_err(persistence_error)?
            .map(|json| serde_json::from_str(&json).map_err(persistence_error))
            .transpose()
    }

    pub fn accept(&self, request: &CreateOperation) -> Result<(Operation, bool), GatewayError> {
        let request_json = serde_json::to_string(request).map_err(persistence_error)?;
        let mut connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let transaction = connection.transaction().map_err(persistence_error)?;
        let identity = transaction
            .query_row(
                "SELECT operation_id, request_json FROM request_keys
                 WHERE client_id=?1 AND client_request_id=?2",
                rusqlite::params![request.client_id, request.client_request_id],
                |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
            )
            .optional()
            .map_err(persistence_error)?;
        if let Some((operation_id, original_json)) = identity {
            if original_json != request_json {
                return Err(GatewayError::conflict(
                    "request_id_conflict",
                    "the request identity was already used with a different payload",
                ));
            }
            let operation = operation_tx(&transaction, &operation_id)?.ok_or_else(|| {
                persistence_message("request identity points to a missing operation")
            })?;
            transaction.commit().map_err(persistence_error)?;
            return Ok((operation, false));
        }

        let active = active_tx(&transaction)?;
        if request.kind == OperationKind::Stop {
            if let Some(existing) = active
                .iter()
                .find(|operation| operation.kind == OperationKind::Stop)
            {
                transaction
                    .execute(
                        "INSERT INTO request_keys(client_id, client_request_id, operation_id, request_json)
                         VALUES(?1, ?2, ?3, ?4)",
                        rusqlite::params![
                            request.client_id,
                            request.client_request_id,
                            existing.operation_id,
                            request_json
                        ],
                    )
                    .map_err(persistence_error)?;
                let operation = existing.clone();
                transaction.commit().map_err(persistence_error)?;
                return Ok((operation, false));
            }
        } else if active
            .iter()
            .any(|operation| operation.kind == OperationKind::Stop)
        {
            return Err(GatewayError::conflict(
                "operation_conflict",
                "a stop operation is active",
            ));
        }

        if matches!(
            request.kind,
            OperationKind::LoadParameters | OperationKind::SmartStart
        ) && active.iter().any(|operation| {
            operation.kind == OperationKind::SmartStart
                || (operation.client_id != request.client_id
                    && matches!(
                        operation.kind,
                        OperationKind::LoadParameters | OperationKind::SmartStart
                    ))
                || (request.kind == OperationKind::SmartStart
                    && operation.kind != OperationKind::Stop)
        }) {
            return Err(GatewayError::conflict(
                "operation_conflict",
                "conflicting work is queued or running for the bound grinder",
            ));
        }

        if request.kind == OperationKind::LoadParameters {
            for mut old in active.into_iter().filter(|operation| {
                operation.kind == OperationKind::LoadParameters
                    && operation.state == OperationState::Queued
                    && operation.client_id == request.client_id
            }) {
                old.state = OperationState::Superseded;
                old.phase = OperationPhase::Completed;
                old.updated_at = chrono::Utc::now().to_rfc3339();
                old.completed_at = Some(old.updated_at.clone());
                update_operation_tx(&transaction, &old)?;
            }
        }

        if request.kind == OperationKind::Stop {
            for mut queued in active_tx(&transaction)?.into_iter().filter(|operation| {
                operation.state == OperationState::Queued
                    && matches!(
                        operation.kind,
                        OperationKind::LoadParameters | OperationKind::SmartStart
                    )
            }) {
                queued.state = OperationState::Cancelled;
                queued.phase = OperationPhase::Completed;
                queued.updated_at = chrono::Utc::now().to_rfc3339();
                queued.completed_at = Some(queued.updated_at.clone());
                queued.error = Some(
                    GatewayError::new(
                        "cancelled_by_stop",
                        "cancelled by stop before execution",
                        false,
                    )
                    .for_operation(&queued.operation_id),
                );
                update_operation_tx(&transaction, &queued)?;
            }
        }

        let mut operation = Operation::queued(request);
        if request.kind == OperationKind::SmartStart {
            let ready = ready_tx(&transaction)?.ok_or_else(|| {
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
            operation.parameters = Some(ready.parameters);
        }
        insert_operation_tx(&transaction, &operation, &request_json)?;
        transaction.commit().map_err(persistence_error)?;
        Ok((operation, true))
    }

    pub fn claim_queued(&self, operation_id: &str) -> Result<Option<Operation>, GatewayError> {
        let mut connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let transaction = connection
            .transaction_with_behavior(rusqlite::TransactionBehavior::Immediate)
            .map_err(persistence_error)?;
        let Some(mut operation) = operation_tx(&transaction, operation_id)? else {
            transaction.commit().map_err(persistence_error)?;
            return Ok(None);
        };
        if operation.state != OperationState::Queued {
            transaction.commit().map_err(persistence_error)?;
            return Ok(None);
        }
        operation.state = OperationState::Running;
        operation.started_at = Some(chrono::Utc::now().to_rfc3339());
        operation.updated_at = operation.started_at.clone().unwrap();
        update_operation_tx(&transaction, &operation)?;
        transaction.commit().map_err(persistence_error)?;
        Ok(Some(operation))
    }

    pub fn save_operation(&self, operation: &Operation) -> Result<(), GatewayError> {
        let mut connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let transaction = connection.transaction().map_err(persistence_error)?;
        update_operation_tx(&transaction, operation)?;
        if operation.state.is_terminal() {
            transaction
                .execute(
                    "DELETE FROM operations WHERE terminal=1 AND operation_id NOT IN (
                       SELECT operation_id FROM operations WHERE terminal=1
                       ORDER BY sequence DESC LIMIT 100
                     )",
                    [],
                )
                .map_err(persistence_error)?;
        }
        transaction.commit().map_err(persistence_error)
    }

    pub fn recover_restart(&self) -> Result<Vec<String>, GatewayError> {
        let mut connection = self.connection.lock().map_err(|_| persistence_lock())?;
        let transaction = connection.transaction().map_err(persistence_error)?;
        let rows = transaction
            .prepare("SELECT operation_id, write_intent FROM operations WHERE terminal=0")
            .map_err(persistence_error)?
            .query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, bool>(1)?))
            })
            .map_err(persistence_error)?
            .collect::<Result<Vec<_>, _>>()
            .map_err(persistence_error)?;
        let mut recover = Vec::new();
        for (operation_id, write_intent) in rows {
            let mut operation = operation_tx(&transaction, &operation_id)?
                .ok_or_else(|| persistence_message("active operation disappeared"))?;
            operation.updated_at = chrono::Utc::now().to_rfc3339();
            if write_intent {
                operation.state = OperationState::Queued;
                operation.phase = OperationPhase::Recovering;
                recover.push(operation_id.clone());
            } else {
                operation.state = OperationState::Cancelled;
                operation.phase = OperationPhase::Completed;
                operation.completed_at = Some(operation.updated_at.clone());
                operation.error = Some(
                    GatewayError::new(
                        "not_executed_requires_retry",
                        "the gateway restarted before execution; submit a new explicit request",
                        false,
                    )
                    .for_operation(&operation_id),
                );
            }
            update_operation_tx(&transaction, &operation)?;
        }
        transaction.commit().map_err(persistence_error)?;
        Ok(recover)
    }
}

impl WriteJournal for Repository {
    fn register_write(
        &self,
        operation_id: &str,
        _characteristic: Characteristic,
        _value: u16,
    ) -> Result<(), DeviceError> {
        self.connection
            .lock()
            .map_err(|_| DeviceError::Persistence)?
            .execute(
                "UPDATE operations SET write_intent=1 WHERE operation_id=?1",
                [operation_id],
            )
            .map_err(|_| DeviceError::Persistence)?;
        Ok(())
    }

    fn register_grind_confirmation(&self, operation_id: &str) -> Result<(), DeviceError> {
        self.connection
            .lock()
            .map_err(|_| DeviceError::Persistence)?
            .execute(
                "UPDATE operations SET grind_confirmed=1 WHERE operation_id=?1",
                [operation_id],
            )
            .map_err(|_| DeviceError::Persistence)?;
        Ok(())
    }
}

fn insert_operation_tx(
    transaction: &Transaction<'_>,
    operation: &Operation,
    request_json: &str,
) -> Result<(), GatewayError> {
    transaction
        .execute(
            "INSERT INTO operations(operation_id, client_id, client_request_id, request_json,
               operation_json, terminal) VALUES(?1, ?2, ?3, ?4, ?5, ?6)",
            rusqlite::params![
                operation.operation_id,
                operation.client_id,
                operation.client_request_id,
                request_json,
                serde_json::to_string(operation).map_err(persistence_error)?,
                operation.state.is_terminal()
            ],
        )
        .map_err(persistence_error)?;
    transaction
        .execute(
            "INSERT INTO request_keys(client_id, client_request_id, operation_id, request_json)
             VALUES(?1, ?2, ?3, ?4)",
            rusqlite::params![
                operation.client_id,
                operation.client_request_id,
                operation.operation_id,
                request_json
            ],
        )
        .map_err(persistence_error)?;
    Ok(())
}

fn update_operation_tx(
    transaction: &Transaction<'_>,
    operation: &Operation,
) -> Result<(), GatewayError> {
    transaction
        .execute(
            "UPDATE operations SET operation_json=?2, terminal=?3 WHERE operation_id=?1",
            rusqlite::params![
                operation.operation_id,
                serde_json::to_string(operation).map_err(persistence_error)?,
                operation.state.is_terminal()
            ],
        )
        .map_err(persistence_error)?;
    Ok(())
}

fn operation_tx(
    transaction: &Transaction<'_>,
    operation_id: &str,
) -> Result<Option<Operation>, GatewayError> {
    transaction
        .query_row(
            "SELECT operation_json FROM operations WHERE operation_id=?1",
            [operation_id],
            |row| row.get::<_, String>(0),
        )
        .optional()
        .map_err(persistence_error)?
        .map(|json| serde_json::from_str(&json).map_err(persistence_error))
        .transpose()
}

fn active_tx(transaction: &Transaction<'_>) -> Result<Vec<Operation>, GatewayError> {
    let rows = transaction
        .prepare("SELECT operation_json FROM operations WHERE terminal=0 ORDER BY sequence")
        .map_err(persistence_error)?
        .query_map([], |row| row.get::<_, String>(0))
        .map_err(persistence_error)?
        .collect::<Result<Vec<_>, _>>()
        .map_err(persistence_error)?;
    rows.into_iter()
        .map(|json| serde_json::from_str(&json).map_err(persistence_error))
        .collect()
}

fn ready_tx(transaction: &Transaction<'_>) -> Result<Option<Ready>, GatewayError> {
    transaction
        .query_row(
            "SELECT revision, parameters_json, verified_at FROM ready WHERE singleton=1",
            [],
            |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            },
        )
        .optional()
        .map_err(persistence_error)?
        .map(|(revision, parameters, verified_at)| {
            Ok(Ready {
                parameters_revision: revision,
                parameters: serde_json::from_str(&parameters).map_err(persistence_error)?,
                verified_at,
            })
        })
        .transpose()
}

fn persistence_error(error: impl std::fmt::Display) -> GatewayError {
    GatewayError::new("persistence_unavailable", &error.to_string(), true)
}

fn persistence_message(message: &str) -> GatewayError {
    GatewayError::new("persistence_unavailable", message, true)
}

fn persistence_lock() -> GatewayError {
    persistence_message("the operation repository lock is unavailable")
}
