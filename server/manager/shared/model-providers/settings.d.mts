import type {ModelSelection,Role} from './connections';
export function selectedRoles(roles:Role[],read:(role:Role)=>{checked:boolean;value:string}):Partial<Record<Role,string>>;
export function saveCodmesSelection(value:ModelSelection,request:(operation:string,payload:unknown)=>Promise<unknown>):Promise<void>;
