use serde::{Deserialize, Serialize};
use std::{
    fs,
    io::{BufRead, BufReader, Read},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::Mutex,
    thread,
};

const RELEASE: &str = include_str!("../../../api/tools/managed_office_release.json");

#[derive(Deserialize)]
struct Release {
    version: String,
    sha256: String,
    #[serde(rename = "bundleRevision")]
    bundle_revision: u32,
}

#[derive(Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
enum Phase {
    Pending,
    Preparing,
    Ready,
    Failed,
}

#[derive(Clone, Serialize)]
pub(crate) struct OfficeSetup {
    phase: Phase,
    message: String,
}

impl OfficeSetup {
    fn new(phase: Phase, message: impl Into<String>) -> Self {
        Self {
            phase,
            message: message.into(),
        }
    }
}

pub(crate) struct ManagedOffice {
    data_root: PathBuf,
    release: Release,
    setup: Mutex<OfficeSetup>,
}

impl ManagedOffice {
    pub(crate) fn new(data_root: &Path) -> Self {
        Self {
            data_root: data_root.into(),
            release: serde_json::from_str(RELEASE).expect("invalid managed Office release"),
            setup: Mutex::new(OfficeSetup::new(
                Phase::Pending,
                "KNU 전용 LibreOffice를 확인하고 있습니다.",
            )),
        }
    }

    fn installed_root(&self) -> Option<PathBuf> {
        let root = self
            .data_root
            .canonicalize()
            .ok()?
            .join("runtime/libreoffice")
            .join(&self.release.version);
        let contents = root.join("LibreOffice.app/Contents");
        if contents.canonicalize().ok()? != contents
            || !["MacOS/soffice", "Resources/java/libreoffice.jar"]
                .iter()
                .all(|relative| {
                    let file = contents.join(relative);
                    file.is_file()
                        && file
                            .canonicalize()
                            .is_ok_and(|resolved| resolved.starts_with(&contents))
                })
            || fs::read_to_string(root.join(".archive-sha256"))
                .ok()?
                .trim()
                != self.release.sha256
            || fs::read_to_string(root.join(".bundle-revision"))
                .ok()?
                .trim()
                .parse::<u32>()
                .ok()?
                != self.release.bundle_revision
        {
            return None;
        }
        Some(contents)
    }

    pub(crate) fn require_root(&self) -> Result<PathBuf, String> {
        self.installed_root()
            .ok_or_else(|| "대시보드에서 KNU 전용 LibreOffice 준비를 완료해 주세요.".into())
    }

    pub(crate) fn status(&self) -> OfficeSetup {
        let setup = self.setup.lock().unwrap_or_else(|error| error.into_inner());
        if setup.phase == Phase::Preparing {
            return setup.clone();
        }
        if self.installed_root().is_some() {
            return OfficeSetup::new(
                Phase::Ready,
                format!("LibreOffice {} 준비 완료", self.release.version),
            );
        }
        if setup.phase == Phase::Ready {
            return OfficeSetup::new(
                Phase::Failed,
                "KNU 전용 LibreOffice 파일을 찾을 수 없습니다.",
            );
        }
        setup.clone()
    }

    pub(crate) fn begin(&self) -> bool {
        let mut setup = self.setup.lock().unwrap_or_else(|error| error.into_inner());
        if setup.phase == Phase::Preparing || self.installed_root().is_some() {
            return false;
        }
        *setup = OfficeSetup::new(
            Phase::Preparing,
            "KNU 전용 LibreOffice를 준비하고 있습니다.",
        );
        true
    }

    fn update(&self, phase: Phase, message: impl Into<String>) {
        if let Ok(mut setup) = self.setup.lock() {
            *setup = OfficeSetup::new(phase, message);
        }
    }

    pub(crate) fn prepare(&self, python: &Path, api_root: &Path) -> Result<(), String> {
        let result = self.run_installer(python, api_root);
        match &result {
            Ok(()) => self.update(Phase::Ready, ""),
            Err(error) => self.update(Phase::Failed, error),
        }
        result
    }

    fn run_installer(&self, python: &Path, api_root: &Path) -> Result<(), String> {
        let mut child = Command::new(python)
            .args(["-B", "tools/managed_office.py", "--data-root"])
            .arg(&self.data_root)
            .current_dir(api_root)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|error| format!("LibreOffice 준비를 시작할 수 없습니다. {error}"))?;
        let mut stderr = child.stderr.take().expect("piped stderr");
        let diagnostics = thread::spawn(move || {
            let mut text = String::new();
            let _ = stderr.read_to_string(&mut text);
            text
        });
        let stdout = child.stdout.take().expect("piped stdout");
        for line in BufReader::new(stdout).lines().map_while(Result::ok) {
            self.update(Phase::Preparing, line);
        }
        let exit = child
            .wait()
            .map_err(|error| format!("LibreOffice 준비 결과를 확인할 수 없습니다. {error}"))?;
        let details = diagnostics.join().unwrap_or_default();
        if !exit.success() {
            return Err(format!("LibreOffice 준비 실패. {}", details.trim()));
        }
        self.require_root().map(|_| ())
    }
}
