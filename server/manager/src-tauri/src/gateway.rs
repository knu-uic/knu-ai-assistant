//! Caddy is a managed sidecar. Domain/IP assignment remains outside the manager.
use serde::{Deserialize, Serialize};
use std::{
    fs,
    net::IpAddr,
    path::{Path, PathBuf},
};

#[derive(Clone, Debug, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct GatewayConfig {
    pub binary_path: PathBuf,
    pub hosts: Vec<String>,
    pub https_port: u16,
    pub internal_tls: bool,
    #[serde(default)]
    pub auto_hosts: bool,
}
impl GatewayConfig {
    pub fn validate(&self) -> Result<(), String> {
        if !self.binary_path.is_absolute() || !self.binary_path.is_file() {
            return Err(
                "Caddy 실행 파일을 찾을 수 없습니다. HTTPS 연결 설정을 다시 준비하세요.".into(),
            );
        }
        if self.https_port == 0 || self.hosts.is_empty() {
            return Err("HTTPS 포트와 서버 IP/도메인이 필요합니다.".into());
        }
        for host in &self.hosts {
            if host.parse::<IpAddr>().is_err()
                && !(host.len() <= 253
                    && host.split('.').all(|label| {
                        !label.is_empty()
                            && label.len() <= 63
                            && !label.starts_with('-')
                            && !label.ends_with('-')
                            && label
                                .bytes()
                                .all(|b| b.is_ascii_alphanumeric() || b == b'-')
                    }))
            {
                return Err("Caddy 서버 IP/도메인 형식을 확인하세요.".into());
            }
        }
        Ok(())
    }
    pub fn urls(&self) -> Vec<String> {
        self.hosts
            .iter()
            .map(|h| {
                let host = if h.contains(':') {
                    format!("[{h}]")
                } else {
                    h.clone()
                };
                if self.https_port == 443 {
                    format!("https://{host}")
                } else {
                    format!("https://{host}:{}", self.https_port)
                }
            })
            .collect()
    }
    pub fn caddyfile(&self, data_root: &Path, api_port: u16) -> Result<String, String> {
        self.validate()?;
        if self.https_port == api_port {
            return Err("HTTPS 포트와 내부 API 포트는 달라야 합니다.".into());
        }
        let storage = serde_json::to_string(&data_root.join("caddy").display().to_string())
            .map_err(|e| e.to_string())?;
        let tls = if self.internal_tls {
            "tls internal"
        } else {
            ""
        };
        Ok(format!(
            r#"{{
    admin off
    persist_config off
    auto_https disable_redirects
    skip_install_trust
    storage file_system {{
        root {storage}
    }}
}}
{} {{
    {tls}
    @admin path /api/admin /api/admin/*
    respond @admin 403
    reverse_proxy 127.0.0.1:{api_port} {{
        flush_interval -1
        header_up X-KNU-Gateway 1
        header_up X-Forwarded-For {{http.request.remote.host}}
        header_up X-Forwarded-Proto https
    }}
}}
"#,
            self.urls().join(", ")
        ))
    }
}
/// Build the first configuration without network requests or installer commands.
/// Existing operator host/issuer/port choices survive application updates.
pub fn initialize(
    data_root: &Path,
    binary: &Path,
    detected_hosts: Vec<String>,
) -> Result<GatewayConfig, String> {
    let path = data_root.join("config/gateway.json");
    let mut config = if path.exists() {
        serde_json::from_slice::<GatewayConfig>(&fs::read(&path).map_err(|e| e.to_string())?)
            .map_err(|e| format!("Caddy 설정 오류: {e}"))?
    } else {
        GatewayConfig {
            binary_path: binary.to_path_buf(),
            hosts: if detected_hosts.is_empty() {
                vec!["127.0.0.1".into()]
            } else {
                detected_hosts.clone()
            },
            https_port: 8443,
            internal_tls: true,
            auto_hosts: true,
        }
    };
    if config.auto_hosts {
        config.hosts = if detected_hosts.is_empty() {
            vec!["127.0.0.1".into()]
        } else {
            detected_hosts
        };
    }
    // Applications can be moved or replaced; never retain an old installation path.
    config.binary_path = binary.to_path_buf();
    config.validate()?;
    let original = fs::read(&path).ok();
    let bytes = serde_json::to_vec_pretty(&config).map_err(|e| e.to_string())?;
    if original.as_deref() != Some(bytes.as_slice()) {
        fs::create_dir_all(path.parent().unwrap()).map_err(|e| e.to_string())?;
        let temporary = path.with_extension("json.tmp");
        fs::write(&temporary, bytes).map_err(|e| e.to_string())?;
        fs::rename(temporary, &path).map_err(|e| e.to_string())?;
    }
    Ok(config)
}

pub fn refresh_auto_hosts(data_root: &Path) -> Result<bool, String> {
    if let Some(config) = load(data_root)? {
        if config.auto_hosts {
            let hosts = detected_hosts();
            let before = config.hosts.clone();
            let updated = initialize(data_root, &config.binary_path, hosts)?;
            return Ok(before != updated.hosts);
        }
    }
    Ok(false)
}

pub fn detected_hosts() -> Vec<String> {
    let mut hosts = Vec::new();
    // OS route lookup only: UDP connect chooses a local source without sending packets.
    // The CGNAT route includes VPN interfaces when present; the second covers LAN.
    for target in ["100.100.100.100:80", "192.0.2.1:80"] {
        let Ok(socket) = std::net::UdpSocket::bind("0.0.0.0:0") else {
            continue;
        };
        if socket.connect(target).is_err() {
            continue;
        }
        if let Ok(std::net::SocketAddr::V4(address)) = socket.local_addr() {
            let ip = address.ip();
            if !ip.is_loopback() && !ip.is_unspecified() {
                let host = ip.to_string();
                if !hosts.contains(&host) {
                    hosts.push(host);
                }
            }
        }
    }
    hosts
}

pub fn load(data_root: &Path) -> Result<Option<GatewayConfig>, String> {
    let path = data_root.join("config/gateway.json");
    if !path.exists() {
        return Ok(None);
    }
    let config: GatewayConfig = serde_json::from_slice(&fs::read(path).map_err(|e| e.to_string())?)
        .map_err(|e| format!("Caddy 설정 오류: {e}"))?;
    config.validate()?;
    Ok(Some(config))
}
pub fn write_config(
    config: &GatewayConfig,
    data_root: &Path,
    api_port: u16,
) -> Result<PathBuf, String> {
    let path = data_root.join("config/Caddyfile");
    fs::create_dir_all(path.parent().unwrap()).map_err(|e| e.to_string())?;
    fs::write(&path, config.caddyfile(data_root, api_port)?).map_err(|e| e.to_string())?;
    Ok(path)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn first_run_and_relocated_bundle_need_no_installer_or_download() {
        let root =
            std::env::temp_dir().join(format!("knu-first-gateway-{}", rand::random::<u64>()));
        let binary = std::env::current_exe().unwrap();
        let first = initialize(&root, &binary, vec!["100.88.1.2".into()]).unwrap();
        assert_eq!(first.urls(), vec!["https://100.88.1.2:8443"]);
        assert!(first.internal_tls);
        let refreshed = initialize(&root, &binary, vec!["192.168.1.20".into()]).unwrap();
        assert_eq!(refreshed.urls(), vec!["https://192.168.1.20:8443"]);
        // Simulate an update/move, with an old binary path that no longer exists.
        let mut operator = first;
        operator.binary_path = root.join("old-install/caddy");
        operator.hosts = vec!["knu.example.com".into()];
        operator.https_port = 443;
        operator.internal_tls = false;
        operator.auto_hosts = false;
        fs::write(
            root.join("config/gateway.json"),
            serde_json::to_vec(&operator).unwrap(),
        )
        .unwrap();
        let updated = initialize(&root, &binary, vec!["192.168.1.50".into()]).unwrap();
        assert_eq!(updated.binary_path, binary);
        assert_eq!(updated.urls(), vec!["https://knu.example.com"]);
        assert!(!updated.internal_tls);
        assert!(initialize(&root, &root.join("missing/caddy"), vec![]).is_err());
        assert_eq!(load(&root).unwrap().unwrap().hosts, vec!["knu.example.com"]);
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn offline_first_start_still_has_a_local_https_endpoint() {
        let root =
            std::env::temp_dir().join(format!("knu-offline-gateway-{}", rand::random::<u64>()));
        let config = initialize(&root, &std::env::current_exe().unwrap(), vec![]).unwrap();
        assert_eq!(config.urls(), vec!["https://127.0.0.1:8443"]);
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn configuration_limits_admin_and_keeps_streams_unbuffered() {
        let c = GatewayConfig {
            binary_path: std::env::current_exe().unwrap(),
            hosts: vec!["100.88.1.2".into()],
            https_port: 8443,
            internal_tls: true,
            auto_hosts: false,
        };
        let value = c.caddyfile(Path::new("/tmp/knu data"), 8000).unwrap();
        assert!(value.contains("https://100.88.1.2:8443"));
        assert!(value.contains("tls internal"));
        assert!(value.contains("respond @admin 403"));
        assert!(value.contains("flush_interval -1"));
        assert!(value.contains("header_up X-KNU-Gateway 1"));
        assert!(c.caddyfile(Path::new("/tmp/data"), 8443).is_err());
        let mut public = c.clone();
        public.internal_tls = false;
        public.https_port = 443;
        public.hosts = vec!["knu.example.com".into()];
        assert_eq!(public.urls(), vec!["https://knu.example.com"]);
        assert!(!public
            .caddyfile(Path::new("/tmp/data"), 8000)
            .unwrap()
            .contains("tls internal"));
        for host in ["bad\nrespond / 200", "a/b", "a:443", "-bad.example"] {
            let mut bad = c.clone();
            bad.hosts = vec![host.into()];
            assert!(bad.validate().is_err());
        }
    }
}
