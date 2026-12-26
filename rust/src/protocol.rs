use serde::{Deserialize, Serialize};
use thiserror::Error;
use uuid::Uuid;

pub const SERVICE_UUID: Uuid = Uuid::from_u128(0x7fa2d10c12f34b9e9d771a9b65432100);

#[derive(Debug, Error, Clone, Copy, PartialEq, Eq)]
#[error("CRYSTAL register values must contain exactly two bytes, got {actual}")]
pub struct DecodeError {
    pub actual: usize,
}

/// Strictly decodes one unsigned two-byte big-endian register value.
pub fn decode_u16(bytes: &[u8]) -> Result<u16, DecodeError> {
    let bytes: [u8; 2] = bytes.try_into().map_err(|_| DecodeError {
        actual: bytes.len(),
    })?;
    Ok(u16::from_be_bytes(bytes))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Characteristic {
    MtRpm,
    XdRpm,
    BootSign,
    SysState,
    ServoAngle,
    TfAngle,
}

impl Characteristic {
    pub const fn uuid(self) -> Uuid {
        let suffix = match self {
            Self::MtRpm => 1,
            Self::XdRpm => 2,
            Self::BootSign => 3,
            Self::SysState => 4,
            Self::ServoAngle => 5,
            Self::TfAngle => 6,
        };
        Uuid::from_u128(0x7fa2d10c12f34b9e9d771a9b65432100 | suffix)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BootCommand {
    SmartStart,
    Stop,
    Apply,
}

impl BootCommand {
    pub const fn value(self) -> u16 {
        match self {
            Self::SmartStart => 3,
            Self::Stop => 4,
            Self::Apply => 5,
        }
    }

    pub const fn encode(self) -> [u8; 2] {
        self.value().to_be_bytes()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Parameters {
    pub target_grind_setting: u16,
    pub motor_setting: u16,
    pub feed_setting: u16,
}

#[derive(Debug, Error, Clone, Copy, PartialEq, Eq)]
#[error("parameter {field}={value} is outside 0..={maximum}")]
pub struct ParameterError {
    pub field: &'static str,
    pub value: u16,
    pub maximum: u16,
}

impl Parameters {
    pub fn new(target: u16, motor: u16, feed: u16) -> Result<Self, ParameterError> {
        for (field, value, maximum) in [
            ("targetGrindSetting", target, 1500),
            ("motorSetting", motor, 1500),
            ("feedSetting", feed, 150),
        ] {
            if value > maximum {
                return Err(ParameterError {
                    field,
                    value,
                    maximum,
                });
            }
        }
        Ok(Self {
            target_grind_setting: target,
            motor_setting: motor,
            feed_setting: feed,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SystemState {
    Idle,
    Active,
}

impl SystemState {
    pub const fn is_idle(self) -> bool {
        matches!(self, Self::Idle)
    }

    pub const fn is_active(self) -> bool {
        matches!(self, Self::Active)
    }
}

#[derive(Debug, Error, Clone, Copy, PartialEq, Eq)]
pub enum StateError {
    #[error(transparent)]
    Decode(#[from] DecodeError),
    #[error("unknown SYS_STATE raw value {0}")]
    Unknown(u16),
}

pub fn decode_system_state(bytes: &[u8]) -> Result<SystemState, StateError> {
    match decode_u16(bytes)? {
        0 => Ok(SystemState::Idle),
        1 => Ok(SystemState::Active),
        raw => Err(StateError::Unknown(raw)),
    }
}
