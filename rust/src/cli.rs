use crate::{
    config::{default_config_path, LocalConfig},
    diagnostics::DiagnosticsStatus,
    models::{CreateOperation, GatewayError, Operation, OperationKind, OperationState, Status},
    protocol::Parameters,
};
use clap::{Args, Parser, Subcommand};
use serde::{de::DeserializeOwned, Serialize};
use serde_json::{json, Value};
use std::{
    io::Write,
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};

#[derive(Parser)]
#[command(
    name = "bochoy-gateway",
    version,
    about = "Single-device CRYSTAL gateway and HTTP client"
)]
struct Cli {
    #[arg(long, global = true)]
    config: Option<PathBuf>,
    #[arg(long, global = true)]
    base_url: Option<String>,
    #[arg(long, global = true)]
    json: bool,
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand)]
enum Command {
    Config {
        #[command(subcommand)]
        command: ConfigCommand,
    },
    Serve {
        #[arg(long)]
        listen: Option<String>,
        #[arg(long)]
        allow_remote: bool,
    },
    Devices {
        #[command(subcommand)]
        command: DevicesCommand,
    },
    Status,
    Load {
        #[arg(long)]
        grind: u16,
        #[arg(long)]
        motor: u16,
        #[arg(long)]
        feed: u16,
        #[command(flatten)]
        wait: WaitOption,
    },
    Start {
        #[arg(long)]
        parameters_revision: String,
        #[command(flatten)]
        wait: WaitOption,
    },
    Stop {
        #[command(flatten)]
        wait: WaitOption,
    },
    Recheck {
        #[arg(long, requires_all = ["motor", "feed"])]
        grind: Option<u16>,
        #[arg(long, requires_all = ["grind", "feed"])]
        motor: Option<u16>,
        #[arg(long, requires_all = ["grind", "motor"])]
        feed: Option<u16>,
        #[command(flatten)]
        wait: WaitOption,
    },
    Operation {
        operation_id: String,
        #[command(flatten)]
        wait: WaitOption,
    },
    Token {
        #[command(subcommand)]
        command: TokenCommand,
    },
    Diagnostics {
        #[command(subcommand)]
        command: DiagnosticsCommand,
    },
}

#[derive(Subcommand)]
enum ConfigCommand {
    Init {
        #[arg(long)]
        listen: Option<String>,
        #[arg(long)]
        allow_remote: bool,
    },
}

#[derive(Subcommand)]
enum DevicesCommand {
    Scan {
        #[command(flatten)]
        wait: WaitOption,
    },
    Select {
        #[arg(long)]
        discovery: String,
        #[arg(long)]
        candidate: String,
        #[command(flatten)]
        wait: WaitOption,
    },
    Show,
}

#[derive(Subcommand)]
enum TokenCommand {
    Rotate,
}

#[derive(Subcommand)]
enum DiagnosticsCommand {
    Status,
    Enable,
    Disable,
    Export {
        #[arg(long)]
        output: PathBuf,
    },
    Clear {
        #[arg(long)]
        yes: bool,
    },
}

#[derive(Args, Clone, Copy)]
struct WaitOption {
    #[arg(long, num_args = 0..=1, default_missing_value = "60", value_name = "SECONDS")]
    wait: Option<u64>,
}

