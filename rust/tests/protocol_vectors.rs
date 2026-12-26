use bochoy_gateway::protocol::{
    decode_system_state, decode_u16, BootCommand, Characteristic, Parameters, SERVICE_UUID,
};
use serde_json::Value;
use std::{fs, path::PathBuf};

fn vector(name: &str) -> Value {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/vectors/device")
        .join(format!("{name}.json"));
    serde_json::from_slice(&fs::read(path).unwrap()).unwrap()
}

#[test]
fn shared_big_endian_vector_decodes_and_encodes() {
    let vector = vector("decode-big-endian");
    let bytes: Vec<u8> = vector["given"]["bytes"]
        .as_array()
        .unwrap()
        .iter()
        .map(|value| value.as_u64().unwrap() as u8)
        .collect();
    let decoded = decode_u16(&bytes).unwrap();
    assert_eq!(
        decoded,
        vector["expected"]["value"].as_u64().unwrap() as u16
    );
    assert_eq!(decoded.to_be_bytes().as_slice(), bytes.as_slice());
}

#[test]
fn shared_malformed_lengths_are_rejected_without_zero_fallback() {
    let vector = vector("decode-rejects-length");
    for bytes in vector["given"]["byteArrays"].as_array().unwrap() {
        let bytes: Vec<u8> = bytes
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_u64().unwrap() as u8)
            .collect();
        assert!(decode_u16(&bytes).is_err(), "accepted {bytes:?}");
    }
}

#[test]
fn crystal_uuids_and_boot_commands_are_fixed_and_complete() {
    assert_eq!(
        SERVICE_UUID.to_string(),
        "7fa2d10c-12f3-4b9e-9d77-1a9b65432100"
    );
    let expected = [
        (Characteristic::MtRpm, "01"),
        (Characteristic::XdRpm, "02"),
        (Characteristic::BootSign, "03"),
        (Characteristic::SysState, "04"),
        (Characteristic::ServoAngle, "05"),
        (Characteristic::TfAngle, "06"),
    ];
    for (characteristic, suffix) in expected {
        assert_eq!(
            characteristic.uuid().to_string(),
            format!("7fa2d10c-12f3-4b9e-9d77-1a9b654321{suffix}")
        );
    }
    assert_eq!(BootCommand::SmartStart.encode(), [0, 3]);
    assert_eq!(BootCommand::Stop.encode(), [0, 4]);
    assert_eq!(BootCommand::Apply.encode(), [0, 5]);
}

#[test]
fn complete_parameters_validate_all_three_ranges() {
    let valid = Parameters::new(830, 1200, 100).unwrap();
    assert_eq!(valid.target_grind_setting, 830);
    assert_eq!(valid.motor_setting, 1200);
    assert_eq!(valid.feed_setting, 100);
    for parameters in [
        Parameters::new(1501, 1200, 100),
        Parameters::new(830, 1501, 100),
        Parameters::new(830, 1200, 151),
    ] {
        assert!(parameters.is_err());
    }
    assert!(Parameters::new(1500, 1500, 150).is_ok());
    assert!(Parameters::new(0, 0, 0).is_ok());
}

#[test]
fn system_state_accepts_only_zero_and_one() {
    assert!(decode_system_state(&[0, 0]).unwrap().is_idle());
    assert!(decode_system_state(&[0, 1]).unwrap().is_active());
    assert!(decode_system_state(&[0, 2]).is_err());
    assert!(decode_system_state(&[0]).is_err());
}
