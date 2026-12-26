use crate::{
    config::{validate_listen, LocalConfig, TokenManager},
    device::BleTransport,
    diagnostics::{DiagnosticStore, SystemClock},
    http::router,
    models::GatewayError,
    service::Gateway,
    store::Repository,
};
use std::{future::Future, sync::Arc};

/// Binds the HTTP socket before opening recovery state or starting the device executor.
pub async fn serve_with_transport<F>(
    config: LocalConfig,
    tokens: Arc<TokenManager>,
    transport: Arc<dyn BleTransport>,
    shutdown: F,
) -> Result<(), GatewayError>
where
    F: Future<Output = ()> + Send + 'static,
{
    let address = validate_listen(&config.listen, config.allow_remote)?;
    let listener = tokio::net::TcpListener::bind(address)
        .await
        .map_err(|error| GatewayError::invalid(&format!("cannot listen on {address}: {error}")))?;
    let repository = Arc::new(Repository::open(&config.database_path)?);
    let diagnostics_directory = config
        .database_path
        .parent()
        .unwrap_or_else(|| std::path::Path::new("."))
        .join("diagnostics");
    let diagnostics = DiagnosticStore::open(
        &diagnostics_directory,
        Arc::new(SystemClock),
        tokens.secret_history(),
    )?;
    let gateway = Arc::new(Gateway::new_with_diagnostics(
        repository,
        transport,
        diagnostics,
    )?);
    gateway.start();
    let serving = axum::serve(listener, router(gateway.clone(), tokens))
        .with_graceful_shutdown(shutdown)
        .await
        .map_err(|error| GatewayError::new("internal_error", &error.to_string(), false));
    let released = gateway.shutdown().await;
    match (serving, released) {
        (Err(error), _) => Err(error),
        (Ok(()), released) => released,
    }
}