pub async fn run() -> i32 {
    let cli = match Cli::try_parse() {
        Ok(cli) => cli,
        Err(error) => {
            let help = matches!(
                error.kind(),
                clap::error::ErrorKind::DisplayHelp | clap::error::ErrorKind::DisplayVersion
            );
            let _ = error.print();
            return if help { 0 } else { 2 };
        }
    };
    let path = match cli
        .config
        .clone()
        .map(Ok)
        .unwrap_or_else(default_config_path)
    {
        Ok(path) => path,
        Err(error) => return output_error(error, 2),
    };
    if let Command::Config {
        command: ConfigCommand::Init {
            listen,
            allow_remote,
        },
    } = cli.command
    {
        let config = LocalConfig::init(
            &path,
            cli.base_url
                .unwrap_or_else(|| "http://127.0.0.1:18080".into()),
            listen.unwrap_or_else(|| "127.0.0.1:18080".into()),
            allow_remote,
        );
        return match config {
            Ok(config) => output_value(
                &json!({
                    "configPath": path,
                    "baseUrl": config.base_url,
                    "clientId": config.client_id,
                }),
                0,
            ),
            Err(error) => output_error(error, 2),
        };
    }
    if let Command::Serve {
        listen,
        allow_remote,
    } = cli.command
    {
        let mut loaded = match LocalConfig::load_runtime(&path, cli.base_url) {
            Ok(config) => config,
            Err(error) => return output_error(error, 2),
        };
        if let Some(listen) = listen {
            loaded.config.listen = listen;
        }
        if allow_remote {
            loaded.config.allow_remote = true;
        }
        if let Err(error) =
            crate::config::validate_listen(&loaded.config.listen, loaded.config.allow_remote)
        {
            return output_error(error, 2);
        }
        let transport = match crate::ble::BtleTransport::new().await {
            Ok(transport) => Arc::new(transport),
            Err(_) => {
                return output_error(
                    GatewayError::new("device_unreachable", "Bluetooth is unavailable", true),
                    5,
                )
            }
        };
        return match crate::runtime::serve_with_transport(
            loaded.config,
            loaded.tokens,
            transport,
            async {
                let _ = tokio::signal::ctrl_c().await;
            },
        )
        .await
        {
            Ok(()) => 0,
            Err(error) => output_error(error, 2),
        };
    }

    let loaded = match LocalConfig::load_runtime(&path, cli.base_url) {
        Ok(config) => config,
        Err(error) => return output_error(error, 2),
    };
    let client = GatewayClient {
        base_url: loaded.config.base_url.trim_end_matches('/').to_string(),
        client_id: loaded.config.client_id,
        token: loaded.tokens.current().await,
        http: match reqwest::Client::builder()
            .timeout(Duration::from_secs(10))
            .build()
        {
            Ok(client) => client,
            Err(error) => {
                return output_error(
                    GatewayError::invalid(&format!("cannot build HTTP client: {error}")),
                    2,
                )
            }
        },
    };
    let base_request = |kind| CreateOperation {
        client_id: client.client_id.clone(),
        client_request_id: uuid::Uuid::new_v4().to_string(),
        kind,
        parameters: None,
        parameters_revision: None,
        discovery_operation_id: None,
        candidate_id: None,
        expected_parameters: None,
    };
    match cli.command {
        Command::Status => match client.get::<Status>("/v1/status").await {
            Ok(status) => output_value(&status, 0),
            Err(failure) => failure.finish(),
        },
        Command::Devices { command } => match command {
            DevicesCommand::Show => match client.get::<Status>("/v1/status").await {
                Ok(status) => output_value(&status, 0),
                Err(failure) => failure.finish(),
            },
            DevicesCommand::Scan { wait } => {
                execute_operation(&client, base_request(OperationKind::Discover), wait).await
            }
            DevicesCommand::Select {
                discovery,
                candidate,
                wait,
            } => {
                let mut request = base_request(OperationKind::Bind);
                request.discovery_operation_id = Some(discovery);
                request.candidate_id = Some(candidate);
                execute_operation(&client, request, wait).await
            }
        },
        Command::Load {
            grind,
            motor,
            feed,
            wait,
        } => {
            let mut request = base_request(OperationKind::LoadParameters);
            match Parameters::new(grind, motor, feed) {
                Ok(parameters) => request.parameters = Some(parameters),
                Err(error) => return output_error(GatewayError::invalid(&error.to_string()), 2),
            }
            execute_operation(&client, request, wait).await
        }
        Command::Start {
            parameters_revision,
            wait,
        } => {
            let mut request = base_request(OperationKind::SmartStart);
            request.parameters_revision = Some(parameters_revision);
            execute_operation(&client, request, wait).await
        }
        Command::Stop { wait } => {
            execute_operation(&client, base_request(OperationKind::Stop), wait).await
        }
        Command::Recheck {
            grind,
            motor,
            feed,
            wait,
        } => {
            let mut request = base_request(OperationKind::Recheck);
            if let (Some(grind), Some(motor), Some(feed)) = (grind, motor, feed) {
                match Parameters::new(grind, motor, feed) {
                    Ok(parameters) => request.expected_parameters = Some(parameters),
                    Err(error) => {
                        return output_error(GatewayError::invalid(&error.to_string()), 2)
                    }
                }
            }
            execute_operation(&client, request, wait).await
        }
        Command::Operation { operation_id, wait } => {
            match client
                .get::<Operation>(&format!("/v1/operations/{operation_id}"))
                .await
            {
                Ok(operation) => wait_and_output(&client, operation, wait).await,
                Err(failure) => failure.finish(),
            }
        }
        Command::Diagnostics { command } => match command {
            DiagnosticsCommand::Status => {
                match client.get::<DiagnosticsStatus>("/v1/diagnostics").await {
                    Ok(status) => output_value(&status, 0),
                    Err(failure) => failure.finish(),
                }
            }
            command @ (DiagnosticsCommand::Enable | DiagnosticsCommand::Disable) => {
                let enabled = matches!(command, DiagnosticsCommand::Enable);
                match client.update_diagnostics("/v1/diagnostics", enabled).await {
                    Ok(status) => output_value(&status, 0),
                    Err(failure) => failure.finish(),
                }
            }
            DiagnosticsCommand::Clear { yes } => {
                if !yes {
                    return output_error(
                        GatewayError::invalid("diagnostics clear requires explicit --yes"),
                        2,
                    );
                }
                match client.delete_diagnostics().await {
                    Ok(status) => output_value(&status, 0),
                    Err(failure) => failure.finish(),
                }
            }
            DiagnosticsCommand::Export { output } => {
                if output.exists() {
                    return output_error(
                        GatewayError::invalid("diagnostics export target already exists"),
                        2,
                    );
                }
                match client.export_diagnostics().await {
                    Ok(bytes) => match write_new_export(&output, &bytes) {
                        Ok(()) => output_value(&json!({"output": output, "bytes": bytes.len()}), 0),
                        Err(error) => output_error(error, 2),
                    },
                    Err(failure) => failure.finish(),
                }
            }
        },
        Command::Token {
            command: TokenCommand::Rotate,
        } => match client.post_empty("/v1/credential/rotate").await {
            Ok(token) => output_value(&token, 0),
            Err(failure) => failure.finish(),
        },
        Command::Config { .. } | Command::Serve { .. } => unreachable!(),
    }
}

