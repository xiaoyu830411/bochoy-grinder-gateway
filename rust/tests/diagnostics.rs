mod support;

use bochoy_gateway::diagnostics::{
    diagnostic_export, DiagnosticCategory, DiagnosticClock, DiagnosticEvent, DiagnosticLevel,
    DiagnosticRecorder, DiagnosticSink, DiagnosticStore, SecretHistory,
};
use chrono::{DateTime, Duration, TimeZone, Utc};
use std::{
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Condvar, Mutex,
    },
    time::Instant,
};

struct FakeClock(Mutex<DateTime<Utc>>);

impl FakeClock {
    fn at(second: u32) -> Self {
        Self(Mutex::new(
            Utc.with_ymd_and_hms(2026, 12, 25, 0, 0, second).unwrap(),
        ))
    }

    fn set(&self, value: DateTime<Utc>) {
        *self.0.lock().unwrap() = value;
    }

    fn advance(&self, duration: Duration) {
        let mut now = self.0.lock().unwrap();
        *now += duration;
    }
}

impl DiagnosticClock for FakeClock {
    fn now(&self) -> DateTime<Utc> {
        *self.0.lock().unwrap()
    }
}

fn event(name: &str) -> DiagnosticEvent {
    DiagnosticEvent::new(DiagnosticLevel::Info, DiagnosticCategory::Operation, name)
}

#[test]
fn invalid_persisted_switch_fails_closed_and_reports_degraded_storage() {
    let directory = tempfile::tempdir().unwrap();
    std::fs::write(directory.path().join("state.json"), b"{not valid JSON").unwrap();
    let store = DiagnosticStore::open(
        directory.path(),
        Arc::new(FakeClock::at(0)),
        Arc::new(SecretHistory::new()),
    )
    .unwrap();

    let status = store.status();
    assert!(!status.enabled);
    assert_eq!(status.enabled_at, None);
    assert_eq!(status.recording_until, None);
    assert_eq!(status.storage_state, "degraded");
    assert!(status.storage_error.is_some());
}

#[test]
fn diagnostics_default_off_persist_the_switch_and_expire_after_twenty_four_hours() {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FakeClock::at(0));
    let secrets = Arc::new(SecretHistory::new());
    let store = DiagnosticStore::open(directory.path(), clock.clone(), secrets.clone()).unwrap();

    let initial = store.status();
    assert_eq!(initial.contract_version, 1);
    assert!(!initial.enabled);
    assert_eq!(initial.enabled_at, None);
    assert_eq!(initial.recording_until, None);
    assert_eq!(initial.event_count, 0);
    assert_eq!(initial.retained_bytes, 0);
    store.append(event("ignored-while-disabled"));
    assert_eq!(store.status().event_count, 0);

    let enabled = store.set_enabled(true).unwrap();
    assert!(enabled.enabled);
    assert_eq!(enabled.enabled_at.as_deref(), Some("2026-12-25T00:00:00Z"));
    assert_eq!(
        enabled.recording_until.as_deref(),
        Some("2026-12-26T00:00:00Z")
    );
    let repeated = store.set_enabled(true).unwrap();
    assert_eq!(repeated.enabled_at, enabled.enabled_at);
    assert_eq!(repeated.recording_until, enabled.recording_until);

    clock.advance(Duration::hours(24) - Duration::seconds(1));
    store.append(event("before-deadline"));
    assert_eq!(store.status().event_count, 1);
    clock.advance(Duration::seconds(1));
    let expired = store.status();
    assert!(!expired.enabled);
    assert_eq!(expired.enabled_at, None);
    assert_eq!(expired.recording_until, None);
    assert_eq!(expired.event_count, 1);
    store.append(event("ignored-after-deadline"));
    assert_eq!(store.status().event_count, 1);

    drop(store);
    let reopened = DiagnosticStore::open(directory.path(), clock.clone(), secrets).unwrap();
    assert!(!reopened.status().enabled);
    assert_eq!(reopened.status().event_count, 1);
    assert_eq!(reopened.snapshot().events[0].event, "before-deadline");

    clock.set(Utc.with_ymd_and_hms(2026, 12, 26, 1, 0, 0).unwrap());
    let reenabled = reopened.set_enabled(true).unwrap();
    assert_eq!(
        reenabled.recording_until.as_deref(),
        Some("2026-12-27T01:00:00Z")
    );
    drop(reopened);
    let restarted =
        DiagnosticStore::open(directory.path(), clock, Arc::new(SecretHistory::new())).unwrap();
    assert!(restarted.status().enabled);
    assert_eq!(
        restarted.status().recording_until.as_deref(),
        Some("2026-12-27T01:00:00Z")
    );
    assert_eq!(restarted.status().event_count, 1);
    restarted.set_enabled(false).unwrap();
    assert_eq!(restarted.status().event_count, 1);
}

