use crate::device::{Observation, PhysicalConnection};
use crate::protocol::Parameters;
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum OperationKind {
    Discover,
    Bind,
    LoadParameters,
    SmartStart,
    Stop,
    Recheck,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum OperationState {
    Queued,
    Running,
    Succeeded,
    Failed,
    Superseded,
    Cancelled,
}

impl OperationState {
    pub const fn is_terminal(self) -> bool {
        matches!(
            self,
            Self::Succeeded | Self::Failed | Self::Superseded | Self::Cancelled
        )
    }

    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Queued => "queued",
            Self::Running => "running",
            Self::Succeeded => "succeeded",
            Self::Failed => "failed",
            Self::Superseded => "superseded",
            Self::Cancelled => "cancelled",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum OperationPhase {
    Validating,
    Queued,
    Scanning,
    Connecting,
    Preflight,
    Writing,
    Adjusting,
    Verifying,
    Recovering,
    Starting,
    Grinding,
    Stopping,
    Releasing,
    Completed,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct CreateOperation {
    pub client_id: String,
    pub client_request_id: String,
    pub kind: OperationKind,
    #[serde(default)]
    pub parameters: Option<Parameters>,
    #[serde(default)]
    pub parameters_revision: Option<String>,
    #[serde(default)]
    pub discovery_operation_id: Option<String>,
    #[serde(default)]
    pub candidate_id: Option<String>,
    #[serde(default)]
    pub expected_parameters: Option<Parameters>,
}

impl CreateOperation {
    pub fn validate(&self) -> Result<(), GatewayError> {
        if self.client_id.is_empty() || self.client_request_id.is_empty() {
            return Err(GatewayError::invalid(
                "clientId and clientRequestId are required",
            ));
        }
        let valid_parameters = |parameters: &Option<Parameters>| -> Result<(), GatewayError> {
            if let Some(parameters) = parameters {
                Parameters::new(
                    parameters.target_grind_setting,
                    parameters.motor_setting,
                    parameters.feed_setting,
                )
                .map_err(|error| GatewayError::invalid(&error.to_string()))?;
            }
            Ok(())
        };
        valid_parameters(&self.parameters)?;
        valid_parameters(&self.expected_parameters)?;
        match self.kind {
            OperationKind::LoadParameters if self.parameters.is_none() => Err(
                GatewayError::invalid("loadParameters requires complete parameters"),
            ),
            OperationKind::SmartStart
                if self
                    .parameters_revision
                    .as_ref()
                    .map(|revision| revision.is_empty())
                    .unwrap_or(true) =>
            {
                Err(GatewayError::invalid(
                    "smartStart requires parametersRevision",
                ))
            }
            OperationKind::Bind
                if self
                    .discovery_operation_id
                    .as_deref()
                    .unwrap_or("")
                    .is_empty()
                    || self.candidate_id.as_deref().unwrap_or("").is_empty() =>
            {
                Err(GatewayError::invalid(
                    "bind requires discoveryOperationId and candidateId",
                ))
            }
            _ => Ok(()),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GatewayError {
    pub code: String,
    pub message: String,
    pub retryable: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub operation_id: Option<String>,
}

impl GatewayError {
    pub fn new(code: &str, message: &str, retryable: bool) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
            retryable,
            operation_id: None,
        }
    }

    pub fn invalid(message: &str) -> Self {
        Self::new("invalid_request", message, false)
    }

    pub fn conflict(code: &str, message: &str) -> Self {
        Self::new(code, message, false)
    }

    pub fn for_operation(mut self, operation_id: &str) -> Self {
        self.operation_id = Some(operation_id.into());
        self
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Operation {
    pub contract_version: u8,
    pub operation_id: String,
    pub kind: OperationKind,
    pub state: OperationState,
    pub phase: OperationPhase,
    pub client_id: String,
    pub client_request_id: String,
    pub created_at: String,
    pub updated_at: String,
    pub started_at: Option<String>,
    pub completed_at: Option<String>,
    pub parameters: Option<Parameters>,
    pub parameters_revision: Option<String>,
    pub result: Option<Value>,
    pub error: Option<GatewayError>,
}

impl Operation {
    pub fn queued(request: &CreateOperation) -> Self {
        let now = chrono::Utc::now().to_rfc3339();
        Self {
            contract_version: 1,
            operation_id: format!("op_{}", uuid::Uuid::new_v4()),
            kind: request.kind,
            state: OperationState::Queued,
            phase: OperationPhase::Queued,
            client_id: request.client_id.clone(),
            client_request_id: request.client_request_id.clone(),
            created_at: now.clone(),
            updated_at: now,
            started_at: None,
            completed_at: None,
            parameters: request.parameters.or(request.expected_parameters),
            parameters_revision: request.parameters_revision.clone(),
            result: None,
            error: None,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Ready {
    pub parameters_revision: String,
    pub parameters: Parameters,
    pub verified_at: String,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Candidate {
    pub candidate_id: String,
    pub display_name: Option<String>,
    #[serde(skip_serializing)]
    pub platform_device_id: String,
    #[serde(skip_serializing)]
    pub adapter_id: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum BindingState {
    Bound,
    Unbound,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BindingStatus {
    pub state: BindingState,
    pub display_name: Option<String>,
    pub platform_device_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServiceInfo {
    pub state: String,
    pub version: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub contract_version: u8,
    pub service: ServiceInfo,
    pub binding: BindingStatus,
    pub physical_connection: PhysicalConnection,
    pub active_operations: Vec<Operation>,
    pub ready: Option<Ready>,
    pub observation: Observation,
    pub last_error: Option<GatewayError>,
}
