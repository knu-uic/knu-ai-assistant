use serde::{Deserialize, Serialize};
use std::{
    fs,
    net::{SocketAddr, TcpListener, TcpStream},
    path::Path,
};

#[derive(Clone, Debug, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct NetworkSettings {
    pub port: u16,
}
impl Default for NetworkSettings {
    fn default() -> Self {
        Self { port: 8000 }
    }
}
impl NetworkSettings {
    pub fn validate(&mut self) -> Result<(), String> {
        if self.port < 1024 {
            return Err("포트는 1024~65535 사이로 입력하세요.".into());
        }
        Ok(())
    }
    pub fn local_url(&self) -> String {
        format!("http://127.0.0.1:{}", self.port)
    }
    pub fn api_args(&self) -> Vec<String> {
        #[allow(unused_mut)]
        let mut args = vec![
            "-m".into(),
            "uvicorn".into(),
            "api.main:app".into(),
            "--host".into(),
            "127.0.0.1".into(),
            "--port".into(),
            self.port.to_string(),
            "--no-proxy-headers".into(),
        ];
        #[cfg(target_os = "windows")]
        args.extend(["--loop".into(), "winloop:new_event_loop".into()]);
        args
    }
}
pub fn load(path: &Path, fallback_port: u16) -> Result<NetworkSettings, String> {
    if !path.exists() {
        return Ok(NetworkSettings {
            port: fallback_port,
            ..NetworkSettings::default()
        });
    }
    let mut settings: NetworkSettings =
        serde_json::from_slice(&fs::read(path).map_err(|e| e.to_string())?)
            .map_err(|e| format!("네트워크 설정을 읽지 못했습니다: {e}"))?;
    settings.validate()?;
    Ok(settings)
}
pub fn save(path: &Path, settings: &NetworkSettings) -> Result<(), String> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let temp = path.with_extension("json.tmp");
    fs::write(
        &temp,
        serde_json::to_vec_pretty(settings).map_err(|e| e.to_string())?,
    )
    .map_err(|e| e.to_string())?;
    fs::rename(temp, path).map_err(|e| e.to_string())
}
pub fn port_available(settings: &NetworkSettings) -> bool {
    TcpStream::connect_timeout(
        &SocketAddr::from(([127, 0, 0, 1], settings.port)),
        std::time::Duration::from_millis(100),
    )
    .is_err()
        && TcpListener::bind(("127.0.0.1", settings.port)).is_ok()
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn settings_only_keep_internal_port() {
        let dir = std::env::temp_dir().join(format!("knu-network-{}", rand::random::<u64>()));
        let path = dir.join("network.json");
        let s = load(&path, 8012).unwrap();
        assert_eq!(s.local_url(), "http://127.0.0.1:8012");
        assert_eq!(
            serde_json::to_value(&s).unwrap(),
            serde_json::json!({"port":8012})
        );
        save(&path, &s).unwrap();
        assert_eq!(load(&path, 8000).unwrap(), s);
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn api_is_local_without_implicit_proxy_trust() {
        let s = NetworkSettings::default();
        let args = s.api_args();
        assert!(args.windows(2).any(|v| v == ["--host", "127.0.0.1"]));
        assert!(args.contains(&"--no-proxy-headers".to_string()));
        assert!(!args.iter().any(|s| s.starts_with("--ssl")));
        assert!(NetworkSettings { port: 80 }.validate().is_err());
    }
}
