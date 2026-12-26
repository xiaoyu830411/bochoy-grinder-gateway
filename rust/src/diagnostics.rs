use crate::models::GatewayError;
use chrono::{DateTime, Duration, SecondsFormat, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use std::{
    collections::BTreeMap,
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
};

pub trait DiagnosticClock: Send + Sync {
    fn now(&self) -> DateTime<Utc>;
}

pub struct SystemClock;

impl DiagnosticClock for SystemClock {
    fn now(&self) -> DateTime<Utc> {
        Utc::now()
    }
}

#[derive(Default)]
pub struct SecretHistory {
    values: Mutex<Vec<String>>,
}

impl SecretHistory {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn add(&self, value: impl Into<String>) {
        let value = value.into();
        let mut values = self.values.lock().unwrap();
        if !value.is_empty() && !values.contains(&value) {
            values.push(value);
        }
    }

    fn sanitize(&self, text: &str) -> String {
        let mut sanitized = text.to_string();
        let mut secrets = self.values.lock().unwrap().clone();
        secrets.sort_by_key(|secret| std::cmp::Reverse(secret.len()));
        for secret in secrets {
            sanitized = sanitized.replace(&secret, "[redacted]");
        }
        redact_bearer_values(&sanitized)
    }
}

fn redact_bearer_values(text: &str) -> String {
    let mut result = String::with_capacity(text.len());
    let mut remaining = text;
    loop {
        let lowercase = remaining.to_ascii_lowercase();
        let Some(start) = lowercase.find("bearer ") else {
            result.push_str(remaining);
            break;
        };
        let value_start = start + "bearer ".len();
        result.push_str(&remaining[..value_start]);
        result.push_str("[redacted]");
        let value_end = remaining[value_start..]
            .find(|character: char| {
                character.is_whitespace() || matches!(character, '"' | '\'' | ',' | '}' | ']')
            })
            .map(|offset| value_start + offset)
            .unwrap_or(remaining.len());
        remaining = &remaining[value_end..];
    }
    result
}

fn bounded(text: &str, maximum: usize) -> String {
    text.chars().take(maximum).collect()
}

fn forbidden_key(key: &str) -> bool {
    let lowercase = key.to_ascii_lowercase();
    ["token", "authorization", "credential", "secret"]
        .into_iter()
        .any(|needle| lowercase.contains(needle))
}

fn sanitize_value(secrets: &SecretHistory, value: Value) -> Value {
    match value {
        Value::String(text) => Value::String(bounded(&secrets.sanitize(&text), 16_384)),
        Value::Array(values) => Value::Array(
            values
                .into_iter()
                .take(256)
                .map(|value| sanitize_value(secrets, value))
                .collect(),
        ),
        Value::Object(object) => Value::Object(sanitize_details(secrets, object)),
        other => other,
    }
}

fn sanitize_details(secrets: &SecretHistory, object: Map<String, Value>) -> Map<String, Value> {
    object
        .into_iter()
        .filter(|(key, _)| !forbidden_key(key))
        .take(128)
        .map(|(key, value)| (key, sanitize_value(secrets, value)))
        .collect()
}

fn sanitize_event(secrets: &SecretHistory, event: &DiagnosticEvent) -> DiagnosticEvent {
    let mut event = event.clone();
    event.schema_version = 1;
    event.event = bounded(&secrets.sanitize(&event.event), 128);
    event.operation_id = event
        .operation_id
        .map(|value| bounded(&secrets.sanitize(&value), 512));
    event.adapter_id = event
        .adapter_id
        .map(|value| bounded(&secrets.sanitize(&value), 512));
    event.platform_device_id = event
        .platform_device_id
        .map(|value| bounded(&secrets.sanitize(&value), 512));
    event.details = sanitize_details(secrets, event.details);
    event
}

#[derive(Debug)]
pub struct DiagnosticSinkError;

pub trait DiagnosticSink: Send + Sync {
    fn record(&self, event: DiagnosticEvent) -> Result<(), DiagnosticSinkError>;
}

pub struct NoopDiagnosticSink;

impl DiagnosticSink for NoopDiagnosticSink {
    fn record(&self, _event: DiagnosticEvent) -> Result<(), DiagnosticSinkError> {
        Ok(())
    }
}

const DIAGNOSTIC_QUEUE_CAPACITY: usize = 256;

enum RecorderMessage {
    Event(DiagnosticEvent),
    Flush(std::sync::mpsc::SyncSender<()>),
}

/// A bounded, best-effort boundary between device execution and synchronous storage.
/// `try_send` is the only operation available to the device-side `record` method.
pub struct DiagnosticRecorder {
    sender: std::sync::mpsc::SyncSender<RecorderMessage>,
    store: Arc<DiagnosticStore>,
    operation: Arc<Mutex<Option<String>>>,
}

impl DiagnosticRecorder {
    pub fn new(store: Arc<DiagnosticStore>) -> Self {
        let (sender, receiver) =
            std::sync::mpsc::sync_channel::<RecorderMessage>(DIAGNOSTIC_QUEUE_CAPACITY);
        let worker_store = store.clone();
        let _ = std::thread::Builder::new()
            .name("bochoy-diagnostics".into())
            .spawn(move || {
                while let Ok(message) = receiver.recv() {
                    match message {
                        RecorderMessage::Event(event) => worker_store.append(event),
                        RecorderMessage::Flush(done) => {
                            let _ = done.send(());
                        }
                    }
                }
            });
        Self {
            sender,
            store,
            operation: Arc::new(Mutex::new(None)),
        }
    }

    pub fn begin_operation(&self, operation_id: &str) {
        *self.operation.lock().unwrap() = Some(operation_id.to_string());
    }

    pub fn end_operation(&self) {
        *self.operation.lock().unwrap() = None;
    }

    /// Waits for events already accepted by the queue. Device operations never call this.
    pub fn flush(&self) {
        let (done, waited) = std::sync::mpsc::sync_channel(0);
        if self.sender.send(RecorderMessage::Flush(done)).is_ok() {
            let _ = waited.recv();
        }
    }
}

impl DiagnosticSink for DiagnosticRecorder {
    fn record(&self, mut event: DiagnosticEvent) -> Result<(), DiagnosticSinkError> {
        if event.operation_id.is_none() {
            event.operation_id = self.operation.lock().unwrap().clone();
        }
        let result = self.sender.try_send(RecorderMessage::Event(event));
        if result.is_err() {
            self.store.note_queue_loss();
        }
        result.map_err(|_| DiagnosticSinkError)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum DiagnosticLevel {
    Debug,
    Info,
    Warn,
    Error,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum DiagnosticCategory {
    Adapter,
    Candidate,
    Connection,
    Diagnostics,
    Gatt,
    Notification,
    Operation,
    Permission,
    Persistence,
    Release,
    Scan,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DiagnosticEvent {
    pub schema_version: u8,
    pub sequence: u64,
    pub timestamp: String,
    pub level: DiagnosticLevel,
    pub category: DiagnosticCategory,
    pub event: String,
    pub operation_id: Option<String>,
    pub connection_generation: Option<u64>,
    pub adapter_id: Option<String>,
    pub platform_device_id: Option<String>,
    pub elapsed_millis: Option<u64>,
    pub details: Map<String, Value>,
}

impl DiagnosticEvent {
    pub fn new(level: DiagnosticLevel, category: DiagnosticCategory, event: &str) -> Self {
        Self {
            schema_version: 1,
            sequence: 0,
            timestamp: String::new(),
            level,
            category,
            event: event.into(),
            operation_id: None,
            connection_generation: None,
            adapter_id: None,
            platform_device_id: None,
            elapsed_millis: None,
            details: Map::new(),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DiagnosticsUpdate {
    pub enabled: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DiagnosticsStatus {
    pub contract_version: u8,
    pub enabled: bool,
    pub enabled_at: Option<String>,
    pub recording_until: Option<String>,
    pub storage_state: String,
    pub event_count: usize,
    pub retained_bytes: usize,
    pub oldest_event_at: Option<String>,
    pub newest_event_at: Option<String>,
    pub storage_error: Option<String>,
}

#[derive(Debug, Clone)]
pub struct DiagnosticSnapshot {
    pub status: DiagnosticsStatus,
    pub events: Vec<DiagnosticEvent>,
}

pub fn diagnostic_export(
    snapshot: &DiagnosticSnapshot,
    exported_at: DateTime<Utc>,
    implementation_version: &str,
    secrets: &SecretHistory,
) -> Vec<u8> {
    let mut events = snapshot
        .events
        .iter()
        .map(|event| sanitize_event(secrets, event))
        .collect::<Vec<_>>();
    events.sort_by_key(|event| event.sequence);
    let mut jsonl = String::new();
    for event in &events {
        if let Ok(line) = serde_json::to_string(event) {
            jsonl.push_str(&secrets.sanitize(&line));
            jsonl.push('\n');
        }
    }
    let manifest = serde_json::to_vec_pretty(&serde_json::json!({
        "formatVersion": 1,
        "eventSchemaVersion": 1,
        "exportedAt": format_time(exported_at),
        "implementationVersion": bounded(&secrets.sanitize(implementation_version), 128),
        "eventCount": events.len(),
        "sanitization": "Known current and historical credentials are redacted; credential-shaped fields and Bearer values are excluded."
    }))
    .unwrap_or_else(|_| b"{}".to_vec());
    let manifest = secrets.sanitize(&String::from_utf8_lossy(&manifest));
    let mut categories = BTreeMap::new();
    let mut operations = BTreeMap::new();
    for event in &events {
        *categories
            .entry(format!("{:?}", event.category).to_ascii_lowercase())
            .or_insert(0usize) += 1;
        if let Some(operation_id) = &event.operation_id {
            *operations.entry(operation_id.clone()).or_insert(0usize) += 1;
        }
    }
    let mut summary = format!(
        "Bochoy Gateway diagnostic export\nDiagnostic recording: {}\nRecording until: {}\nStorage state: {}\nStorage error: {}\nRetained events: {}\nRetained bytes: {}\nOldest event: {}\nNewest event: {}\n\nEvents by category:\n",
        if snapshot.status.enabled { "enabled" } else { "disabled" },
        snapshot.status.recording_until.as_deref().unwrap_or("none"),
        snapshot.status.storage_state,
        snapshot.status.storage_error.as_deref().unwrap_or("none"),
        events.len(),
        jsonl.len(),
        snapshot.status.oldest_event_at.as_deref().unwrap_or("none"),
        snapshot.status.newest_event_at.as_deref().unwrap_or("none"),
    );
    for (category, count) in categories {
        summary.push_str(&format!("  {category}: {count}\n"));
    }
    summary.push_str("\nEvents by operation:\n");
    for (operation_id, count) in operations {
        summary.push_str(&format!("  {operation_id}: {count}\n"));
    }
    summary.push_str("\nNearby-device names, identifiers, radio observations, and bounded payload data may be privacy-sensitive. Share only with a trusted recipient.\n");
    let summary = secrets.sanitize(&summary);
    zip_archive([
        ("events.jsonl", jsonl.into_bytes()),
        ("manifest.json", manifest.into_bytes()),
        ("summary.txt", summary.into_bytes()),
    ])
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PersistedState {
    enabled: bool,
    enabled_at: Option<DateTime<Utc>>,
    recording_until: Option<DateTime<Utc>>,
    sequence: u64,
}

struct StoredEvent {
    event: DiagnosticEvent,
    line: Vec<u8>,
}

impl StoredEvent {
    fn new(event: DiagnosticEvent) -> Result<Self, ()> {
        let mut line = serde_json::to_vec(&event).map_err(|_| ())?;
        line.push(b'\n');
        Ok(Self { event, line })
    }
}

struct Inner {
    state: PersistedState,
    events: Vec<StoredEvent>,
    storage_error: Option<String>,
}

pub struct DiagnosticStore {
    directory: Option<PathBuf>,
    clock: Arc<dyn DiagnosticClock>,
    secrets: Arc<SecretHistory>,
    queue_loss: AtomicBool,
    inner: Mutex<Inner>,
}

impl DiagnosticStore {
    pub fn open(
        directory: &Path,
        clock: Arc<dyn DiagnosticClock>,
        secrets: Arc<SecretHistory>,
    ) -> Result<Arc<Self>, GatewayError> {
        fs::create_dir_all(directory).map_err(|_| persistence_error())?;
        secure_directory(directory).map_err(|_| persistence_error())?;
        let mut state = PersistedState::default();
        let mut storage_error = None;
        match fs::read(directory.join("state.json")) {
            Ok(bytes) => match serde_json::from_slice(&bytes) {
                Ok(persisted) => state = persisted,
                Err(_) => {
                    storage_error = Some("diagnostic switch state could not be decoded".into());
                }
            },
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => {
                storage_error = Some("diagnostic switch state could not be read".into());
            }
        }
        let mut repair_events = false;
        let events = match fs::read(directory.join("events.jsonl")) {
            Ok(bytes) => {
                let mut events = Vec::new();
                for line in bytes.split(|byte| *byte == b'\n') {
                    if line.is_empty() {
                        continue;
                    }
                    match serde_json::from_slice(line) {
                        Ok(event) => {
                            let mut retained_line = line.to_vec();
                            retained_line.push(b'\n');
                            events.push(StoredEvent {
                                event,
                                line: retained_line,
                            });
                        }
                        Err(_) => {
                            repair_events = true;
                            storage_error =
                                Some("an invalid retained diagnostic event was discarded".into());
                        }
                    }
                }
                events
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Vec::new(),
            Err(_) => {
                storage_error = Some("retained diagnostic events could not be read".into());
                Vec::new()
            }
        };
        state.sequence = state.sequence.max(
            events
                .iter()
                .map(|stored| stored.event.sequence)
                .max()
                .unwrap_or(0),
        );
        let store = Arc::new(Self {
            directory: Some(directory.to_path_buf()),
            clock,
            secrets,
            queue_loss: AtomicBool::new(false),
            inner: Mutex::new(Inner {
                state,
                events,
                storage_error,
            }),
        });
        store.retain();
        if repair_events {
            let mut inner = store.inner.lock().unwrap();
            if write_events(directory, &inner.events).is_err() {
                inner.storage_error = Some("diagnostic event repair could not be persisted".into());
            }
        }
        Ok(store)
    }

    pub fn in_memory(clock: Arc<dyn DiagnosticClock>) -> Arc<Self> {
        Arc::new(Self {
            directory: None,
            clock,
            secrets: Arc::new(SecretHistory::new()),
            queue_loss: AtomicBool::new(false),
            inner: Mutex::new(Inner {
                state: PersistedState::default(),
                events: Vec::new(),
                storage_error: None,
            }),
        })
    }

    pub fn secrets(&self) -> &Arc<SecretHistory> {
        &self.secrets
    }

    pub fn status(&self) -> DiagnosticsStatus {
        let mut inner = self.inner.lock().unwrap();
        self.expire(&mut inner);
        self.retain_locked(&mut inner);
        self.status_from(&inner)
    }

    pub fn snapshot(&self) -> DiagnosticSnapshot {
        let mut inner = self.inner.lock().unwrap();
        self.expire(&mut inner);
        self.retain_locked(&mut inner);
        DiagnosticSnapshot {
            status: self.status_from(&inner),
            events: inner
                .events
                .iter()
                .map(|stored| stored.event.clone())
                .collect(),
        }
    }

    pub fn export(&self) -> Vec<u8> {
        let snapshot = self.snapshot();
        diagnostic_export(
            &snapshot,
            self.clock.now(),
            env!("CARGO_PKG_VERSION"),
            &self.secrets,
        )
    }

    pub fn set_enabled(&self, enabled: bool) -> Result<DiagnosticsStatus, GatewayError> {
        let mut inner = self.inner.lock().unwrap();
        self.expire(&mut inner);
        let mut next = inner.state.clone();
        match (enabled, next.enabled) {
            (true, false) => {
                let now = self.clock.now();
                next.enabled = true;
                next.enabled_at = Some(now);
                next.recording_until = Some(now + Duration::hours(24));
            }
            (false, true) => {
                next.enabled = false;
                next.enabled_at = None;
                next.recording_until = None;
            }
            _ => {}
        }
        if let Some(directory) = &self.directory {
            save_state(directory, &next)?;
        }
        inner.state = next;
        inner.storage_error = None;
        Ok(self.status_from(&inner))
    }

    pub fn clear(&self) -> DiagnosticsStatus {
        let mut inner = self.inner.lock().unwrap();
        self.expire(&mut inner);
        let result = if let Some(directory) = &self.directory {
            write_events(directory, &[])
        } else {
            Ok(())
        };
        match result {
            Ok(()) => {
                inner.events.clear();
                inner.storage_error = None;
                self.queue_loss.store(false, Ordering::Release);
            }
            Err(()) => {
                inner.storage_error = Some("diagnostic events could not be cleared".into());
            }
        }
        self.status_from(&inner)
    }

    pub fn append(&self, mut event: DiagnosticEvent) {
        let mut inner = self.inner.lock().unwrap();
        self.expire(&mut inner);
        if !inner.state.enabled {
            return;
        }
        event = sanitize_event(&self.secrets, &event);
        inner.state.sequence += 1;
        event.sequence = inner.state.sequence;
        event.timestamp = format_time(self.clock.now());
        let stored = match StoredEvent::new(event) {
            Ok(stored) => stored,
            Err(()) => {
                inner.storage_error = Some("a diagnostic event could not be encoded".into());
                return;
            }
        };
        if let Some(directory) = &self.directory {
            if save_state(directory, &inner.state).is_err() {
                inner.storage_error =
                    Some("the diagnostic event sequence could not be persisted".into());
                return;
            }
        }
        let result = if let Some(directory) = &self.directory {
            append_line(directory, &stored.line)
        } else {
            Ok(())
        };
        match result {
            Ok(()) => {
                inner.events.push(stored);
                inner.storage_error = None;
                self.retain_locked(&mut inner);
            }
            Err(()) => {
                inner.storage_error = Some("a diagnostic event could not be persisted".into());
            }
        }
    }

    fn note_queue_loss(&self) {
        self.queue_loss.store(true, Ordering::Release);
    }

    fn status_from(&self, inner: &Inner) -> DiagnosticsStatus {
        let mut status = status_from(inner);
        if self.queue_loss.load(Ordering::Acquire) {
            status.storage_state = "degraded".into();
            if status.storage_error.is_none() {
                status.storage_error = Some(
                    "one or more diagnostic events were discarded by the full or unavailable queue"
                        .into(),
                );
            }
        }
        status
    }

    fn retain(&self) {
        let mut inner = self.inner.lock().unwrap();
        self.retain_locked(&mut inner);
    }

    fn retain_locked(&self, inner: &mut Inner) {
        let original_len = inner.events.len();
        let original_first = inner.events.first().map(|stored| stored.event.sequence);
        let oldest_allowed = self.clock.now() - Duration::days(7);
        let mut retained = Vec::with_capacity(original_len);
        for stored in inner.events.drain(..) {
            let keep = DateTime::parse_from_rfc3339(&stored.event.timestamp)
                .map(|timestamp| timestamp.with_timezone(&Utc) >= oldest_allowed)
                .unwrap_or(false);
            if keep {
                retained.push(stored);
            }
        }
        let sizes = retained
            .iter()
            .map(|stored| stored.line.len())
            .collect::<Vec<_>>();
        let mut retained_bytes: usize = sizes.iter().sum();
        let mut first_retained = 0;
        while retained_bytes > 10 * 1024 * 1024 && first_retained < retained.len() {
            retained_bytes -= sizes[first_retained];
            first_retained += 1;
        }
        if first_retained > 0 {
            retained = retained.into_iter().skip(first_retained).collect();
        }
        let changed = retained.len() != original_len
            || retained.first().map(|stored| stored.event.sequence) != original_first;
        inner.events = retained;
        if changed {
            if let Some(directory) = &self.directory {
                if write_events(directory, &inner.events).is_err() {
                    inner.storage_error = Some("diagnostic retention cleanup failed".into());
                }
            }
        }
    }

    fn expire(&self, inner: &mut Inner) {
        let expired = inner
            .state
            .recording_until
            .map(|until| self.clock.now() >= until)
            .unwrap_or(false);
        if !inner.state.enabled || !expired {
            return;
        }
        let mut next = inner.state.clone();
        next.enabled = false;
        next.enabled_at = None;
        next.recording_until = None;
        let saved = if let Some(directory) = &self.directory {
            save_state(directory, &next)
        } else {
            Ok(())
        };
        inner.state = next;
        if saved.is_err() {
            inner.storage_error = Some("diagnostic automatic stop could not be persisted".into());
        }
    }
}

fn status_from(inner: &Inner) -> DiagnosticsStatus {
    let retained_bytes = events_bytes(&inner.events);
    DiagnosticsStatus {
        contract_version: 1,
        enabled: inner.state.enabled,
        enabled_at: inner.state.enabled_at.map(format_time),
        recording_until: inner.state.recording_until.map(format_time),
        storage_state: if inner.storage_error.is_some() {
            "degraded"
        } else {
            "ok"
        }
        .into(),
        event_count: inner.events.len(),
        retained_bytes,
        oldest_event_at: inner
            .events
            .first()
            .map(|stored| stored.event.timestamp.clone()),
        newest_event_at: inner
            .events
            .last()
            .map(|stored| stored.event.timestamp.clone()),
        storage_error: inner.storage_error.clone(),
    }
}

fn format_time(value: DateTime<Utc>) -> String {
    value.to_rfc3339_opts(SecondsFormat::Secs, true)
}

fn save_state(directory: &Path, state: &PersistedState) -> Result<(), GatewayError> {
    let bytes = serde_json::to_vec_pretty(state).map_err(|_| persistence_error())?;
    let temporary = directory.join("state.json.tmp");
    let result = (|| {
        let mut options = fs::OpenOptions::new();
        options.write(true).create(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&temporary).map_err(|_| persistence_error())?;
        file.write_all(&bytes).map_err(|_| persistence_error())?;
        file.sync_all().map_err(|_| persistence_error())?;
        fs::rename(&temporary, directory.join("state.json")).map_err(|_| persistence_error())
    })();
    if result.is_err() {
        let _ = fs::remove_file(temporary);
    }
    result
}

fn append_line(directory: &Path, line: &[u8]) -> Result<(), ()> {
    let path = directory.join("events.jsonl");
    let original_len = fs::metadata(&path)
        .map(|metadata| metadata.len())
        .unwrap_or(0);
    let mut options = fs::OpenOptions::new();
    options.create(true).append(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&path).map_err(|_| ())?;
    if file.write_all(line).is_err() {
        let _ = file.set_len(original_len);
        return Err(());
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).map_err(|_| ())?;
    }
    Ok(())
}

fn events_bytes(events: &[StoredEvent]) -> usize {
    events.iter().map(|stored| stored.line.len()).sum()
}

fn write_events(directory: &Path, events: &[StoredEvent]) -> Result<(), ()> {
    let mut bytes = Vec::with_capacity(events_bytes(events));
    for stored in events {
        bytes.extend_from_slice(&stored.line);
    }
    let temporary = directory.join("events.jsonl.tmp");
    let result = (|| {
        let mut options = fs::OpenOptions::new();
        options.write(true).create(true).truncate(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&temporary).map_err(|_| ())?;
        file.write_all(&bytes).map_err(|_| ())?;
        file.flush().map_err(|_| ())?;
        fs::rename(&temporary, directory.join("events.jsonl")).map_err(|_| ())
    })();
    if result.is_err() {
        let _ = fs::remove_file(temporary);
    }
    result
}

#[cfg(unix)]
fn secure_directory(directory: &Path) -> std::io::Result<()> {
    use std::os::unix::fs::PermissionsExt;
    fs::set_permissions(directory, fs::Permissions::from_mode(0o700))
}

#[cfg(not(unix))]
fn secure_directory(_directory: &Path) -> std::io::Result<()> {
    Ok(())
}

fn zip_archive<const N: usize>(entries: [(&'static str, Vec<u8>); N]) -> Vec<u8> {
    struct CentralEntry {
        name: &'static str,
        checksum: u32,
        size: u32,
        offset: u32,
    }

    let mut archive = Vec::new();
    let mut central_entries = Vec::new();
    for (name, data) in entries {
        let checksum = crc32(&data);
        let offset = archive.len() as u32;
        let size = data.len() as u32;
        push_u32(&mut archive, 0x0403_4b50);
        push_u16(&mut archive, 20);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0x21);
        push_u32(&mut archive, checksum);
        push_u32(&mut archive, size);
        push_u32(&mut archive, size);
        push_u16(&mut archive, name.len() as u16);
        push_u16(&mut archive, 0);
        archive.extend_from_slice(name.as_bytes());
        archive.extend_from_slice(&data);
        central_entries.push(CentralEntry {
            name,
            checksum,
            size,
            offset,
        });
    }
    let central_offset = archive.len() as u32;
    for entry in &central_entries {
        push_u32(&mut archive, 0x0201_4b50);
        push_u16(&mut archive, 20);
        push_u16(&mut archive, 20);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0x21);
        push_u32(&mut archive, entry.checksum);
        push_u32(&mut archive, entry.size);
        push_u32(&mut archive, entry.size);
        push_u16(&mut archive, entry.name.len() as u16);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u16(&mut archive, 0);
        push_u32(&mut archive, 0);
        push_u32(&mut archive, entry.offset);
        archive.extend_from_slice(entry.name.as_bytes());
    }
    let central_size = archive.len() as u32 - central_offset;
    push_u32(&mut archive, 0x0605_4b50);
    push_u16(&mut archive, 0);
    push_u16(&mut archive, 0);
    push_u16(&mut archive, central_entries.len() as u16);
    push_u16(&mut archive, central_entries.len() as u16);
    push_u32(&mut archive, central_size);
    push_u32(&mut archive, central_offset);
    push_u16(&mut archive, 0);
    archive
}

fn crc32(bytes: &[u8]) -> u32 {
    let mut crc = 0xffff_ffffu32;
    for byte in bytes {
        crc ^= u32::from(*byte);
        for _ in 0..8 {
            crc = (crc >> 1) ^ (0xedb8_8320 & (0u32.wrapping_sub(crc & 1)));
        }
    }
    !crc
}

fn push_u16(target: &mut Vec<u8>, value: u16) {
    target.extend_from_slice(&value.to_le_bytes());
}

fn push_u32(target: &mut Vec<u8>, value: u32) {
    target.extend_from_slice(&value.to_le_bytes());
}

fn persistence_error() -> GatewayError {
    GatewayError::new(
        "persistence_unavailable",
        "diagnostic state could not be persisted",
        true,
    )
}
