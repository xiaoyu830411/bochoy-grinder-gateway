use crate::{diagnostics::SecretHistory, models::GatewayError};
use rand::{rngs::OsRng, RngCore};
use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::Write,
    net::{IpAddr, SocketAddr},
    path::{Path, PathBuf},
    sync::Arc,
};
use tokio::sync::RwLock;

#[derive(Debug, Clone)]
enum TokenBacking {
    Memory,
    File(PathBuf),
    Environment,
}

pub struct TokenManager {
    token: Arc<RwLock<String>>,
    backing: TokenBacking,
    secrets: Arc<SecretHistory>,
}

impl TokenManager {
    pub fn in_memory(token: impl Into<String>) -> Self {
        let token = token.into();
        let secrets = Arc::new(SecretHistory::new());
        secrets.add(&token);
        Self {
            token: Arc::new(RwLock::new(token)),
            backing: TokenBacking::Memory,
            secrets,
        }
    }

    pub fn persistent(path: PathBuf, token: String) -> Self {
        let secrets = Arc::new(SecretHistory::new());
        secrets.add(&token);
        Self {
            token: Arc::new(RwLock::new(token)),
            backing: TokenBacking::File(path),
            secrets,
        }
    }

    pub fn environment(token: String) -> Self {
        let secrets = Arc::new(SecretHistory::new());
        secrets.add(&token);
        Self {
            token: Arc::new(RwLock::new(token)),
            backing: TokenBacking::Environment,
            secrets,
        }
    }

    pub fn secret_history(&self) -> Arc<SecretHistory> {
        self.secrets.clone()
    }

    pub async fn current(&self) -> String {
        self.token.read().await.clone()
    }

    pub async fn authorize(&self, authorization: Option<&str>) -> bool {
        let Some(token) = authorization.and_then(|value| value.strip_prefix("Bearer ")) else {
            return false;
        };
        !token.is_empty() && self.token.read().await.as_str() == token
    }

    pub async fn rotate(&self) -> Result<String, GatewayError> {
        let token = generate_token();
        match &self.backing {
            TokenBacking::Memory => {}
            TokenBacking::Environment => {
                return Err(GatewayError::conflict(
                    "operation_conflict",
                    "BOCHOY_GATEWAY_TOKEN is managed outside the service; rotation is disabled",
                ))
            }
            TokenBacking::File(path) => {
                let mut config = LocalConfig::load(path)?;
                config.token = token.clone();
                config.write_existing(path)?;
            }
        }
        self.secrets.add(&token);
        *self.token.write().await = token.clone();
        Ok(token)
    }
}

