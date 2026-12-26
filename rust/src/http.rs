use crate::{
    config::TokenManager,
    diagnostics::DiagnosticsUpdate,
    models::{CreateOperation, GatewayError},
    service::Gateway,
};
use axum::{
    body::{to_bytes, Body},
    extract::{Path, State},
    http::{header, HeaderMap, Method, Request, StatusCode},
    response::{IntoResponse, Response},
    routing::{delete, get, post},
    Json, Router,
};
use serde_json::json;
use std::sync::Arc;

struct HttpState {
    gateway: Arc<Gateway>,
    tokens: Arc<TokenManager>,
}

pub fn router(gateway: Arc<Gateway>, tokens: Arc<TokenManager>) -> Router {
    let state = Arc::new(HttpState { gateway, tokens });
    Router::new()
        .route("/", get(index))
        .route("/ui.js", get(ui_js))
        .route("/ui.css", get(ui_css))
        .route("/health", get(health))
        .route("/v1/status", get(status))
        .route("/v1/operations", post(create_operation))
        .route("/v1/operations/{id}", get(get_operation))
        .route("/v1/binding", delete(delete_binding))
        .route("/v1/credential/rotate", post(rotate_credential))
        .route(
            "/v1/diagnostics",
            get(diagnostics_status).put(update_diagnostics),
        )
        .route("/v1/diagnostics/events", delete(clear_diagnostics))
        .route("/v1/diagnostics/export", get(export_diagnostics))
        .fallback(not_found)
        .with_state(state)
}

async fn index() -> Response {
    static_asset("text/html; charset=utf-8", include_str!("web/index.html"))
}

async fn ui_js() -> Response {
    static_asset("text/javascript; charset=utf-8", include_str!("web/app.js"))
}

async fn ui_css() -> Response {
    static_asset("text/css; charset=utf-8", include_str!("web/app.css"))
}

fn static_asset(content_type: &'static str, body: &'static str) -> Response {
    Response::builder()
        .header(header::CONTENT_TYPE, content_type)
        .header(header::CACHE_CONTROL, "no-store")
        .header("x-content-type-options", "nosniff")
        .header(
            "content-security-policy",
            "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'",
        )
        .body(Body::from(body))
        .expect("static UI response headers are valid")
}

async fn health() -> Json<serde_json::Value> {
    Json(json!({"contractVersion": 1, "state": "running"}))
}

async fn authorized(state: &HttpState, headers: &HeaderMap) -> bool {
    let authorization = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok());
    state.tokens.authorize(authorization).await
}

async fn status(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    match state.gateway.status().await {
        Ok(status) => Json(status).into_response(),
        Err(error) => gateway_error_response(error),
    }
}

async fn create_operation(
    State(state): State<Arc<HttpState>>,
    headers: HeaderMap,
    request: Request<Body>,
) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    let content_type = headers
        .get(header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or("");
    if !content_type
        .split(';')
        .next()
        .map(|value| value.trim().eq_ignore_ascii_case("application/json"))
        .unwrap_or(false)
    {
        return error_response(
            StatusCode::BAD_REQUEST,
            &GatewayError::invalid("operation requests require application/json"),
        );
    }
    let bytes = match to_bytes(request.into_body(), 16 * 1024).await {
        Ok(bytes) => bytes,
        Err(_) => {
            return error_response(
                StatusCode::BAD_REQUEST,
                &GatewayError::invalid("JSON request bodies are limited to 16 KiB"),
            )
        }
    };
    let request = match serde_json::from_slice::<CreateOperation>(&bytes) {
        Ok(request) => request,
        Err(_) => {
            return error_response(
                StatusCode::BAD_REQUEST,
                &GatewayError::invalid("invalid operation JSON"),
            )
        }
    };
    match state.gateway.submit(request).await {
        Ok((operation, created)) => (
            if created {
                StatusCode::ACCEPTED
            } else {
                StatusCode::OK
            },
            Json(operation),
        )
            .into_response(),
        Err(error) => gateway_error_response(error),
    }
}

async fn get_operation(
    State(state): State<Arc<HttpState>>,
    headers: HeaderMap,
    Path(operation_id): Path<String>,
) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    match state.gateway.operation(&operation_id) {
        Ok(Some(operation)) => Json(operation).into_response(),
        Ok(None) => error_response(
            StatusCode::NOT_FOUND,
            &GatewayError::new("not_found", "operation not found", false),
        ),
        Err(error) => gateway_error_response(error),
    }
}