#[test]
fn retention_removes_events_older_than_seven_days_and_log_files_are_private() {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FakeClock::at(0));
    clock.set(Utc.with_ymd_and_hms(2026, 12, 10, 0, 0, 0).unwrap());
    let store = DiagnosticStore::open(
        directory.path(),
        clock.clone(),
        Arc::new(SecretHistory::new()),
    )
    .unwrap();
    store.set_enabled(true).unwrap();
    store.append(event("too-old"));
    store.set_enabled(false).unwrap();
    clock.set(Utc.with_ymd_and_hms(2026, 12, 20, 0, 0, 0).unwrap());
    store.set_enabled(true).unwrap();
    store.append(event("retained"));
    store.set_enabled(false).unwrap();
    drop(store);

    clock.set(Utc.with_ymd_and_hms(2026, 12, 25, 0, 0, 0).unwrap());
    let reopened =
        DiagnosticStore::open(directory.path(), clock, Arc::new(SecretHistory::new())).unwrap();
    let events = reopened.snapshot().events;
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].event, "retained");
    let bytes = std::fs::read(directory.path().join("events.jsonl")).unwrap();
    assert!(!String::from_utf8_lossy(&bytes).contains("too-old"));

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        for name in ["state.json", "events.jsonl"] {
            assert_eq!(
                std::fs::metadata(directory.path().join(name))
                    .unwrap()
                    .permissions()
                    .mode()
                    & 0o777,
                0o600,
                "{name}"
            );
        }
        assert_eq!(
            std::fs::metadata(directory.path())
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o700
        );
    }
}

#[test]
fn retention_enforces_ten_mib_by_evicting_only_complete_oldest_jsonl_events() {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FakeClock::at(0));
    let store =
        DiagnosticStore::open(directory.path(), clock, Arc::new(SecretHistory::new())).unwrap();
    store.set_enabled(true).unwrap();
    for index in 0..700 {
        let mut event = event(&format!("size-{index}"));
        event.details.insert(
            "boundedPayload".into(),
            serde_json::Value::String("x".repeat(16_000)),
        );
        store.append(event);
    }
    let snapshot = store.snapshot();
    assert!(snapshot.status.retained_bytes <= 10 * 1024 * 1024);
    assert!(snapshot.status.event_count > 0);
    assert!(snapshot.events[0].sequence > 1);
    assert!(snapshot
        .events
        .windows(2)
        .all(|pair| pair[0].sequence + 1 == pair[1].sequence));
    let bytes = std::fs::read(directory.path().join("events.jsonl")).unwrap();
    assert_eq!(bytes.len(), snapshot.status.retained_bytes);
    assert_eq!(bytes.last(), Some(&b'\n'));
    for line in bytes.split(|byte| *byte == b'\n') {
        if !line.is_empty() {
            serde_json::from_slice::<DiagnosticEvent>(line).unwrap();
        }
    }
}

#[test]
fn clear_preserves_the_switch_and_old_snapshots_and_never_reuses_sequence_numbers() {
    let directory = tempfile::tempdir().unwrap();
    let store = DiagnosticStore::open(
        directory.path(),
        Arc::new(FakeClock::at(0)),
        Arc::new(SecretHistory::new()),
    )
    .unwrap();
    store.set_enabled(true).unwrap();
    store.append(event("before-clear"));
    let before = store.snapshot();
    let next_sequence = before.events[0].sequence + 1;

    let after = store.clear();
    assert!(after.enabled);
    assert_eq!(after.event_count, 0);
    assert_eq!(after.retained_bytes, 0);
    assert_eq!(before.events.len(), 1);
    assert_eq!(before.events[0].event, "before-clear");
    assert_eq!(
        store.status().recording_until,
        before.status.recording_until
    );

    store.append(event("after-clear"));
    assert_eq!(store.snapshot().events[0].sequence, next_sequence);
    store.set_enabled(false).unwrap();
    let cleared_while_disabled = store.clear();
    assert!(!cleared_while_disabled.enabled);
    assert_eq!(cleared_while_disabled.event_count, 0);
}

