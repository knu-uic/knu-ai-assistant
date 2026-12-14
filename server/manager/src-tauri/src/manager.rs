use rand::{distributions::Alphanumeric, Rng};
use serde::{Deserialize, Serialize};
use std::{
    collections::VecDeque,
    env, fs,
    io::{BufRead, BufReader},
    net::{SocketAddr, TcpStream},
    path::{Path, PathBuf},
    process::{Child, Command, Output, Stdio},
    sync::{Arc, Mutex},
    thread,
    time::{Duration, Instant},
};
use tauri::{AppHandle, Manager};

use crate::network::{self, NetworkSettings};
use crate::gateway;
use crate::managed_office::{ManagedOffice, OfficeSetup};
use crate::standalone::{stop_child as stop_embedded_child, EmbeddedProcesses, StandaloneRuntime};

const MAX_LOGS: usize = 1200;
const DEVELOPMENT_API_PORT: u16 = 8000;

struct Processes {
    gateway: Option<Child>,
    api: Option<Child>,
    worker: Option<Child>,
    postgres: Option<Child>,
    redis: Option<Child>,
}

#[derive(Deserialize, Serialize, Default)]
struct ManagedProcessIds {
    gateway: Option<u32>,
    api: Option<u32>,
    worker: Option<u32>,
    postgres: Option<u32>,
    redis: Option<u32>,
}

impl ManagedProcessIds {
    fn from_processes(processes: &Processes) -> Self {
        Self {
            gateway: processes.gateway.as_ref().map(Child::id),
            api: processes.api.as_ref().map(Child::id),
            worker: processes.worker.as_ref().map(Child::id),
            postgres: processes.postgres.as_ref().map(Child::id),
            redis: processes.redis.as_ref().map(Child::id),
        }
    }

    fn is_empty(&self) -> bool {
        self.gateway.is_none() && self.api.is_none()
            && self.worker.is_none()
            && self.postgres.is_none()
            && self.redis.is_none()
    }
}

#[derive(Clone, Copy, Default, Serialize, PartialEq, Eq)]
#[serde(rename_all="lowercase")]
pub enum ServerOperation { #[default] Idle, Starting, Stopping }
#[derive(Default)]
struct Lifecycle {
    operation: ServerOperation,
    message: String,
    error: Option<String>,
    last_processes: (bool,bool,bool,bool),
}
fn lifecycle_stage(state:&ManagerState,message:&str) {
    if let Ok(mut lifecycle)=state.lifecycle.lock(){
        if lifecycle.operation!=ServerOperation::Idle{lifecycle.message=message.into();}
    }
}

pub struct ManagerState {
    lifecycle: Mutex<Lifecycle>,
    processes: Mutex<Processes>,
    logs: Arc<Mutex<VecDeque<String>>>,
    admin_token: String,
    root: PathBuf,
    python: PathBuf,
    runtime_settings_path: PathBuf,
    data_root: PathBuf,
    standalone: Option<StandaloneRuntime>,
    standalone_error: Option<String>,
    native_development: bool,
    managed_office: Option<ManagedOffice>,
    transfer_active: Mutex<bool>,
}

#[derive(Serialize)]
pub struct RuntimeStatus {
    operation: ServerOperation,
    operation_message: String,
    operation_error: Option<String>,
    office_setup: Option<OfficeSetup>,
    model_setup: Option<ModelSetup>,
    running: bool,
    api_running: bool,
    worker_running: bool,
    url: String,
    admin_token: String,
    server_root: String,
    python_path: String,
    logs: Vec<String>,
    deployment_mode: String,
    data_root: String,
    database_running: bool,
    redis_running: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum ModelSetup {
    FirstLaunch,
    Available,
}

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NoticeTransferResult {
    path: String,
    #[serde(default)]
    safety_backup: Option<String>,
    notices: u64,
    assets: u64,
    chunks: u64,
    datasets: u64,
}

fn find_repo_root() -> PathBuf {
    if let Ok(value) = env::var("KNU_SERVER_ROOT") {
        return PathBuf::from(value);
    }
    let current = env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
    repo_root_from(&current).unwrap_or(current)
}

fn repo_root_from(start: &Path) -> Option<PathBuf> {
    start
        .ancestors()
        .find(|path| path.join("server/api/api/main.py").is_file())
        .map(Path::to_path_buf)
}

fn python_for(root: &Path, packaged: bool) -> PathBuf {
    if let Ok(value) = env::var("KNU_PYTHON_PATH") {
        return PathBuf::from(value);
    }
    #[cfg(target_os = "windows")]
    let candidate = root.join(if packaged {
        ".knu-runtime/python.exe"
    } else {
        ".venv/Scripts/python.exe"
    });
    #[cfg(not(target_os = "windows"))]
    let candidate = root.join(if packaged {
        ".knu-runtime/bin/python"
    } else {
        ".venv/bin/python"
    });
    if candidate.exists() {
        candidate
    } else {
        PathBuf::from("python3")
    }
}

fn push_log(logs: &Arc<Mutex<VecDeque<String>>>, line: String) {
    if let Ok(mut values) = logs.lock() {
        if values.len() >= MAX_LOGS {
            values.pop_front();
        }
        values.push_back(line);
    }
}

fn pipe_output(child: &mut Child, name: &'static str, logs: Arc<Mutex<VecDeque<String>>>) {
    if let Some(output) = child.stdout.take() {
        let logs = logs.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(output).lines().map_while(Result::ok) {
                push_log(&logs, format!("[{name}] {line}"));
            }
        });
    }
    if let Some(output) = child.stderr.take() {
        std::thread::spawn(move || {
            for line in BufReader::new(output).lines().map_while(Result::ok) {
                push_log(&logs, format!("[{name}] {line}"));
            }
        });
    }
}