struct GatewayClient {
    base_url: String,
    client_id: String,
    token: String,
    http: reqwest::Client,
}

struct ClientFailure {
    exit_code: i32,
    value: Value,
}

impl ClientFailure {
    fn finish(self) -> i32 {
        output_value(&self.value, self.exit_code)
    }
}

impl GatewayClient {
    async fn get<T: DeserializeOwned>(&self, path: &str) -> Result<T, ClientFailure> {
        self.send(self.http.get(self.url(path))).await
    }

    async fn post_empty(&self, path: &str) -> Result<Value, ClientFailure> {
        self.send(self.http.post(self.url(path))).await
    }

    async fn update_diagnostics(
        &self,
        path: &str,
        enabled: bool,
    ) -> Result<DiagnosticsStatus, ClientFailure> {
        self.send(
            self.http
                .put(self.url(path))
                .json(&json!({"enabled": enabled})),
        )
        .await
    }

    async fn delete_diagnostics(&self) -> Result<DiagnosticsStatus, ClientFailure> {
        self.send(self.http.delete(self.url("/v1/diagnostics/events")))
            .await
    }

    async fn export_diagnostics(&self) -> Result<Vec<u8>, ClientFailure> {
        self.send_bytes(self.http.get(self.url("/v1/diagnostics/export")))
            .await
    }

    async fn create(&self, request: &CreateOperation) -> Result<Operation, ClientFailure> {
        self.send(self.http.post(self.url("/v1/operations")).json(request))
            .await
    }

    fn url(&self, path: &str) -> String {
        format!("{}{}", self.base_url, path)
    }

    async fn send<T: DeserializeOwned>(
        &self,
        request: reqwest::RequestBuilder,
    ) -> Result<T, ClientFailure> {
        let bytes = self.send_bytes(request).await?;
        serde_json::from_slice(&bytes).map_err(|_| ClientFailure {
            exit_code: 2,
            value: json!({"code":"invalid_request","message":"gateway response is missing required fields","retryable":false}),
        })
    }