#[test]
fn an_interrupted_jsonl_tail_is_repaired_before_the_next_append() {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FakeClock::at(0));
    let secrets = Arc::new(SecretHistory::new());
    let store = DiagnosticStore::open(directory.path(), clock.clone(), secrets.clone()).unwrap();
    store.set_enabled(true).unwrap();
    store.append(event("complete"));
    drop(store);
    use std::io::Write;
    std::fs::OpenOptions::new()
        .append(true)
        .open(directory.path().join("events.jsonl"))
        .unwrap()
        .write_all(b"{\"schemaVersion\":")
        .unwrap();

    let restarted = DiagnosticStore::open(directory.path(), clock, secrets).unwrap();
    assert_eq!(restarted.status().event_count, 1);
    assert_eq!(restarted.status().storage_state, "degraded");
    restarted.append(event("after-repair"));
    let bytes = std::fs::read(directory.path().join("events.jsonl")).unwrap();
    let lines = bytes
        .split(|byte| *byte == b'\n')
        .filter(|line| !line.is_empty())
        .collect::<Vec<_>>();
    assert_eq!(lines.len(), 2, "{}", String::from_utf8_lossy(&bytes));
    for line in lines {
        serde_json::from_slice::<DiagnosticEvent>(line).unwrap();
    }
}

#[test]
fn sequence_numbers_survive_restart_even_after_all_events_are_cleared() {
    let directory = tempfile::tempdir().unwrap();
    let clock = Arc::new(FakeClock::at(0));
    let secrets = Arc::new(SecretHistory::new());
    let store = DiagnosticStore::open(directory.path(), clock.clone(), secrets.clone()).unwrap();
    store.set_enabled(true).unwrap();
    store.append(event("first"));
    assert_eq!(store.snapshot().events[0].sequence, 1);
    store.clear();
    drop(store);

    let restarted = DiagnosticStore::open(directory.path(), clock, secrets).unwrap();
    restarted.append(event("after-restart"));
    let events = restarted.snapshot().events;
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].sequence, 2);
    assert_eq!(events[0].event, "after-restart");
}