impl ManagerState {
    pub fn model_providers_paths(&self) -> Result<(PathBuf,PathBuf,PathBuf),String> {
        let node=if let Some(runtime)=&self.standalone {runtime.node_path()}
            else {PathBuf::from(env::var("KNU_AGENT_NODE").unwrap_or_else(|_|"node".into()))};
        let development=self.root.join("server/manager/shared/model-providers/runtime.mjs");
        let script=if development.is_file(){development}else{self.root.join("server/api/shared/model_providers/runtime.mjs")};
        if !script.is_file(){return Err("모델 프로그램 실행 파일이 없습니다. 설치 패키지를 확인하세요.".into());}
        Ok((node,script,self.data_root.join("model-providers")))
    }
    pub fn new(app: &AppHandle) -> Self {
        let repo = find_repo_root();
        let development = if cfg!(debug_assertions)
            && env::var_os("KNU_EMBEDDED_RUNTIME_ROOT").is_none()
            && env::var("KNU_LEGACY_DEV").as_deref() != Ok("1")
        {
            crate::development::load(&repo).and_then(|config| config
                .map(Some)
                .ok_or_else(|| "독립 개발 환경이 준비되지 않았습니다. server/manager에서 npm run setup:dev를 실행하세요.".to_string()))
        } else {
            Ok(None)
        };
        let development_error = development.as_ref().err().cloned();
        let development = development.ok().flatten();
        // Invalid setup must not silently use system Python/production settings.
        let native_development = development.is_some() || development_error.is_some();
        let configured_runtime = env::var("KNU_EMBEDDED_RUNTIME_ROOT")
            .ok()
            .map(PathBuf::from);
        let packaged_runtime = if !cfg!(debug_assertions) {
            app.path()
                .resource_dir()
                .ok()
                .map(|path| path.join("runtime"))
        } else {
            None
        };
        let runtime_root = development
            .as_ref()
            .map(|config| config.runtime_root.clone())
            .or(configured_runtime)
            .or(packaged_runtime);
        let packaged = runtime_root.is_some();
        let root = if native_development {
            repo.clone()
        } else {
            runtime_root
                .as_ref()
                .map(|path| path.join("knu"))
                .unwrap_or(repo.clone())
        };
        let python = development
            .as_ref()
            .map(|config| config.python_path.clone())
            .unwrap_or_else(|| python_for(&root, packaged));
        let data_root = if native_development {
            crate::development::data_root(&repo)
        } else {
            env::var("KNU_DATA_ROOT")
                .map(PathBuf::from)
                .unwrap_or_else(|_| {
                    app.path()
                        .app_data_dir()
                        .unwrap_or_else(|_| root.join(".knu-server-manager/data"))
                })
        };
        let settings_directory = if native_development {
            data_root.join("config")
        } else {
            app.path().app_config_dir().unwrap_or_else(|_| data_root.join("config"))
        };
        let runtime_settings_path = settings_directory.join("runtime-settings.json");
        // 이전 개발 버전이 소스 아래 JSON을 새 앱 영구 설정으로 한 번만 이전한다.
        if !native_development && !runtime_settings_path.exists() {
            let legacy_path = root.join("server/api/data/server-manager.json");
            if legacy_path.exists() {
                if let Some(parent) = runtime_settings_path.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                let _ = fs::copy(legacy_path, &runtime_settings_path);
            }
        }
        let bundled_caddy = if native_development {Some(repo.join("server/manager/.dev/caddy").join(if cfg!(windows){"caddy.exe"}else{"caddy"}))} else {runtime_root.as_ref().map(|path| path.join("caddy").join(if cfg!(windows){"caddy.exe"}else{"caddy"}))};
        let (standalone, mut standalone_error) = if let Some(error) = development_error {
            (None, Some(error))
        } else if let Some(runtime_root) = runtime_root {
            match StandaloneRuntime::discover(runtime_root, data_root.clone()) {
                Ok(runtime) => (Some(runtime.with_browser_root(
                    development.as_ref().and_then(|config| config.browser_root.clone())
                )), None),
                Err(error) => (None, Some(error)),
            }
        } else {
            (None, None)
        };
        let logs = Arc::new(Mutex::new(VecDeque::new()));
        if standalone_error.is_none() {
            if let Some(binary) = bundled_caddy {
                if let Err(error) = gateway::initialize(&data_root, &binary, gateway::detected_hosts()) {
                    push_log(&logs, format!("[manager] bundled Caddy setup failed: {error}"));
                    standalone_error = Some(error);
                }
            }
        }
        recover_orphaned_processes(&data_root, &logs);
        let managed_office = (cfg!(all(target_os = "macos", target_arch = "aarch64"))
            && !cfg!(debug_assertions)
            && !native_development
            && standalone.is_some())
            .then(|| ManagedOffice::new(&data_root));
        Self {
            lifecycle: Mutex::new(Lifecycle::default()),
            processes: Mutex::new(Processes {
                gateway: None,
                api: None,
                worker: None,
                postgres: None,
                redis: None,
            }),
            logs,
            admin_token: env::var("KNU_ADMIN_TOKEN").unwrap_or_else(|_| {
                rand::thread_rng()
                    .sample_iter(&Alphanumeric)
                    .take(48)
                    .map(char::from)
                    .collect()
            }),
            python,
            root,
            runtime_settings_path,
            data_root,
            standalone,
            standalone_error,
            native_development,
            managed_office,
            transfer_active: Mutex::new(false),
        }
    }

    fn network_path(&self) -> PathBuf { self.data_root.join("config/network.json") }
    fn network_settings(&self) -> Result<NetworkSettings, String> {
        let port = self.standalone.as_ref().map(|r| r.ports().api).unwrap_or(DEVELOPMENT_API_PORT);
        network::load(&self.network_path(), port)
    }

    fn persist_process_ids(&self, processes: &Processes) {
        let path = managed_process_path(&self.data_root);
        let ids = ManagedProcessIds::from_processes(processes);
        if ids.is_empty() {
            let _ = fs::remove_file(path);
            return;
        }
        if let Some(parent) = path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let temporary = path.with_extension("json.tmp");
        if let Ok(value) = serde_json::to_vec_pretty(&ids) {
            if fs::write(&temporary, value).is_ok() {
                let _ = fs::rename(temporary, path);
            }
        }
    }
}

impl Drop for ManagerState {
    fn drop(&mut self) {
        if let Ok(mut processes) = self.processes.lock() {
            stop_child(&mut processes.gateway);
            stop_child(&mut processes.worker);
            stop_child(&mut processes.api);
            stop_embedded_child(&mut processes.redis);
            stop_embedded_child(&mut processes.postgres);
            self.persist_process_ids(&processes);
        }
    }
}

fn managed_process_path(data_root: &Path) -> PathBuf {
    data_root.join("config/managed-processes.json")
}

fn recover_orphaned_processes(data_root: &Path, logs: &Arc<Mutex<VecDeque<String>>>) {
    let path = managed_process_path(data_root);
    let Ok(raw) = fs::read(&path) else {
        return;
    };
    let Ok(ids) = serde_json::from_slice::<ManagedProcessIds>(&raw) else {
        push_log(
            logs,
            "[manager] ignored an unreadable managed process record".into(),
        );
        return;
    };
    let mut recovered = 0;
    for (role, pid) in [
        ("gateway", ids.gateway),
        ("worker", ids.worker),
        ("api", ids.api),
        ("redis", ids.redis),
        ("postgres", ids.postgres),
    ] {
        if let Some(pid) = pid {
            if terminate_orphaned_process(pid, role, data_root) {
                recovered += 1;
            }
        }
    }
    let _ = fs::remove_file(path);
    if recovered > 0 {
        push_log(
            logs,
            format!("[manager] stopped {recovered} orphaned managed processes"),
        );
    }
}

#[cfg(unix)]
fn terminate_orphaned_process(pid: u32, role: &str, data_root: &Path) -> bool {
    let output = Command::new("ps")
        .args(["-p", &pid.to_string(), "-o", "command="])
        .output();
    let Ok(output) = output else {
        return false;
    };
    let command = String::from_utf8_lossy(&output.stdout);
    if !managed_command_matches(role, &command, data_root) {
        return false;
    }
    unsafe {
        libc::kill(pid as i32, libc::SIGTERM);
    }
    for _ in 0..30 {
        let running = unsafe { libc::kill(pid as i32, 0) == 0 };
        if !running {
            return true;
        }
        thread::sleep(Duration::from_millis(100));
    }
    unsafe {
        libc::kill(pid as i32, libc::SIGKILL);
    }
    true
}

