import {invoke} from '@tauri-apps/api/core';
import {listen} from '@tauri-apps/api/event';
import {ProviderDownloads,bindProviderInstall,type ConnectionPresentation} from '../shared/model-providers/providers';
import '../shared/model-providers/providers.css';
const downloads=new ProviderDownloads({run:(id,request)=>invoke('model_providers_run',{id,request}),
  cancel:id=>invoke('model_providers_cancel',{id}),listen:receive=>listen('model-providers-progress',event=>receive(event.payload))});
const statuses = new WeakMap<HTMLSelectElement, { provider: string; status: ConnectionPresentation }>();

export function updateProviderStatus(select: HTMLSelectElement, status: ConnectionPresentation) {
  if (!select.isConnected) return;
  statuses.set(select, { provider: select.value, status });
  select.dispatchEvent(new Event('provider-status'));
}

export function bindModelProvider(select:HTMLSelectElement,options:Parameters<typeof bindProviderInstall>[2]){
  return bindProviderInstall(select,downloads,{
    ...options,
    liveStatus: true,
    externalStatus: value => {
      const current = statuses.get(select);
      if (value === select.value && current?.provider === value) return current.status;
    },
  });
}
