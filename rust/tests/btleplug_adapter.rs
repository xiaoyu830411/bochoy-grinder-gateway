use bochoy_gateway::{
    ble::{notification_from, write_error},
    device::TransportError,
    protocol::Characteristic,
};

#[test]
fn btleplug_notifications_keep_generation_and_ignore_unknown_characteristics() {
    let notification = btleplug::api::ValueNotification {
        uuid: Characteristic::SysState.uuid(),
        value: vec![0, 1],
    };
    let mapped = notification_from(notification, 7).unwrap();
    assert_eq!(mapped.generation, 7);
    assert_eq!(mapped.characteristic, Characteristic::SysState);
    assert_eq!(mapped.bytes, vec![0, 1]);

    let unknown = btleplug::api::ValueNotification {
        uuid: uuid::Uuid::nil(),
        value: vec![0, 0],
    };
    assert!(notification_from(unknown, 7).is_none());
}

#[test]
fn btleplug_write_errors_are_conservatively_unknown_after_submission() {
    assert_eq!(
        write_error(btleplug::Error::NotConnected),
        TransportError::WriteUnknown
    );
    assert_eq!(
        write_error(btleplug::Error::TimedOut(std::time::Duration::from_secs(1))),
        TransportError::WriteUnknown
    );
}