#[cfg(not(unix))]
fn terminate_orphaned_process(_pid: u32, _role: &str, _data_root: &Path) -> bool {
    false
}

fn managed_command_matches(role: &str, command: &str, data_root: &Path) -> bool {
    match role {
        "gateway" => command.contains("caddy") && command.contains(&data_root.join("config/Caddyfile").to_string_lossy().to_string()),
        "worker" => command.contains("arq") && command.contains("workers.arq_worker"),
        "api" => command.contains("uvicorn") && command.contains("api.main:app"),
        "redis" => {
            command.contains("redis-server")
                && command.contains(&data_root.join("redis").to_string_lossy().to_string())
        }
        "postgres" => {
            command.contains("postgres")
                && command.contains(&data_root.join("postgres").to_string_lossy().to_string())
        }
        _ => false,
    }
}

fn cleanup_interrupted_crawl(state: &ManagerState) {
    let api_root = state.root.join("server/api");
    let mut command = Command::new(&state.python);
    if let Some(runtime) = &state.standalone {
        runtime.configure_command(&mut command);
    }
    command
        .args([
            "-c",
            "from workers.crawl_control import cleanup_interrupted_crawl; print(cleanup_interrupted_crawl())",
        ])
        .current_dir(api_root)
        .env("KNU_MANAGER_SETTINGS_PATH", &state.runtime_settings_path)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    match output_with_timeout(&mut command, Duration::from_secs(5)) {
        Ok(output) if output.status.success() => push_log(
            &state.logs,
            format!(
                "[manager] recovered interrupted crawl and cleared {} transient entries",
                String::from_utf8_lossy(&output.stdout).trim()
            ),
        ),
        Ok(output) => push_log(
            &state.logs,
            format!(
                "[manager] crawl state cleanup failed: {}",
                String::from_utf8_lossy(&output.stderr).trim()
            ),
        ),
        Err(error) => push_log(
            &state.logs,
            format!("[manager] crawl state cleanup skipped: {error}"),
        ),
    }
}

fn output_with_timeout(command: &mut Command, timeout: Duration) -> Result<Output, String> {
    let mut child = command.spawn().map_err(|error| error.to_string())?;
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => return child.wait_with_output().map_err(|error| error.to_string()),
            Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(50)),
            Ok(None) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!(
                    "{}초 안에 완료되지 않아 중단했습니다.",
                    timeout.as_secs()
                ));
            }
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(error.to_string());
            }
        }
    }
}

fn child_running(child: &mut Option<Child>) -> bool {
    match child {
        Some(process) => match process.try_wait() {
            Ok(None) => true,
            _ => {
                *child = None;
                false
            }
        },
        None => false,
    }
}

fn api_is_listening(port: u16) -> bool {
    let address = SocketAddr::from(([127, 0, 0, 1], port));
    TcpStream::connect_timeout(&address, Duration::from_millis(150)).is_ok()
}

fn wait_for_api(child: &mut Child, port: u16) -> Result<(), String> {
    // Fresh portable environments need time for their first heavy imports.
    // Poll readiness instead of sleeping for the whole startup allowance.
    let deadline = Instant::now() + Duration::from_secs(60);
    while Instant::now() < deadline {
        if let Ok(Some(status)) = child.try_wait() {
            return Err(format!(
                "KNU API가 시작 중 종료되었습니다 ({status}). 서버 로그를 확인하세요."
            ));
        }
        if api_is_listening(port) {
            return Ok(());
        }
        thread::sleep(Duration::from_millis(100));
    }
    Err("KNU API가 60초 안에 준비되지 않았습니다. 서버 로그를 확인하세요.".into())
}

fn lifecycle_snapshot(processes:&Mutex<Processes>,lifecycle:&Mutex<Lifecycle>)->(ServerOperation,String,Option<String>,(bool,bool,bool,bool)) {
    // Never block the window thread behind a startup/migration holding process state.
    let mut lifecycle=lifecycle.lock().unwrap_or_else(|error|error.into_inner());
    let (api_running,worker_running,database_running,redis_running)=if let Ok(mut p)=processes.try_lock(){
        let snapshot=(child_running(&mut p.api),child_running(&mut p.worker),child_running(&mut p.postgres),child_running(&mut p.redis));
        lifecycle.last_processes=snapshot;snapshot
    }else{lifecycle.last_processes};
    let operation=lifecycle.operation;
    let operation_message=lifecycle.message.clone();
    let operation_error=lifecycle.error.clone();
    (operation,operation_message,operation_error,(api_running,worker_running,database_running,redis_running))
}

#[tauri::command]
pub fn prepare_office(app: AppHandle) {
    let state = app.state::<ManagerState>();
    if !state.managed_office.as_ref().is_some_and(ManagedOffice::begin) {
        return;
    }
    let app = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let state = app.state::<ManagerState>();
        if let Some(office) = &state.managed_office {
            if let Err(error) = office.prepare(&state.python, &state.root.join("server/api")) {
                push_log(&state.logs, format!("[office] {error}"));
            }
        }
    });
}

#[tauri::command]
pub fn runtime_status(state: tauri::State<ManagerState>) -> RuntimeStatus {
    let api_port = state
        .standalone
        .as_ref()
        .map(|runtime| runtime.ports().api)
        .unwrap_or(DEVELOPMENT_API_PORT);
    let (operation,operation_message,operation_error,(api_running,worker_running,database_running,redis_running)) = lifecycle_snapshot(&state.processes,&state.lifecycle);
    let model_setup = (cfg!(all(target_os = "macos", target_arch = "aarch64"))
        && state.standalone.is_some() && state.standalone_error.is_none())
        .then(|| {
            if StandaloneRuntime::managed_embedding_default()
                && !state.runtime_settings_path.exists()
                && !state.data_root.join("postgres/PG_VERSION").is_file()
            {
                ModelSetup::FirstLaunch
            } else {
                ModelSetup::Available
            }
        });
    RuntimeStatus {
        operation,operation_message,operation_error,
        office_setup: state.managed_office.as_ref().map(ManagedOffice::status),
        model_setup,
        running: api_running
            && worker_running
            && (state.standalone.is_none() || (database_running && redis_running)),
        api_running,
        worker_running,
        url: state.network_settings().map(|n| n.local_url()).unwrap_or_else(|_| format!("http://127.0.0.1:{api_port}")),
        admin_token: state.admin_token.clone(),
        server_root: state.root.display().to_string(),
        python_path: state.python.display().to_string(),
        logs: state
            .logs
            .lock()
            .map(|v| v.iter().cloned().collect())
            .unwrap_or_default(),
        deployment_mode: if state.native_development {
            "native-development".into()
        } else if state.standalone.is_some() || state.standalone_error.is_some() {
            "standalone".into()
        } else {
            "development".into()
        },
        data_root: state.data_root.display().to_string(),
        database_running,
        redis_running,
    }
}

