use bochoy_gateway::{
    config::LocalConfig,
    models::{CreateOperation, OperationKind, OperationPhase, OperationState},
    protocol::Parameters,
    store::Repository,
};

fn load_request(sequence: usize) -> CreateOperation {
    CreateOperation {
        client_id: "retention-client".into(),
        client_request_id: format!("load-{sequence}"),
        kind: OperationKind::LoadParameters,
        parameters: Some(Parameters::new(830, 1200, 100).unwrap()),
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    }
}

#[test]
fn repository_retains_latest_hundred_terminal_and_all_active_operations() {
    let repository = Repository::open(":memory:").unwrap();
    let mut ids = Vec::new();
    for sequence in 0..105 {
        let (mut operation, created) = repository.accept(&load_request(sequence)).unwrap();
        assert!(created);
        operation.state = OperationState::Succeeded;
        operation.phase = OperationPhase::Completed;
        operation.completed_at = Some(chrono::Utc::now().to_rfc3339());
        repository.save_operation(&operation).unwrap();
        ids.push(operation.operation_id);
    }
    assert_eq!(repository.operation_count().unwrap(), 100);
    for id in ids.iter().take(5) {
        assert!(repository.operation(id).unwrap().is_none());
    }
    for id in ids.iter().skip(5) {
        assert!(repository.operation(id).unwrap().is_some());
    }

    let (active, _) = repository
        .accept(&CreateOperation {
            client_id: "retention-client".into(),
            client_request_id: "active-recheck".into(),
            kind: OperationKind::Recheck,
            parameters: None,
            parameters_revision: None,
            discovery_operation_id: None,
            candidate_id: None,
            expected_parameters: None,
        })
        .unwrap();
    let (mut terminal, _) = repository.accept(&load_request(105)).unwrap();
    terminal.state = OperationState::Succeeded;
    terminal.phase = OperationPhase::Completed;
    repository.save_operation(&terminal).unwrap();
    assert_eq!(repository.operation_count().unwrap(), 101);
    assert_eq!(
        repository
            .operation(&active.operation_id)
            .unwrap()
            .unwrap()
            .state,
        OperationState::Queued
    );
}

#[tokio::test]
async fn file_token_rotation_is_persistent_and_revokes_the_old_token() {
    let directory = tempfile::tempdir().unwrap();
    let path = directory.path().join("config.json");
    let original = LocalConfig::init(
        &path,
        "http://127.0.0.1:18080".into(),
        "127.0.0.1:18080".into(),
        false,
    )
    .unwrap();
    let loaded = LocalConfig::load_runtime(&path, None).unwrap();
    assert_eq!(loaded.tokens.current().await, original.token);
    assert!(
        loaded
            .tokens
            .authorize(Some(&format!("Bearer {}", original.token)))
            .await
    );

    let rotated = loaded.tokens.rotate().await.unwrap();
    assert_eq!(rotated.len(), 64);
    assert_ne!(rotated, original.token);
    assert!(
        !loaded
            .tokens
            .authorize(Some(&format!("Bearer {}", original.token)))
            .await
    );
    assert!(
        loaded
            .tokens
            .authorize(Some(&format!("Bearer {}", rotated)))
            .await
    );
    assert_eq!(LocalConfig::load(&path).unwrap().token, rotated);
    assert_eq!(
        LocalConfig::load_runtime(&path, None)
            .unwrap()
            .tokens
            .current()
            .await,
        rotated
    );
}