async fn delete_binding(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    match state.gateway.unbind().await {
        Ok(status) => Json(status).into_response(),
        Err(error) => gateway_error_response(error),
    }
}

async fn rotate_credential(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    match state.tokens.rotate().await {
        Ok(token) => Json(json!({"token": token})).into_response(),
        Err(error) => gateway_error_response(error),
    }
}

async fn diagnostics_status(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    diagnostics_response(Json(state.gateway.diagnostics().status()).into_response())
}

async fn update_diagnostics(
    State(state): State<Arc<HttpState>>,
    headers: HeaderMap,
    request: Request<Body>,
) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    let content_type = headers
        .get(header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
        .unwrap_or("");
    if !content_type
        .split(';')
        .next()
        .map(|value| value.trim().eq_ignore_ascii_case("application/json"))
        .unwrap_or(false)
    {
        return error_response(
            StatusCode::BAD_REQUEST,
            &GatewayError::invalid("diagnostics updates require application/json"),
        );
    }
    let bytes = match to_bytes(request.into_body(), 16 * 1024).await {
        Ok(bytes) => bytes,
        Err(_) => {
            return error_response(
                StatusCode::BAD_REQUEST,
                &GatewayError::invalid("JSON request bodies are limited to 16 KiB"),
            )
        }
    };
    let update = match serde_json::from_slice::<DiagnosticsUpdate>(&bytes) {
        Ok(update) => update,
        Err(_) => {
            return error_response(
                StatusCode::BAD_REQUEST,
                &GatewayError::invalid("invalid diagnostics JSON"),
            )
        }
    };
    match state.gateway.diagnostics().set_enabled(update.enabled) {
        Ok(status) => diagnostics_response(Json(status).into_response()),
        Err(error) => gateway_error_response(error),
    }
}

async fn clear_diagnostics(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    diagnostics_response(Json(state.gateway.diagnostics().clear()).into_response())
}

async fn export_diagnostics(State(state): State<Arc<HttpState>>, headers: HeaderMap) -> Response {
    if !authorized(&state, &headers).await {
        return error_response(StatusCode::UNAUTHORIZED, &unauthorized());
    }
    Response::builder()
        .header(header::CONTENT_TYPE, "application/zip")
        .header(header::CACHE_CONTROL, "no-store")
        .header("x-content-type-options", "nosniff")
        .header(
            header::CONTENT_DISPOSITION,
            "attachment; filename=\"bochoy-diagnostics.zip\"",
        )
        .body(Body::from(state.gateway.diagnostics().export()))
        .unwrap_or_else(|_| {
            error_response(
                StatusCode::INTERNAL_SERVER_ERROR,
                &GatewayError::new("internal_error", "diagnostic export failed", false),
            )
        })
}

fn diagnostics_response(mut response: Response) -> Response {
    response.headers_mut().insert(
        header::CACHE_CONTROL,
        header::HeaderValue::from_static("no-store"),
    );
    response.headers_mut().insert(
        "x-content-type-options",
        header::HeaderValue::from_static("nosniff"),
    );
    response
}

async fn not_found(method: Method, uri: axum::http::Uri) -> Response {
    let _ = (method, uri);
    error_response(
        StatusCode::NOT_FOUND,
        &GatewayError::new("not_found", "route not found", false),
    )
}

fn unauthorized() -> GatewayError {
    GatewayError::new("unauthorized", "a valid Bearer token is required", false)
}

fn gateway_error_response(error: GatewayError) -> Response {
    let status = match error.code.as_str() {
        "invalid_request" => StatusCode::BAD_REQUEST,
        "unauthorized" => StatusCode::UNAUTHORIZED,
        "not_found" => StatusCode::NOT_FOUND,
        "request_id_conflict"
        | "operation_conflict"
        | "not_bound"
        | "parameters_not_ready"
        | "stale_parameters"
        | "device_busy" => StatusCode::CONFLICT,
        "persistence_unavailable" => StatusCode::SERVICE_UNAVAILABLE,
        _ => StatusCode::INTERNAL_SERVER_ERROR,
    };
    error_response(status, &error)
}

fn error_response(status: StatusCode, error: &GatewayError) -> Response {
    (status, Json(error)).into_response()
}