fn spawn_python(state: &ManagerState, args: &[&str], name: &'static str) -> Result<Child, String> {
    let api_root = state.root.join("server/api");
    if !api_root.join("api/main.py").exists() {
        return Err(format!(
            "KNU server source not found: {}",
            api_root.display()
        ));
    }
    let mut command = Command::new(&state.python);
    if let Some(runtime) = &state.standalone {
        runtime.configure_command(&mut command);
    }
    if let Some(office) = &state.managed_office {
        command.env("KNU_MANAGED_OFFICE_ROOT", office.require_root()?);
    }
    let network = state.network_settings()?;
    let mut child = command
        .args(args)
        .current_dir(api_root)
        .env("KNU_ADMIN_TOKEN", &state.admin_token)
        .env("KNU_API_BASE_URL", network.local_url())
        .env("KNU_MANAGER_SETTINGS_PATH", &state.runtime_settings_path)
        // 설치형 WebView와 `tauri dev`의 Vite origin을 모두 허용한다.
        // 개발 origin이 빠지면 API가 정상이어도 WebView에서
        // `TypeError: Load failed`로만 보인다.
        .env(
            "WEB_CORS_ORIGINS",
            "tauri://localhost,http://tauri.localhost,http://localhost:1421,http://127.0.0.1:1421",
        )
        .env("PYTHONUNBUFFERED", "1")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("{name} start failed: {e}"))?;
    pipe_output(&mut child, name, state.logs.clone());
    Ok(child)
}

fn migrate_database(state: &ManagerState) -> Result<(), String> {
    let api_root = state.root.join("server/api");
    let mut command = Command::new(&state.python);
    if let Some(runtime) = &state.standalone {
        runtime.configure_command(&mut command);
    }
    let output = command
        .args(["-c", "from db.schema import init_db; init_db()"])
        .current_dir(api_root)
        .env("KNU_MANAGER_SETTINGS_PATH", &state.runtime_settings_path)
        .output()
        .map_err(|error| format!("database migration could not start: {error}"))?;
    for line in String::from_utf8_lossy(&output.stdout).lines() {
        push_log(&state.logs, format!("[migration] {line}"));
    }
    if !output.status.success() {
        let detail = String::from_utf8_lossy(&output.stderr);
        return Err(format!(
            "PostgreSQL migration failed. Check database settings.\n{detail}"
        ));
    }
    Ok(())
}

fn notice_transfer_path(state: &ManagerState) -> PathBuf {
    state.root.join("server/api/tools/notice_transfer.py")
}

fn run_notice_transfer(
    state: &ManagerState,
    mode: &str,
    path: &Path,
) -> Result<NoticeTransferResult, String> {
    let script = notice_transfer_path(state);
    if !script.is_file() {
        return Err(format!(
            "공지 데이터 전송 도구를 찾을 수 없습니다: {}",
            script.display()
        ));
    }
    let api_root = state.root.join("server/api");
    let mut command = Command::new(&state.python);
    if let Some(runtime) = &state.standalone {
        runtime.configure_command(&mut command);
    }
    let output = command
        .arg(script)
        .arg(mode)
        .arg(path)
        .current_dir(api_root)
        .env("KNU_MANAGER_SETTINGS_PATH", &state.runtime_settings_path)
        .output()
        .map_err(|error| format!("공지 데이터 {mode} 작업을 시작하지 못했습니다: {error}"))?;
    for line in String::from_utf8_lossy(&output.stderr).lines() {
        push_log(&state.logs, format!("[notice-{mode}] {line}"));
    }
    if !output.status.success() {
        let detail = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(if detail.is_empty() {
            format!("공지 데이터 {mode} 작업에 실패했습니다.")
        } else {
            format!("공지 데이터 {mode} 작업에 실패했습니다.\n{detail}")
        });
    }
    let stdout = String::from_utf8_lossy(&output.stdout);
    let payload = stdout
        .lines()
        .rev()
        .find(|line| !line.trim().is_empty())
        .ok_or_else(|| "공지 데이터 전송 결과가 비어 있습니다.".to_string())?;
    serde_json::from_str(payload)
        .map_err(|error| format!("공지 데이터 전송 결과를 읽지 못했습니다: {error}"))
}

fn transfer_notices(
    state: &ManagerState,
    mode: &str,
    path: &Path,
) -> Result<NoticeTransferResult, String> {
    if state.lifecycle.lock().map_err(|_|"server operation lock failed")?.operation!=ServerOperation::Idle {
        return Err("서버 시작·종료가 끝난 뒤 데이터를 전송하세요.".into());
    }
    {
        let mut active = state
            .transfer_active
            .lock()
            .map_err(|_| "공지 데이터 작업 상태를 확인하지 못했습니다.")?;
        if *active {
            return Err("이미 공지 데이터 가져오기 또는 내보내기가 진행 중입니다.".into());
        }
        *active = true;
    }

    let operation = (|| {
        let should_restart = {
            let mut processes = state
                .processes
                .lock()
                .map_err(|_| "process state lock failed")?;
            let api_running = child_running(&mut processes.api);
            let worker_running = child_running(&mut processes.worker);
            let database_running = child_running(&mut processes.postgres);
            if !api_running || (state.standalone.is_some() && !database_running) {
                return Err("서버를 먼저 실행한 뒤 공지 데이터를 전송하세요.".into());
            }
            stop_child(&mut processes.gateway);
            stop_child(&mut processes.worker);
            if mode == "import" {
                stop_child(&mut processes.api);
            }
            state.persist_process_ids(&processes);
            api_running || worker_running
        };

        let result = run_notice_transfer(state, mode, path);
        let restart = if should_restart {
            start_managed_server(state)
        } else {
            Ok(())
        };
        match (result, restart) {
            (Ok(value), Ok(())) => Ok(value),
            (Err(error), Ok(())) => Err(error),
            (Ok(_), Err(restart_error)) => Err(format!(
                "공지 데이터 작업은 완료됐지만 서버를 다시 시작하지 못했습니다: {restart_error}"
            )),
            (Err(error), Err(restart_error)) => Err(format!(
                "{error}\n서버도 다시 시작하지 못했습니다: {restart_error}"
            )),
        }
    })();

    if let Ok(mut active) = state.transfer_active.lock() {
        *active = false;
    }
    operation
}

#[tauri::command]
pub fn export_notice_data(
    state: tauri::State<ManagerState>,
) -> Result<Option<NoticeTransferResult>, String> {
    let Some(mut path) = rfd::FileDialog::new()
        .add_filter("KNU 공지 데이터", &["knudata"])
        .set_file_name("KNU-Notices.knudata")
        .save_file()
    else {
        return Ok(None);
    };
    if path.extension().and_then(|value| value.to_str()) != Some("knudata") {
        path.set_extension("knudata");
    }
    transfer_notices(state.inner(), "export", &path).map(Some)
}

#[tauri::command]
pub fn import_notice_data(
    state: tauri::State<ManagerState>,
) -> Result<Option<NoticeTransferResult>, String> {
    let Some(path) = rfd::FileDialog::new()
        .add_filter("KNU 공지 데이터", &["knudata"])
        .pick_file()
    else {
        return Ok(None);
    };
    transfer_notices(state.inner(), "import", &path).map(Some)
}

