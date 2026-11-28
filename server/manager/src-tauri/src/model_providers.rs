#[path = "../../shared/model-providers/native.rs"]
pub mod bridge;
use tauri::{Emitter, Manager};

#[tauri::command]
pub async fn model_providers_run(app:tauri::AppHandle,id:String,request:serde_json::Value)->Result<serde_json::Value,String>{
    let worker_app=app.clone();
    tauri::async_runtime::spawn_blocking(move||{
        let manager=worker_app.state::<crate::manager::ManagerState>();
        let (node,script,root)=manager.model_providers_paths()?;
        worker_app.state::<bridge::ProviderController>().run(&node,&script,&root,id,request,|event|{let _=worker_app.emit("model-providers-progress",event);})
    }).await.map_err(|e|e.to_string())?
}
#[tauri::command]
pub fn model_providers_cancel(controller:tauri::State<'_,bridge::ProviderController>,id:String)->Result<(),String>{controller.cancel(&id)}