#[test]
fn sanitization_excludes_current_rotated_and_inline_secrets_and_matches_the_shared_event_schema() {
    const CURRENT: &str = "current-token-canary-64-0123456789abcdef0123456789abcdef";
    const ROTATED: &str = "rotated-token-canary-64-0123456789abcdef0123456789abcdef";
    const INLINE: &str = "inline-authorization-canary-0123456789abcdef";
    let directory = tempfile::tempdir().unwrap();
    let secrets = Arc::new(SecretHistory::new());
    secrets.add(CURRENT);
    secrets.add(ROTATED);
    let store =
        DiagnosticStore::open(directory.path(), Arc::new(FakeClock::at(0)), secrets).unwrap();
    store.set_enabled(true).unwrap();
    let mut event = event(&format!("operation finished for {CURRENT}"));
    event.operation_id = Some(CURRENT.into());
    event.adapter_id = Some(ROTATED.into());
    event.platform_device_id = Some("platform-device-privacy-data".into());
    event.event = format!("{} {CURRENT}", "e".repeat(150));
    event.details.insert(
        "authorization".into(),
        serde_json::Value::String(format!("Bearer {INLINE}")),
    );
    event.details.insert(
        "message".into(),
        serde_json::Value::String(format!("Authorization: Bearer {INLINE}")),
    );
    event.details.insert(
        "configuration".into(),
        serde_json::json!({"token": CURRENT, "nested": {"credential": ROTATED}, "safe": 7}),
    );
    event.details.insert(
        "localName".into(),
        serde_json::Value::String("CRYSTAL-PRIVATE-NAME".into()),
    );
    event.details.insert(
        "largeCollection".into(),
        serde_json::Value::Array((0..300).map(serde_json::Value::from).collect()),
    );
    event.details.insert(
        "largeString".into(),
        serde_json::Value::String(format!("{}{ROTATED}", "x".repeat(20_000))),
    );
    store.append(event);

    let snapshot = store.snapshot();
    assert_eq!(snapshot.events.len(), 1);
    let serialized = serde_json::to_string(&snapshot.events).unwrap();
    for secret in [CURRENT, ROTATED, INLINE] {
        assert!(
            !serialized.contains(secret),
            "retained event leaked {secret}"
        );
    }
    assert!(serialized.contains("CRYSTAL-PRIVATE-NAME"));
    assert!(serialized.contains("platform-device-privacy-data"));
    assert!(snapshot.events[0].event.len() <= 128);
    assert!(
        snapshot.events[0].details["largeString"]
            .as_str()
            .unwrap()
            .len()
            <= 16_384
    );
    assert!(
        snapshot.events[0].details["largeCollection"]
            .as_array()
            .unwrap()
            .len()
            <= 256
    );
    assert!(snapshot.events[0].details.get("authorization").is_none());
    assert!(snapshot.events[0].details["configuration"]
        .as_object()
        .unwrap()
        .get("token")
        .is_none());
    assert_eq!(snapshot.events[0].details["configuration"]["safe"], 7);

    let schema: serde_json::Value = serde_json::from_slice(
        &std::fs::read(
            std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
                .join("../contract/schemas/diagnostic-event.json"),
        )
        .unwrap(),
    )
    .unwrap();
    let input = serde_json::json!({"schema": schema, "events": snapshot.events});
    let mut child = support::python_command()
        .arg("-c")
        .arg(
            r#"import json, sys
from jsonschema import Draft202012Validator, FormatChecker
payload = json.load(sys.stdin)
validator = Draft202012Validator(payload["schema"], format_checker=FormatChecker())
failed = False
for index, event in enumerate(payload["events"]):
    for error in validator.iter_errors(event):
        print(f"event {index}: {list(error.path)}: {error.message}", file=sys.stderr)
        failed = True
sys.exit(1 if failed else 0)
"#,
        )
        .stdin(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .spawn()
        .unwrap();
    std::io::Write::write_all(
        child.stdin.as_mut().unwrap(),
        &serde_json::to_vec(&input).unwrap(),
    )
    .unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "shared event schema validation failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
}

#[test]
fn export_is_a_sequence_sorted_schema_valid_zip_and_never_contains_secret_canaries() {
    const CURRENT: &str = "export-current-canary-0123456789abcdef0123456789abcdef";
    const ROTATED: &str = "export-rotated-canary-0123456789abcdef0123456789abcdef";
    let directory = tempfile::tempdir().unwrap();
    let secrets = Arc::new(SecretHistory::new());
    secrets.add(CURRENT);
    secrets.add(ROTATED);
    let store = DiagnosticStore::open(
        directory.path(),
        Arc::new(FakeClock::at(0)),
        secrets.clone(),
    )
    .unwrap();
    store.set_enabled(true).unwrap();
    for name in ["first", "second"] {
        let mut event = event(name);
        event.operation_id = Some("op-export".into());
        event.details.insert(
            "message".into(),
            serde_json::Value::String(format!("Bearer {CURRENT}; old={ROTATED}")),
        );
        store.append(event);
    }
    let mut snapshot = store.snapshot();
    snapshot.events.reverse();
    let zip = diagnostic_export(
        &snapshot,
        Utc.with_ymd_and_hms(2026, 12, 25, 2, 0, 0).unwrap(),
        "test-version",
        &secrets,
    );
    let archive = directory.path().join("export.zip");
    std::fs::write(&archive, zip).unwrap();
    let schema_path = std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../contract/schemas/diagnostic-event.json");
    let input = serde_json::json!({
        "archive": archive,
        "schema": schema_path,
        "secrets": [CURRENT, ROTATED],
    });
    let mut child = support::python_command()
        .arg("-c")
        .arg(
            r#"import json, sys, zipfile
from jsonschema import Draft202012Validator, FormatChecker
payload = json.load(sys.stdin)
with open(payload["schema"], "rb") as source:
    validator = Draft202012Validator(json.load(source), format_checker=FormatChecker())
with zipfile.ZipFile(payload["archive"]) as archive:
    assert archive.namelist() == ["events.jsonl", "manifest.json", "summary.txt"], archive.namelist()
    contents = {name: archive.read(name) for name in archive.namelist()}
for name, content in contents.items():
    for secret in payload["secrets"]:
        assert secret.encode() not in content, f"{name} leaked a canary"
lines = contents["events.jsonl"].decode().splitlines()
events = [json.loads(line) for line in lines]
assert len(events) == 2
assert [event["sequence"] for event in events] == sorted(event["sequence"] for event in events)
assert [event["event"] for event in events] == ["first", "second"]
for event in events:
    errors = list(validator.iter_errors(event))
    assert not errors, errors
manifest = json.loads(contents["manifest.json"])
assert manifest["formatVersion"] == 1
assert manifest["eventSchemaVersion"] == 1
assert manifest["eventCount"] == 2
assert manifest["implementationVersion"] == "test-version"
assert manifest["exportedAt"] == "2026-12-25T02:00:00Z"
summary = contents["summary.txt"].decode()
assert "op-export" in summary
assert "operation" in summary
assert "2" in summary
"#,
        )
        .stdin(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()
        .unwrap();
    std::io::Write::write_all(
        child.stdin.as_mut().unwrap(),
        &serde_json::to_vec(&input).unwrap(),
    )
    .unwrap();
    let output = child.wait_with_output().unwrap();
    assert!(
        output.status.success(),
        "ZIP export validation failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
}

struct GatedClock {
    blocked: AtomicBool,
    entered: AtomicBool,
    released: Mutex<bool>,
    release: Condvar,
}

impl GatedClock {
    fn new() -> Self {
        Self {
            blocked: AtomicBool::new(false),
            entered: AtomicBool::new(false),
            released: Mutex::new(false),
            release: Condvar::new(),
        }
    }

    fn block_worker(&self) {
        *self.released.lock().unwrap() = false;
        self.entered.store(false, Ordering::Release);
        self.blocked.store(true, Ordering::Release);
    }

    fn release_worker(&self) {
        *self.released.lock().unwrap() = true;
        self.blocked.store(false, Ordering::Release);
        self.release.notify_all();
    }
}

impl DiagnosticClock for GatedClock {
    fn now(&self) -> DateTime<Utc> {
        if self.blocked.load(Ordering::Acquire) {
            self.entered.store(true, Ordering::Release);
            let mut released = self.released.lock().unwrap();
            while !*released {
                released = self.release.wait(released).unwrap();
            }
        }
        Utc.with_ymd_and_hms(2026, 12, 25, 0, 0, 0).unwrap()
    }
}

#[test]
fn queue_loss_is_bounded_and_marks_storage_degraded() {
    let clock = Arc::new(GatedClock::new());
    let store = DiagnosticStore::in_memory(clock.clone());
    store.set_enabled(true).unwrap();
    let recorder = DiagnosticRecorder::new(store.clone());
    clock.block_worker();
    recorder.record(event("worker-blocked")).unwrap();
    let wait_started = Instant::now();
    while !clock.entered.load(Ordering::Acquire) {
        assert!(
            wait_started.elapsed() < std::time::Duration::from_secs(2),
            "diagnostic worker did not reach the gated clock"
        );
        std::thread::yield_now();
    }

    let rejected = (0..512)
        .filter(|_| recorder.record(event("queue-pressure")).is_err())
        .count();
    assert!(rejected > 0, "the bounded queue must apply backpressure");
    clock.release_worker();
    recorder.flush();

    let status = store.status();
    assert_eq!(status.storage_state, "degraded");
    assert!(
        status
            .storage_error
            .as_deref()
            .unwrap_or_default()
            .contains("queue"),
        "queue loss must be visible without exposing arbitrary errors: {status:?}"
    );
}

#[test]
fn concurrent_clear_and_export_each_use_one_complete_snapshot() {
    for round in 0..12 {
        let store = DiagnosticStore::in_memory(Arc::new(FakeClock::at(0)));
        store.set_enabled(true).unwrap();
        for index in 0..16 {
            store.append(event(&format!("before-clear-{round}-{index}")));
        }
        let barrier = Arc::new(std::sync::Barrier::new(3));
        let exporter = {
            let store = store.clone();
            let barrier = barrier.clone();
            std::thread::spawn(move || {
                barrier.wait();
                store.export()
            })
        };
        let clearer = {
            let store = store.clone();
            let barrier = barrier.clone();
            std::thread::spawn(move || {
                barrier.wait();
                store.clear()
            })
        };
        barrier.wait();
        let archive = exporter.join().unwrap();
        let cleared = clearer.join().unwrap();
        assert_eq!(cleared.event_count, 0);
        assert!(cleared.enabled);

        let contains = |needle: &str| {
            archive
                .windows(needle.len())
                .any(|window| window == needle.as_bytes())
        };
        let retained_before_clear = contains(&format!("before-clear-{round}-0"));
        for index in 0..16 {
            assert_eq!(
                contains(&format!("before-clear-{round}-{index}")),
                retained_before_clear,
                "round {round} mixed pre-clear and post-clear events"
            );
        }
        assert_eq!(
            contains("\"eventCount\": 16"),
            retained_before_clear,
            "round {round} manifest disagrees with its events"
        );
        assert_eq!(contains("\"eventCount\": 0"), !retained_before_clear);
        assert!(store
            .export()
            .windows(15)
            .any(|window| window == b"\"eventCount\": 0"));
    }
}