#[derive(Serialize)]
#[serde(rename_all="camelCase")]
pub struct NetworkStatus {
    settings: NetworkSettings,
    local_url: String,
    client_urls: Vec<String>,
    mcp_urls: Vec<String>,
    api_running: bool,
    gateway_running: bool,
    certificate_path: Option<String>,
}
fn network_status(state: &ManagerState) -> Result<NetworkStatus,String> {
    let settings=state.network_settings()?;
    let local_url=settings.local_url();
    let gateway=gateway::load(&state.data_root)?;
    let client_urls=gateway.as_ref().map(|g|g.urls()).unwrap_or_default();
    let certificate_path=gateway.as_ref().filter(|g|g.internal_tls).map(|_|state.data_root.join("caddy/pki/authorities/local/root.crt").display().to_string());
    let gateway_running=state.processes.try_lock().map(|mut p|child_running(&mut p.gateway)).unwrap_or(false);
    let mcp_urls=client_urls.iter().map(|url|format!("{url}/api/mcp/")).collect();
    let api_running=state.processes.try_lock().map(|mut p|child_running(&mut p.api)).unwrap_or(false);
    Ok(NetworkStatus{settings,local_url,client_urls,mcp_urls,api_running,gateway_running,certificate_path})
}
#[tauri::command]
pub fn get_network_settings(state:tauri::State<ManagerState>)->Result<NetworkStatus,String>{network_status(state.inner())}

fn launch_api(state:&ManagerState,settings:&NetworkSettings)->Result<Child,String>{
    if !network::port_available(settings){return Err(format!("{}번 포트를 다른 서비스가 사용 중입니다. 포트를 바꾸거나 해당 서비스를 종료하세요.",settings.port));}
    let args=settings.api_args();
    let refs:Vec<&str>=args.iter().map(String::as_str).collect();
    spawn_python(state,&refs,"api")
}
fn launch_gateway(state:&ManagerState,port:u16)->Result<Option<Child>,String>{
    let Some(config)=gateway::load(&state.data_root)? else{return Ok(None)};
    if TcpStream::connect_timeout(&SocketAddr::from(([127,0,0,1],config.https_port)),Duration::from_millis(100)).is_ok() || std::net::TcpListener::bind(("0.0.0.0",config.https_port)).is_err(){return Err(format!("Caddy HTTPS {}번 포트를 다른 서비스가 사용 중입니다.",config.https_port));}
    let path=gateway::write_config(&config,&state.data_root,port)?;
    let mut child=Command::new(&config.binary_path).args(["run","--adapter","caddyfile","--config"]).arg(&path)
        .stdout(Stdio::piped()).stderr(Stdio::piped()).spawn().map_err(|e|format!("Caddy 시작 실패: {e}"))?;
    pipe_output(&mut child,"caddy",state.logs.clone());
    // Verify the listener belongs to this newly spawned sidecar, not an existing service.
    for _ in 0..100 {
        if let Some(code)=child.try_wait().map_err(|e|e.to_string())? {return Err(format!("Caddy 시작 실패 ({code}). 로그를 확인하세요."));}
        if TcpStream::connect_timeout(&SocketAddr::from(([127,0,0,1],config.https_port)),Duration::from_millis(100)).is_ok(){return Ok(Some(child))}
        thread::sleep(Duration::from_millis(50));
    }
    let _=child.kill();let _=child.wait();Err("Caddy HTTPS 시작 시간이 초과되었습니다.".into())
}
#[tauri::command]
pub fn save_network_settings(state:tauri::State<ManagerState>,settings:NetworkSettings)->Result<NetworkStatus,String>{
    apply_network_settings(state.inner(),settings)
}
fn apply_network_settings(state:&ManagerState,mut settings:NetworkSettings)->Result<NetworkStatus,String>{
    if state.lifecycle.lock().map_err(|_|"server operation lock failed")?.operation!=ServerOperation::Idle {
        return Err("서버 시작·종료가 끝난 뒤 네트워크 설정을 변경하세요.".into());
    }
    settings.validate()?;
    if let Some(g)=gateway::load(&state.data_root)?{g.caddyfile(&state.data_root,settings.port)?;}
    let old=state.network_settings()?;
    if old==settings{
        // Saving the displayed default explicitly pins the port for future launches.
        network::save(&state.network_path(),&settings)?;
        return network_status(state);
    }
    let mut p=state.processes.lock().map_err(|_|"process state lock failed")?;
    let running=child_running(&mut p.api);
    if (!running || old.port!=settings.port) && !network::port_available(&settings){return Err(format!("{}번 포트를 다른 서비스가 사용 중입니다.",settings.port));}
    network::save(&state.network_path(),&settings)?;
    if let Some(runtime)=&state.standalone {
        if let Err(error)=runtime.set_api_port(settings.port){
            network::save(&state.network_path(),&old)?;
            return Err(error);
        }
    }
    if running {
        // Only the API changes. Keep the crawler, database and Redis running.
        stop_child(&mut p.gateway);
        stop_child(&mut p.api);
        let result=launch_api(state,&settings).and_then(|mut child|{
            match wait_for_api(&mut child,settings.port){Ok(())=>Ok(child),Err(error)=>{let _=child.kill();let _=child.wait();Err(error)}}
        });
        match result {
            Ok(child)=>{
                p.api=Some(child);
                match launch_gateway(state,settings.port){Ok(child)=>p.gateway=child,Err(error)=>{
                    stop_child(&mut p.api);network::save(&state.network_path(),&old)?;
                    if let Some(runtime)=&state.standalone{runtime.set_api_port(old.port)?;}
                    if let Ok(mut child)=launch_api(state,&old){if wait_for_api(&mut child,old.port).is_ok(){p.api=Some(child)}else{let _=child.kill();let _=child.wait();}}
                    if p.api.is_some(){if let Ok(child)=launch_gateway(state,old.port){p.gateway=child;}}
                    state.persist_process_ids(&p);return Err(format!("Caddy 적용 실패로 이전 설정을 복원했습니다: {error}"));
                }}
            },
            Err(error)=>{
                network::save(&state.network_path(),&old)?;
                if let Some(runtime)=&state.standalone{runtime.set_api_port(old.port)?;}
                if let Ok(mut child)=launch_api(state,&old){if wait_for_api(&mut child,old.port).is_ok(){p.api=Some(child)}else{let _=child.kill();let _=child.wait();}}
                if p.api.is_some(){if let Ok(child)=launch_gateway(state,old.port){p.gateway=child;}}
                state.persist_process_ids(&p);
                return Err(format!("네트워크 적용 실패로 이전 설정을 복원했습니다: {error}"));
            }
        }
    }
    state.persist_process_ids(&p);drop(p);
    push_log(&state.logs,format!("[manager] server network settings applied on port {}",settings.port));
    network_status(state)
}

