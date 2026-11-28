//! A cancellable JSON-lines bridge to the packaged Node setup worker.
use serde_json::Value;
use std::{collections::HashMap, io::{BufRead, BufReader, Write}, path::Path, process::{ChildStdin, Command, Stdio}, sync::{Arc, Mutex}};

#[derive(Default)]
pub struct ProviderController {
    inputs: Mutex<HashMap<String, Arc<Mutex<ChildStdin>>>>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, sync::mpsc, thread, time::{Duration,SystemTime,UNIX_EPOCH}};
    #[test]
    fn worker_progress_and_cancellation_use_stdin_without_killing_other_servers() {
        let root=std::env::temp_dir().join(format!("model-providers-{}-{}",std::process::id(),SystemTime::now().duration_since(UNIX_EPOCH).unwrap().as_nanos()));
        fs::create_dir_all(&root).unwrap();
        let script=root.join("peer.mjs");
        fs::write(&script,r#"import {createInterface} from 'node:readline';
const lines=createInterface({input:process.stdin});let started=false;
lines.on('line',line=>{const value=JSON.parse(line);if(value.cancel){console.log(JSON.stringify({error:'cancelled'}));lines.close();process.stdin.destroy();}
else if(!started){started=true;console.log(JSON.stringify({progress:{message:'waiting'}}));}});"#).unwrap();
        let controller=Arc::new(ProviderController::default());let worker=controller.clone();let folder=root.clone();
        let (send,receive)=mpsc::channel();
        let task=thread::spawn(move||worker.run(Path::new("node"),&script,&folder,"native-test".into(),serde_json::json!({"action":"test"}),|event|{send.send(event).unwrap();}));
        let progress=receive.recv_timeout(Duration::from_secs(10)).expect("setup progress");
        assert_eq!(progress["id"],"native-test");
        controller.cancel("native-test").unwrap();
        assert_eq!(task.join().unwrap().unwrap_err(),"cancelled");
        assert!(controller.inputs.lock().unwrap().is_empty());
        fs::remove_dir_all(root).unwrap();
    }
}
impl ProviderController {
    pub fn cancel(&self, id: &str) -> Result<(), String> {
        if let Some(input) = self.inputs.lock().map_err(|e| e.to_string())?.get(id) {
            writeln!(input.lock().map_err(|e| e.to_string())?, "{{\"cancel\":true}}")
                .map_err(|e| e.to_string())?;
        }
        Ok(())
    }
    pub fn run(&self, node: &Path, script: &Path, root: &Path, id: String, request: Value, progress: impl Fn(Value)) -> Result<Value, String> {
        if id.is_empty() || id.len() > 80 || !id.chars().all(|c| c.is_ascii_alphanumeric() || c == '-') {
            return Err("Invalid setup request ID.".into());
        }
        let mut inputs = self.inputs.lock().map_err(|e| e.to_string())?;
        if !inputs.is_empty() { return Err("다른 모델 프로그램 작업이 진행 중입니다.".into()); }
        let mut command = Command::new(node);
        command.arg(script).env("MODEL_PROVIDERS_ROOT", root).stdin(Stdio::piped()).stdout(Stdio::piped()).stderr(Stdio::null());
        #[cfg(target_os = "windows")]
        { use std::os::windows::process::CommandExt; command.creation_flags(0x08000000); }
        let mut child = command.spawn().map_err(|e| format!("모델 프로그램 실행 환경을 시작하지 못했습니다: {e}"))?;
        let mut input = child.stdin.take().ok_or("Missing setup input")?;
        if let Err(error) = writeln!(input, "{}", request) { let _ = child.kill(); let _ = child.wait(); return Err(error.to_string()); }
        inputs.insert(id.clone(), Arc::new(Mutex::new(input)));
        drop(inputs);
        let output = child.stdout.take().ok_or("Missing setup output")?;
        let mut result = Err("모델 프로그램 프로그램이 결과 없이 종료되었습니다.".into());
        for line in BufReader::new(output).lines() {
            let Ok(line) = line else { break; };
            let Ok(value) = serde_json::from_str::<Value>(&line) else { continue; };
            if let Some(event) = value.get("progress") { progress(serde_json::json!({"id":id,"progress":event})); }
            if let Some(value) = value.get("result") { result = Ok(value.clone()); break; }
            if let Some(error) = value.get("error").and_then(Value::as_str) { result = Err(error.to_owned()); break; }
        }
        self.inputs.lock().map_err(|e| e.to_string())?.remove(&id);
        // Closing stdin also lets a worker that could not parse its request exit.
        let _ = child.wait();
        result
    }
}