pub fn generate_token() -> String {
    let mut bytes = [0u8; 32];
    OsRng.fill_bytes(&mut bytes);
    hex::encode(bytes)
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LocalConfig {
    pub base_url: String,
    pub client_id: String,
    pub listen: String,
    pub allow_remote: bool,
    pub database_path: PathBuf,
    pub token: String,
}

pub struct LoadedConfig {
    pub config: LocalConfig,
    pub tokens: Arc<TokenManager>,
}

impl LocalConfig {
    pub fn init(
        path: &Path,
        base_url: String,
        listen: String,
        allow_remote: bool,
    ) -> Result<Self, GatewayError> {
        validate_base_url(&base_url)?;
        validate_listen(&listen, allow_remote)?;
        if path.exists() {
            return Err(GatewayError::invalid(
                "config already exists; choose another path or edit it explicitly",
            ));
        }
        let parent = path.parent().unwrap_or_else(|| Path::new("."));
        fs::create_dir_all(parent).map_err(config_error)?;
        let config = Self {
            base_url,
            client_id: uuid::Uuid::new_v4().to_string(),
            listen,
            allow_remote,
            database_path: parent.join("gateway.sqlite"),
            token: generate_token(),
        };
        let bytes = serde_json::to_vec_pretty(&config).map_err(config_error)?;
        let mut options = fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut file = options.open(path).map_err(config_error)?;
        file.write_all(&bytes).map_err(config_error)?;
        file.sync_all().map_err(config_error)?;
        Ok(config)
    }

    pub fn load(path: &Path) -> Result<Self, GatewayError> {
        let bytes = fs::read(path).map_err(|error| {
            GatewayError::invalid(&format!("cannot read config {}: {error}", path.display()))
        })?;
        let config: Self = serde_json::from_slice(&bytes)
            .map_err(|error| GatewayError::invalid(&format!("invalid config: {error}")))?;
        validate_base_url(&config.base_url)?;
        validate_listen(&config.listen, config.allow_remote)?;
        if config.client_id.is_empty() || config.token.is_empty() {
            return Err(GatewayError::invalid(
                "clientId and token must not be empty",
            ));
        }
        Ok(config)
    }

    pub fn load_runtime(
        path: &Path,
        base_url_override: Option<String>,
    ) -> Result<LoadedConfig, GatewayError> {
        let mut config = Self::load(path)?;
        if let Some(base_url) =
            base_url_override.or_else(|| std::env::var("BOCHOY_GATEWAY_BASE_URL").ok())
        {
            validate_base_url(&base_url)?;
            config.base_url = base_url;
        }
        let tokens = if let Ok(token) = std::env::var("BOCHOY_GATEWAY_TOKEN") {
            if token.is_empty() {
                return Err(GatewayError::invalid(
                    "BOCHOY_GATEWAY_TOKEN must not be empty",
                ));
            }
            Arc::new(TokenManager::environment(token))
        } else {
            Arc::new(TokenManager::persistent(
                path.to_path_buf(),
                config.token.clone(),
            ))
        };
        Ok(LoadedConfig { config, tokens })
    }

    fn write_existing(&self, path: &Path) -> Result<(), GatewayError> {
        let bytes = serde_json::to_vec_pretty(self).map_err(config_error)?;
        let temporary = path.with_extension(format!("{}.tmp", std::process::id()));
        {
            let mut options = fs::OpenOptions::new();
            options.write(true).create(true).truncate(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                options.mode(0o600);
            }
            let mut file = options.open(&temporary).map_err(config_error)?;
            file.write_all(&bytes).map_err(config_error)?;
            file.sync_all().map_err(config_error)?;
        }
        fs::rename(&temporary, path).map_err(config_error)?;
        Ok(())
    }
}

pub fn default_config_path() -> Result<PathBuf, GatewayError> {
    if let Some(path) = std::env::var_os("BOCHOY_GATEWAY_CONFIG") {
        return Ok(PathBuf::from(path));
    }
    #[cfg(windows)]
    let base = std::env::var_os("APPDATA").map(PathBuf::from);
    #[cfg(not(windows))]
    let base = std::env::var_os("HOME")
        .map(PathBuf::from)
        .map(|home| home.join(".config"));
    base.map(|base| base.join("bochoy-gateway").join("config.json"))
        .ok_or_else(|| GatewayError::invalid("cannot determine the per-user config directory"))
}

pub fn validate_listen(listen: &str, allow_remote: bool) -> Result<SocketAddr, GatewayError> {
    let address: SocketAddr = listen
        .parse()
        .map_err(|_| GatewayError::invalid("listen must be an IP socket address"))?;
    let loopback = match address.ip() {
        IpAddr::V4(ip) => ip.is_loopback(),
        IpAddr::V6(ip) => ip.is_loopback(),
    };
    if !loopback && !allow_remote {
        return Err(GatewayError::invalid(
            "non-loopback listen requires explicit --allow-remote; use a trusted LAN or TLS proxy",
        ));
    }
    Ok(address)
}

fn validate_base_url(base_url: &str) -> Result<(), GatewayError> {
    let url = reqwest::Url::parse(base_url)
        .map_err(|_| GatewayError::invalid("baseUrl must be an absolute http/https URL"))?;
    if !matches!(url.scheme(), "http" | "https") || url.host_str().is_none() {
        return Err(GatewayError::invalid(
            "baseUrl must be an absolute http/https URL",
        ));
    }
    Ok(())
}

fn config_error(error: impl std::fmt::Display) -> GatewayError {
    GatewayError::invalid(&format!("config error: {error}"))
}