async fn dispatch_server_operation(app:AppHandle,starting:bool)->Result<(),String>{
    {
        let state=app.state::<ManagerState>();
        let mut lifecycle=state.lifecycle.lock().map_err(|_|"server operation lock failed")?;
        if lifecycle.operation!=ServerOperation::Idle{return Err("서버 상태 변경이 진행 중입니다.".into());}
        lifecycle.operation=if starting{ServerOperation::Starting}else{ServerOperation::Stopping};
        lifecycle.message=if starting{"실행 환경을 확인하고 있습니다."}else{"서버 프로세스를 종료하고 있습니다."}.into();
        lifecycle.error=None;
    }
    let worker_app=app.clone();
    let result=tauri::async_runtime::spawn_blocking(move||{
        let state=worker_app.state::<ManagerState>();
        if starting{start_managed_server(state.inner())}else{stop_managed_server(state.inner(),true)}
    }).await.map_err(|error|format!("서버 작업 실행 실패: {error}")).and_then(|result|result);
    let state=app.state::<ManagerState>();
    if let Ok(mut lifecycle)=state.lifecycle.lock(){
        lifecycle.operation=ServerOperation::Idle;lifecycle.message.clear();lifecycle.error=result.as_ref().err().cloned();
    }
    if let Err(error)=&result{push_log(&state.logs,format!("[manager] {error}"));}
    result
}
#[tauri::command]
pub async fn start_server(app:AppHandle)->Result<(),String>{dispatch_server_operation(app,true).await}

