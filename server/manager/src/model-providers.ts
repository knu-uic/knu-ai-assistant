import {invoke} from '@tauri-apps/api/core';
import {listen} from '@tauri-apps/api/event';
import {ProviderDownloads,bindProviderInstall} from '../shared/model-providers/providers';
import '../shared/model-providers/providers.css';
const downloads=new ProviderDownloads({run:(id,request)=>invoke('model_providers_run',{id,request}),
  cancel:id=>invoke('model_providers_cancel',{id}),listen:receive=>listen('model-providers-progress',event=>receive(event.payload))});
export function bindModelProvider(select:HTMLSelectElement,options:Parameters<typeof bindProviderInstall>[2]){
  return bindProviderInstall(select,downloads,options);
}