    async fn send_bytes(&self, request: reqwest::RequestBuilder) -> Result<Vec<u8>, ClientFailure> {
        let response = match request.bearer_auth(&self.token).send().await {
            Ok(response) => response,
            Err(_) => {
                return Err(ClientFailure {
                    exit_code: 5,
                    value: serde_json::to_value(GatewayError::new(
                        "device_unreachable",
                        "the gateway HTTP service is unavailable",
                        true,
                    ))
                    .unwrap(),
                })
            }
        };
        let status = response.status();
        let bytes = response.bytes().await.map_err(|_| ClientFailure {
            exit_code: 5,
            value: json!({"code":"device_unreachable","message":"failed to read gateway response","retryable":true}),
        })?;
        if !status.is_success() {
            let value: Value = serde_json::from_slice(&bytes).unwrap_or_else(|_| {
                json!({"code":"internal_error","message":"gateway returned a non-JSON error","retryable":false})
            });
            let code = value["code"].as_str().unwrap_or("internal_error");
            let exit_code = match status.as_u16() {
                401 => 3,
                409 => 4,
                400 => 2,
                404 if code == "not_found" => 6,
                _ => 6,
            };
            return Err(ClientFailure { exit_code, value });
        }
        Ok(bytes.to_vec())
    }
}

async fn execute_operation(
    client: &GatewayClient,
    request: CreateOperation,
    wait: WaitOption,
) -> i32 {
    match client.create(&request).await {
        Ok(operation) => wait_and_output(client, operation, wait).await,
        Err(failure) => failure.finish(),
    }
}

async fn wait_and_output(
    client: &GatewayClient,
    mut operation: Operation,
    wait: WaitOption,
) -> i32 {
    if let Some(seconds) = wait.wait {
        let deadline = tokio::time::Instant::now() + Duration::from_secs(seconds);
        loop {
            if operation.state.is_terminal() {
                break;
            }
            if tokio::time::Instant::now() >= deadline {
                eprintln!(
                    "wait timed out; operation {} remains accepted and was not cancelled",
                    operation.operation_id
                );
                return output_value(&operation, 7);
            }
            tokio::time::sleep(
                Duration::from_millis(500).min(deadline - tokio::time::Instant::now()),
            )
            .await;
            match client
                .get::<Operation>(&format!("/v1/operations/{}", operation.operation_id))
                .await
            {
                Ok(updated) => operation = updated,
                Err(failure) => return failure.finish(),
            }
        }
    }
    let exit = if matches!(
        operation.state,
        OperationState::Queued | OperationState::Running | OperationState::Succeeded
    ) {
        0
    } else {
        6
    };
    output_value(&operation, exit)
}

fn write_new_export(output: &Path, bytes: &[u8]) -> Result<(), GatewayError> {
    let parent = output.parent().unwrap_or_else(|| Path::new("."));
    let name = output
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| GatewayError::invalid("diagnostics export requires a file name"))?;
    let temporary = parent.join(format!(
        ".{name}.{}.{}.tmp",
        std::process::id(),
        uuid::Uuid::new_v4()
    ));
    let result = (|| {
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(&temporary).map_err(|_| {
            GatewayError::invalid("cannot create the private export temporary file")
        })?;
        file.write_all(bytes)
            .and_then(|()| file.sync_all())
            .map_err(|_| GatewayError::invalid("cannot write and sync the diagnostics export"))?;
        drop(file);
        std::fs::hard_link(&temporary, output).map_err(|_| {
            GatewayError::invalid("diagnostics export target already exists or cannot be committed")
        })
    })();
    let _ = std::fs::remove_file(&temporary);
    result
}

fn output_value(value: &impl Serialize, exit_code: i32) -> i32 {
    match serde_json::to_string(value) {
        Ok(json) => {
            println!("{json}");
            exit_code
        }
        Err(_) => 2,
    }
}

fn output_error(error: GatewayError, exit_code: i32) -> i32 {
    output_value(&error, exit_code)
}