pub(crate) fn start_managed_server(state: &ManagerState) -> Result<(), String> {
    if let Some(office) = &state.managed_office {
        office.require_root()?;
    }
    lifecycle_stage(state,"실행 환경과 네트워크 설정을 확인하고 있습니다.");
    let gateway_hosts_changed=gateway::refresh_auto_hosts(&state.data_root)?;
    let mut network_settings=state.network_settings()?;
    network_settings.validate()?;
    if let Some(g)=gateway::load(&state.data_root)?{g.caddyfile(&state.data_root,network_settings.port)?;}
    if state.native_development {
        let config = crate::development::load(&state.root)?
            .ok_or("개발 실행 환경 설정이 없어졌습니다. npm run setup:dev를 실행하세요.")?;
        if config.python_path != state.python {
            return Err(
                "개발 실행 도구가 변경되었습니다. Manager 개발 앱을 다시 실행하세요.".into(),
            );
        }
    }
    let mut p = state
        .processes
        .lock()
        .map_err(|_| "process state lock failed")?;
    if gateway_hosts_changed {stop_child(&mut p.gateway);}
    if !state.python.exists() && state.python.components().count() > 1 {
        return Err(format!(
            "Python runtime not found: {}",
            state.python.display()
        ));
    }
    if let Some(error) = &state.standalone_error {
        return Err(format!("독립 실행 런타임이 올바르지 않습니다: {error}"));
    }
    if let Some(runtime) = &state.standalone {
        if !child_running(&mut p.postgres) || !child_running(&mut p.redis) {
            stop_embedded_child(&mut p.redis);
            stop_embedded_child(&mut p.postgres);
            lifecycle_stage(state,"데이터베이스와 Redis를 시작하고 있습니다.");
            let EmbeddedProcesses { postgres, redis } = runtime.start(&state.logs)?;
            p.postgres = postgres;
            p.redis = redis;
            state.persist_process_ids(&p);
            push_log(
                &state.logs,
                format!(
                    "[manager] standalone data root: {}",
                    runtime.data_root().display()
                ),
            );
        }
    }
    lifecycle_stage(state,"데이터베이스 구조를 확인하고 있습니다.");
    if let Err(error) = migrate_database(state) {
        if state.standalone.is_some() {
            stop_embedded_child(&mut p.redis);
            stop_embedded_child(&mut p.postgres);
            state.persist_process_ids(&p);
        }
        return Err(error);
    }
    if !child_running(&mut p.api) {
        lifecycle_stage(state,"KNU API를 시작하고 응답을 기다리고 있습니다.");
        stop_child(&mut p.gateway);
        let mut network = state.network_settings()?;
        if let Some(runtime) = &state.standalone {
            if state.network_path().exists() { runtime.set_api_port(network.port)?; }
            else { network.port = runtime.prepare_api_port(&state.logs)?; }
        }
        let api_port = network.port;
        let api = match launch_api(state, &network) {
            Ok(api) => api,
            Err(error) => {
                if state.standalone.is_some() { stop_embedded_child(&mut p.redis); stop_embedded_child(&mut p.postgres); }
                state.persist_process_ids(&p);
                return Err(error);
            }
        };
        p.api = Some(api);
        state.persist_process_ids(&p);
        let api_ready = p
            .api
            .as_mut()
            .ok_or_else(|| "KNU API process was not recorded".to_string())
            .and_then(|child| wait_for_api(child, api_port));
        if let Err(error) = api_ready {
            stop_child(&mut p.api);
            if state.standalone.is_some() {
                stop_embedded_child(&mut p.redis);
                stop_embedded_child(&mut p.postgres);
            }
            state.persist_process_ids(&p);
            return Err(error);
        }
    }
    if !child_running(&mut p.gateway) {
        lifecycle_stage(state,"HTTPS 게이트웨이를 시작하고 있습니다.");
        match launch_gateway(state,state.network_settings()?.port){
            Ok(child)=>p.gateway=child,
            Err(error)=>{state.persist_process_ids(&p);return Err(error);}
        }
        state.persist_process_ids(&p);
    }
    if !child_running(&mut p.worker) {
        lifecycle_stage(state,"크롤러 워커를 시작하고 있습니다.");
        // Redis is persistent, so a manager crash can leave ARQ's in-progress
        // marker and the crawl lock behind. No manager-owned worker is alive at
        // this point; clear only that transient job state before replacement.
        cleanup_interrupted_crawl(state);
        match spawn_python(
            state,
            &["-m", "arq", "workers.arq_worker.WorkerSettings"],
            "worker",
        ) {
            Ok(child) => {
                p.worker = Some(child);
                state.persist_process_ids(&p);
            }
            Err(error) => {
                stop_child(&mut p.gateway);
                if let Some(mut api) = p.api.take() {
                    let _ = api.kill();
                }
                if state.standalone.is_some() {
                    stop_embedded_child(&mut p.redis);
                    stop_embedded_child(&mut p.postgres);
                }
                state.persist_process_ids(&p);
                return Err(error);
            }
        }
    }
    push_log(
        &state.logs,
        "[manager] API and crawler worker started".into(),
    );
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    /// Explicit opt-in: only a fresh temporary DB is touched. This exercises
    /// the same Manager start/stop functions used by the desktop UI.
    #[test]
    #[ignore = "requires npm run setup:dev and a matching native runtime"]
    fn native_development_smoke_with_fresh_data_and_live_source() {
        let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let root = manifest.ancestors().nth(3).unwrap().to_path_buf();
        let config = crate::development::load(&root)
            .unwrap()
            .expect("Run npm run setup:dev first");
        let data = env::temp_dir().join(format!("knu-native-smoke-{}", rand::random::<u64>()));
        fs::create_dir_all(&data).unwrap();
        let state = ManagerState {
            lifecycle: Mutex::new(Lifecycle::default()),
            processes: Mutex::new(Processes {
                gateway: None,
                api: None,
                worker: None,
                postgres: None,
                redis: None,
            }),
            logs: Arc::new(Mutex::new(VecDeque::new())),
            admin_token: "native-smoke-test-only".into(),
            root: root.clone(),
            python: config.python_path,
            runtime_settings_path: data.join("config/runtime-settings.json"),
            standalone: Some(
                StandaloneRuntime::discover(config.runtime_root, data.clone()).unwrap()
                    .with_browser_root(config.browser_root),
            ),
            data_root: data.clone(),
            standalone_error: None,
            native_development: true,
            managed_office: None,
            transfer_active: Mutex::new(false),
        };
        // No automatic crawling, models or user credentials are needed.
        fs::write(
            &state.runtime_settings_path,
            r#"{"auto_crawl_enabled":false}"#,
        )
        .unwrap();
        let result = (|| -> Result<(), String> {
            start_managed_server(&state)?;
            let runtime = state.standalone.as_ref().unwrap();
            let port = runtime.ports().api;
            let mut command = Command::new(&state.python);
            runtime.configure_command(&mut command);
            let probe = command.current_dir(root.join("server/api"))
                .args(["-B", "-c", &format!(
                    r#"import asyncio, json, os, pathlib, sys, time, urllib.request
import api.main
import psycopg
import redis
from db.schema import DB_URL
from api.operational_capacity import resolve as resolve_capacity
from playwright.sync_api import sync_playwright
assert pathlib.Path(api.main.__file__).resolve() == pathlib.Path('api/main.py').resolve()
assert '.venv' not in sys.executable
base = 'http://127.0.0.1:{port}'
health = json.load(urllib.request.urlopen(base + '/api/health', timeout=10))
print('Health:', health)
request = urllib.request.Request(base + '/api/admin/status', headers={{'Authorization': 'Bearer native-smoke-test-only'}})
status = json.load(urllib.request.urlopen(request, timeout=15))
assert status['status'] == 'ok'
assert status['notice_count'] == status['account_count'] == status['review_count'] == 0
print('ASYNC_DATABASE_QUERY_OK')
with psycopg.connect(DB_URL) as connection:
    assert connection.execute('SELECT count(*) FROM schema_migrations').fetchone()[0] >= 19
    assert connection.execute('SELECT count(*) FROM users').fetchone()[0] == 0
    assert connection.execute('SELECT count(*) FROM content').fetchone()[0] == 0
loop_factory = asyncio.new_event_loop
if sys.platform == 'win32':
    import winloop
    loop_factory = winloop.new_event_loop
with asyncio.Runner(loop_factory=loop_factory) as runner:
    account = {{'provider': 'openai', 'base_url': 'https://example.test/v1', 'model': 'smoke-test'}}
    window = runner.run(resolve_capacity(account, configured=65_536))
assert window == 65_536
print('ASYNC_NODE_CONTEXT_ENGINE_OK')
with sync_playwright() as playwright:
    browser = playwright.chromium.launch(headless=True)
    page = browser.new_page()
    page.set_content('<html><title>native-smoke</title><body>테스트</body></html>')
    assert page.title() == 'native-smoke'
    browser.close()
print('PACKAGED_BROWSER_OK')
client = redis.Redis.from_url(os.environ['REDIS_URL'], socket_timeout=5)
deadline = time.monotonic() + 30
while not client.get('arq:queue:health-check') and time.monotonic() < deadline:
    time.sleep(0.1)
assert client.get('arq:queue:health-check'), 'Worker health check was not ready'
print('LIVE_SOURCE_AND_FRESH_DATABASE_AND_WORKER_OK')
"#
                )]).output().map_err(|error| error.to_string())?;
            if !probe.status.success() {
                return Err(String::from_utf8_lossy(&probe.stderr).into_owned());
            }
            println!("{}", String::from_utf8_lossy(&probe.stdout));
            Ok(())
        })();
        let stop = shutdown_managed_server(&state);
        if let Err(error) = &result {
            eprintln!("Smoke failure: {error}");
            for line in state.logs.lock().unwrap().iter() {
                eprintln!("{line}");
            }
        }
        assert!(stop.is_ok());
        // Temporary smoke DB only; never the installed app or .dev/data DB.
        fs::remove_dir_all(&data).unwrap();
        result.unwrap();
    }

    #[test]
    fn locates_client_server_repository_from_manager_and_mobile() {
        let manifest = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
        let root = manifest.ancestors().nth(3).unwrap().to_path_buf();
        assert_eq!(repo_root_from(&manifest), Some(root.clone()));
        assert_eq!(repo_root_from(&root.join("client/mobile")), Some(root));
    }

    #[test]
    fn does_not_accept_a_directory_without_the_api_entry() {
        let unrelated = env::temp_dir().join(format!("knu-missing-root-{}", rand::random::<u64>()));
        assert_eq!(repo_root_from(&unrelated), None);
    }

    #[test]
    fn startup_status_does_not_wait_for_the_process_lock() {
        let processes=Arc::new(Mutex::new(Processes{gateway:None,api:None,worker:None,postgres:None,redis:None}));
        let lifecycle=Arc::new(Mutex::new(Lifecycle{operation:ServerOperation::Starting,message:"API 준비 중".into(),last_processes:(true,false,true,true),..Default::default()}));
        let startup=processes.lock().unwrap();
        let (sender,receiver)=std::sync::mpsc::channel();
        let status_processes=processes.clone();let status_lifecycle=lifecycle.clone();
        let reader=thread::spawn(move||{let _=sender.send(lifecycle_snapshot(&status_processes,&status_lifecycle));});
        let result=receiver.recv_timeout(Duration::from_millis(250));
        // Release before joining so a regression fails instead of hanging the test suite.
        drop(startup);reader.join().unwrap();
        let (operation,message,_,snapshot)=result.expect("status waited behind startup's process lock");
        assert!(operation==ServerOperation::Starting);
        assert_eq!(message,"API 준비 중");assert_eq!(snapshot,(true,false,true,true));
    }

    #[test]
    fn detects_a_listening_tcp_socket() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        assert!(TcpStream::connect_timeout(&address, Duration::from_millis(100)).is_ok());
    }

    #[test]
    #[ignore = "requires KNU_NETWORK_TEST_PYTHON with uvicorn and FastAPI"]
    fn network_changes_restart_only_api_and_restore_failed_configuration() {
        use std::net::TcpListener;
        let python=PathBuf::from(env::var("KNU_NETWORK_TEST_PYTHON").expect("set test Python"));
        let root=env::temp_dir().join(format!("knu-network-manager-{}",rand::random::<u64>()));
        fs::create_dir_all(root.join("server/api/api")).unwrap();
        let source=PathBuf::from(env!("CARGO_MANIFEST_DIR")).ancestors().nth(3).unwrap().join("server/api");
        fs::write(root.join("server/api/api/main.py"),format!("import sys\nsys.path.insert(0, {:?})\n{}",source.display().to_string(),include_str!("../../tests/gateway-fixture.py"))).unwrap();
        let free_port=|| {let listener=TcpListener::bind("127.0.0.1:0").unwrap();listener.local_addr().unwrap().port()};
        let port=free_port();
        let state=ManagerState {
            lifecycle:Mutex::new(Lifecycle::default()),
            processes:Mutex::new(Processes{gateway:None,api:None,worker:None,postgres:None,redis:None}),logs:Arc::new(Mutex::new(VecDeque::new())),
            admin_token:"network-test-only".into(),root:root.clone(),python,runtime_settings_path:root.join("runtime-settings.json"),data_root:root.clone(),
            standalone:None,standalone_error:None,native_development:false,managed_office:None,transfer_active:Mutex::new(false),
        };
        if let Ok(binary)=env::var("KNU_NETWORK_TEST_CADDY") {
            let mut config=gateway::initialize(&root,&PathBuf::from(binary),vec!["127.0.0.1".into(),"localhost".into()]).unwrap();
            config.https_port=free_port();
            config.auto_hosts=false;
            fs::write(root.join("config/gateway.json"),serde_json::to_vec(&config).unwrap()).unwrap();
        }
        let old=NetworkSettings{port,..Default::default()};
        network::save(&state.network_path(),&old).unwrap();
        let mut child=launch_api(&state,&old).unwrap();wait_for_api(&mut child,port).unwrap();
        let original_pid=child.id();state.processes.lock().unwrap().api=Some(child);
        state.processes.lock().unwrap().gateway=launch_gateway(&state,port).unwrap();
        let check_gateway=|| {
        if let Some(config)=gateway::load(&root).unwrap(){
            let check=Command::new(&state.python).args(["-c",include_str!("../../tests/check-gateway-https.py")])
                .arg(root.join("caddy/pki/authorities/local/root.crt")).arg(&config.urls()[0]).status().unwrap();
            assert!(check.success());
        }
        };
        check_gateway();
        let worker=Command::new(&state.python).args(["-c","import time;time.sleep(60)"]).spawn().unwrap();
        let worker_pid=worker.id();state.processes.lock().unwrap().worker=Some(worker);
        let new=NetworkSettings{port:free_port(),..Default::default()};
        let snapshot=apply_network_settings(&state,new.clone()).unwrap();assert!(snapshot.api_running);assert_eq!(snapshot.settings,new);
        assert_ne!(state.processes.lock().unwrap().api.as_ref().unwrap().id(),original_pid);
        if gateway::load(&root).unwrap().is_some(){assert!(network_status(&state).unwrap().gateway_running);}
        check_gateway();

        let occupied=TcpListener::bind("127.0.0.1:0").unwrap();
        let busy=NetworkSettings{port:occupied.local_addr().unwrap().port(),..new.clone()};assert!(apply_network_settings(&state,busy).is_err());assert_eq!(state.network_settings().unwrap(),new);
        fs::write(root.join("server/api/fail-once"), "test").unwrap();
        let failing=NetworkSettings{port:free_port(),..new.clone()};
        assert!(apply_network_settings(&state,failing).is_err());
        let recovered=network_status(&state).unwrap();assert!(recovered.api_running);assert_eq!(recovered.settings,new);
        if gateway::load(&root).unwrap().is_some(){assert!(recovered.gateway_running);}
        check_gateway();
        {let mut p=state.processes.lock().unwrap();let worker=p.worker.as_mut().unwrap();assert_eq!(worker.id(),worker_pid);assert!(worker.try_wait().unwrap().is_none());}
        drop(state);fs::remove_dir_all(root).unwrap();
    }

    #[test]
    fn orphan_recovery_only_matches_manager_owned_commands() {
        let data_root = PathBuf::from("/tmp/KNU Server Manager data");
        assert!(managed_command_matches("gateway", &format!("caddy run --config {}", data_root.join("config/Caddyfile").display()), &data_root));
        assert!(!managed_command_matches("gateway", "caddy run --config /other/Caddyfile", &data_root));
        assert!(managed_command_matches(
            "postgres",
            &format!("postgres -D {} -p 55433", data_root.join("postgres").display()),
            &data_root,
        ));
        assert!(managed_command_matches(
            "worker",
            "python -m arq workers.arq_worker.WorkerSettings",
            &data_root,
        ));
        assert!(!managed_command_matches(
            "postgres",
            "/opt/postgres -D /tmp/unrelated -p 55433",
            &data_root,
        ));
        assert!(!managed_command_matches(
            "api",
            "python -m uvicorn another.main:app --port 8000",
            &data_root,
        ));
    }
}

fn stop_child(child: &mut Option<Child>) {
    if let Some(mut process) = child.take() {
        let _ = process.kill();
        let _ = process.wait();
    }
}

#[tauri::command]
pub async fn stop_server(app:AppHandle)->Result<(),String>{dispatch_server_operation(app,false).await}

pub(crate) fn shutdown_managed_server(state: &ManagerState) -> Result<(), String> {
    stop_managed_server(state, false)
}

fn stop_managed_server(state: &ManagerState, cleanup_crawl: bool) -> Result<(), String> {
    let mut p = state
        .processes
        .lock()
        .map_err(|_| "process state lock failed")?;
    let had_managed_process = child_running(&mut p.worker)
        || child_running(&mut p.api)
        || child_running(&mut p.redis)
        || child_running(&mut p.postgres);
    stop_child(&mut p.gateway);
    stop_child(&mut p.worker);
    if cleanup_crawl && had_managed_process {
        cleanup_interrupted_crawl(state);
    }
    stop_child(&mut p.api);
    stop_embedded_child(&mut p.redis);
    stop_embedded_child(&mut p.postgres);
    state.persist_process_ids(&p);
    push_log(&state.logs, "[manager] server stopped".into());
    Ok(())
}

#[tauri::command]
pub fn clear_logs(state: tauri::State<ManagerState>) {
    if let Ok(mut logs) = state.logs.lock() {
        logs.clear();
    }
}

#[tauri::command]
pub fn open_auth_url(url: String) -> Result<(), String> {
    if url != "https://auth.openai.com/codex/device" {
        return Err("허용되지 않은 인증 주소입니다.".into());
    }
    open_web_url(&url)
}

#[tauri::command]
pub fn open_external_url(url: String) -> Result<(), String> {
    if !(url.starts_with("https://") || url.starts_with("http://"))
        || url.contains(['\r', '\n'])
        || url.len() > 4096
    {
        return Err("허용되지 않은 외부 주소입니다.".into());
    }
    open_web_url(&url)
}

fn open_web_url(url: &str) -> Result<(), String> {
    #[cfg(target_os = "macos")]
    let status = Command::new("open").arg(url).status();
    #[cfg(target_os = "windows")]
    let status = Command::new("explorer.exe").arg(url).status();
    #[cfg(target_os = "linux")]
    let status = Command::new("xdg-open").arg(url).status();
    status
        .map_err(|error| format!("외부 창을 열지 못했습니다: {error}"))?
        .success()
        .then_some(())
        .ok_or_else(|| "외부 창을 열지 못했습니다.".into())
}
