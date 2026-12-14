"""Lazy MinerU Pro runtime: MLX on Apple Silicon, Transformers elsewhere.

Original pinned weights, official clients and sampling defaults.
Only OCR/layout/table recognition runs here; figure semantics belong to the
answer model. Model objects are released after each operation.
"""
from __future__ import annotations
import gc
import hashlib
import importlib.util
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile
from contextlib import contextmanager
from dataclasses import replace
from pathlib import Path
from threading import RLock
from time import monotonic

MODEL_ID = 'opendatalab/MinerU2.5-Pro-2605-1.2B'
MODEL_REVISION = '08aaea840498d49ce16247b6263196cf02814885'
MODEL_FILES = ('config.json','model.safetensors','tokenizer.json','chat_template.jinja')
BUNDLE_MANIFEST = 'model-manifest.json'
VERSION = 4
MLX_CACHE_LIMIT = 256 * 1024 * 1024
_LOCK = RLock()
_LOADED = False
_PROCESS = None


def backend(system=None, machine=None):
    system=platform.system() if system is None else system
    machine=platform.machine() if machine is None else machine
    return 'mlx' if system=='Darwin' and machine.lower() in {'arm64','aarch64'} else 'transformers'


def supported():
    if os.getenv('PDF_MINERU_PYTHON'):
        return Path(os.environ['PDF_MINERU_PYTHON']).is_file()
    dependencies=['transformers','mineru_vl_utils']
    dependencies+=['mlx','mlx_vlm'] if backend()=='mlx' else ['torch','torchvision']
    return all(importlib.util.find_spec(name) is not None for name in dependencies)


def check_runtime():
    """Build/setup validation; import the selected engine without loading weights."""
    if not supported():raise RuntimeError('MinerU Pro 실행 라이브러리가 없습니다. 앱을 다시 설치하거나 setup을 실행하세요.')
    from mineru_vl_utils import MinerUClient
    if backend()=='mlx':
        import mlx.core
        from mlx_vlm import generate
        from mineru_vl_utils.mlx_compat import load_mlx_model
    else:
        from transformers import AutoProcessor,Qwen2VLForConditionalGeneration
    return {'backend':backend(),'cache_limit_bytes':MLX_CACHE_LIMIT if backend()=='mlx' else None}


def bundled_model_path():
    return Path(__file__).resolve().parent/'models'/'mineru'/MODEL_REVISION


def managed_model_root():
    value = os.getenv('KNU_MANAGED_MINERU_ROOT')
    return Path(value).expanduser() if value else None


def _required_files(path):
    if not all((path/name).is_file() and (path/name).stat().st_size>0 for name in MODEL_FILES):
        raise RuntimeError('MinerU Pro 모델 파일이 없습니다. 앱을 다시 설치하거나 개발 환경 setup을 실행하세요.')
    return path


def validate_bundle(path, *, hashes=False):
    path=Path(path)
    try:
        manifest=json.loads((path/BUNDLE_MANIFEST).read_text(encoding='utf-8'))
        if manifest.get('model')!=MODEL_ID or manifest.get('revision')!=MODEL_REVISION or manifest.get('schemaVersion')!=1:
            raise ValueError('model/revision mismatch')
        files=manifest['files']
        if not all(name in files for name in MODEL_FILES):raise ValueError('incomplete manifest')
        for name,record in files.items():
            if Path(name).name!=name or name in ('.','..') or '/' in name or '\\' in name:raise ValueError('invalid filename')
            file=path/name
            if file.is_symlink() or not file.is_file() or file.stat().st_size!=record['bytes'] or record['bytes']<=0:
                raise ValueError('missing or incomplete file: '+name)
            if hashes and _sha256(file)!=record['sha256']:raise ValueError('checksum mismatch: '+name)
        _required_files(path)
        return manifest
    except (OSError,ValueError,KeyError,TypeError) as error:
        raise RuntimeError('동봉된 MinerU 모델이 누락되거나 손상되었습니다. 앱을 다시 설치하세요: '+str(error)) from error


def _sha256(file):
    digest=hashlib.sha256()
    with open(file,'rb') as stream:
        for chunk in iter(lambda:stream.read(8*1024*1024),b''):digest.update(chunk)
    return digest.hexdigest()


def model_path():
    custom = os.getenv('PDF_MINERU_MODEL_PATH')
    if custom:
        path = Path(custom).expanduser()
        if path.resolve().name != MODEL_REVISION:
            raise RuntimeError('PDF_MINERU_MODEL_PATH는 고정 리비전 snapshot 디렉터리여야 합니다.')
        if (path/BUNDLE_MANIFEST).exists():validate_bundle(path)
        return _required_files(path)
    managed = managed_model_root()
    if managed is not None:
        try:
            validate_bundle(managed / MODEL_REVISION)
        except RuntimeError:
            pass
        else:
            return managed / MODEL_REVISION
    bundled=bundled_model_path()
    if bundled.parent.exists():
        validate_bundle(bundled)
        return bundled
    if managed is not None:
        raise RuntimeError('OCR을 사용하려면 모델 설정에서 MinerU Pro를 다운로드하세요.')
    from huggingface_hub import snapshot_download
    # Reuse a completed shared checkpoint even when an app gives other models
    # a private HF_HOME. Public document weights need not be duplicated per app.
    shared=Path.home()/'.cache/huggingface/hub'/('models--'+MODEL_ID.replace('/','--'))/'snapshots'/MODEL_REVISION
    if all((shared/name).is_file() for name in MODEL_FILES):return _required_files(shared)
    return Path(snapshot_download(MODEL_ID, revision=MODEL_REVISION,
        local_files_only=True,
        allow_patterns=['*.json','*.safetensors','*.jinja','*.txt','LICENSE*','README.md']))


def installed():
    try:
        path=model_path()
        _required_files(path)
        return True
    except (OSError, RuntimeError, ImportError):
        return False


def status():
    return {'model':MODEL_ID,'revision':MODEL_REVISION,'supported':supported(),
        'installed':installed(),'loaded':_LOADED,'runtime':'mineru-vl-utils-2.0.8 / '+('mlx-vlm-0.7.12' if backend()=='mlx' else 'transformers'),
        'backend':'mlx-metal' if backend()=='mlx' else 'transformers',
        'cache_limit_bytes':MLX_CACHE_LIMIT if backend()=='mlx' else None,
        'detail':'필요 시 로드하며 작업이 끝나면 모델 메모리를 해제합니다.'}


def prepare_cache():
    """Build/development setup only. Extraction never downloads weights."""
    try:return model_path()
    except (OSError,RuntimeError,ImportError):pass
    from huggingface_hub import snapshot_download
    return _required_files(Path(snapshot_download(MODEL_ID,revision=MODEL_REVISION,
        allow_patterns=['*.json','*.safetensors','*.jinja','*.txt','LICENSE*','README.md'])))


def prepare_bundle(root):
    """Publish self-contained, pinned weights before signing the installer."""
    root=Path(root);destination=root/MODEL_REVISION
    if destination.exists():
        manifest=validate_bundle(destination,hashes=True)
        return {**manifest,'path':str(destination.resolve())}
    source=prepare_cache()
    root.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.mineru-stage-',dir=root) as temporary:
        staged=Path(temporary)/MODEL_REVISION;staged.mkdir()
        files={}
        for original in sorted(source.iterdir()):
            if not original.is_file() or original.name==BUNDLE_MANIFEST:continue
            if original.suffix not in ('.json','.safetensors','.jinja','.txt','.md') and not original.name.startswith('LICENSE'):continue
            file=staged/original.name
            shutil.copyfile(original,file)
            files[file.name]={'bytes':file.stat().st_size,'sha256':_sha256(file)}
        manifest={'schemaVersion':1,'model':MODEL_ID,'revision':MODEL_REVISION,'files':files,'bytes':sum(file['bytes'] for file in files.values())}
        (staged/BUNDLE_MANIFEST).write_text(json.dumps(manifest,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
        validate_bundle(staged,hashes=True)
        staged.rename(destination)
    return {**manifest,'path':str(destination.resolve())}


def _release(torch):
    global _LOADED
    _LOADED=False
    gc.collect()
    if torch.backends.mps.is_available():torch.mps.empty_cache()
    if torch.cuda.is_available():torch.cuda.empty_cache()


@contextmanager
def _process_slot():
    """Bound model residency across document-worker subprocesses as well."""
    with open(Path(tempfile.gettempdir())/'codmes-mineru-pro.lock','a+b') as lock:
        if os.name=='nt':
            import msvcrt
            lock.seek(0);lock.write(b'0');lock.flush();lock.seek(0)
            msvcrt.locking(lock.fileno(),msvcrt.LK_LOCK,1)
        else:
            import fcntl
            fcntl.flock(lock.fileno(),fcntl.LOCK_EX)
        try:yield
        finally:
            if os.name=='nt':
                lock.seek(0);msvcrt.locking(lock.fileno(),msvcrt.LK_UNLCK,1)
            else:fcntl.flock(lock.fileno(),fcntl.LOCK_UN)


def repeated_output(token_ids,decode):
    """Catch long verbatim prose loops, without treating repeated HTML cells as a loop."""
    if len(token_ids)<64:return False
    for period in range(1,17):
        count=max(8,(64+period-1)//period);size=count*period
        if len(token_ids)<size:continue
        tail=token_ids[-size:];pattern=tail[-period:]
        if tail!=pattern*count:continue
        text=decode(pattern)
        if any(c.isalpha() for c in text) and not any(c in text for c in '<>{}[]'):
            return True
    return False

def _trace(event):
    target=os.getenv('PDF_MINERU_TRACE')
    if target:
        with open(target,'a',encoding='utf-8') as log:log.write(json.dumps(event,ensure_ascii=False)+'\n')


def _detect_layout(client, source):
    from PIL import Image

    canvas_width, canvas_height = client.helper.layout_image_size
    scale = min(canvas_width / source.width, canvas_height / source.height)
    width = max(1, round(source.width * scale))
    height = max(1, round(source.height * scale))
    if (width, height) == (canvas_width, canvas_height):
        return client.layout_detect(source, scored=False)

    # Keep the model's fixed input size without stretching the source content.
    left, top = (canvas_width - width) // 2, (canvas_height - height) // 2
    canvas = Image.new("RGB", (canvas_width, canvas_height), "white")
    canvas.paste(source.resize((width, height), Image.Resampling.BICUBIC), (left, top))
    layout = []
    for block in client.layout_detect(canvas, scored=False):
        x1, y1, x2, y2 = block.bbox
        source_bbox = [
            max(0.0, (x1 * canvas_width - left) / width),
            max(0.0, (y1 * canvas_height - top) / height),
            min(1.0, (x2 * canvas_width - left) / width),
            min(1.0, (y2 * canvas_height - top) / height),
        ]
        if source_bbox[0] < source_bbox[2] and source_bbox[1] < source_bbox[3]:
            block.bbox = source_bbox
            layout.append(block)
    return layout


def _read_blocks(client,image,layout_only,trace,*,allow_partial=False):
    layout=_detect_layout(client,image)
    retries=[]
    failures=[]
    if not layout_only:
        images,prompts,params,indices=client.helper.prepare_for_extract(image,layout,image_analysis=False)
        skipped=set()
        for position,(region,prompt,param,index) in enumerate(zip(images,prompts,params,indices)):
            kind=layout[index].type
            is_margin = kind in {'header','footer'}
            if allow_partial and param is not None and is_margin and max(region.size)<=360:
                # A small page-margin region can contain a logo or icon categorized as text.
                param=replace(param,max_new_tokens=min(param.max_new_tokens or 256,256))
            trace({'event':'region_recognition','block_index':index,'kind':kind,'bbox':layout[index].bbox})
            try:
                content=_recognize_region(client,region,prompt,param,index,retries,trace)
            except ValueError as error:
                reason=getattr(error,'reason',None)
                if not allow_partial or reason not in {'length','repetition','timeout'}:raise
                failure={'block_index':index,'kind':kind,'reason':reason}
                failures.append(failure);trace({'event':'region_failed',**failure})
                if reason=='timeout':
                    skipped.update(indices[position:])
                    break
                skipped.add(index)
                continue
            if allow_partial and is_margin and isinstance(content,str) and content.strip() == "[Non-Text]":
                # The SDK clears this marker but keeps the empty header/footer box.
                # Drop the explicit non-text result before it appears to be failed OCR.
                skipped.add(index)
                trace({'event':'non_text_margin','block_index':index,'kind':kind,'bbox':layout[index].bbox})
                continue
            layout[index].content=content
        layout=[block for index,block in enumerate(layout) if index not in skipped]
        layout=client.helper.post_process(layout)
    return [dict(block) for block in layout],retries,failures


def _recognize_region(client,region,prompt,param,index,retries,trace):
    try:
        return client.client.predict(region,prompt,param)
    except ValueError as error:
        if getattr(error,'reason',None)!='repetition' or max(region.size)>=1600:raise
        from PIL import Image
        scale=min(4,1600/max(region.size))
        enlarged=region.resize((round(region.width*scale),round(region.height*scale)),Image.Resampling.LANCZOS)
        retry={'block_index':index,'reason':'repetition','source_size':list(region.size),'retry_size':list(enlarged.size)}
        retries.append(retry);trace({'event':'region_retry',**retry})
        return client.client.predict(enlarged,prompt,param)


class _MlxGenerationGuard:
    def __init__(self,eos,decode,deadline):
        self.eos=eos;self.decode=decode;self.deadline=deadline;self.tokens=[];self.reason=None

    def __call__(self,token):
        if self.eos(token):return True
        self.tokens.append(int(token))
        if monotonic()>self.deadline:self.reason='timeout';return True
        if len(self.tokens)>=64 and len(self.tokens)%16==0 and repeated_output(self.tokens,self.decode):
            self.reason='repetition';return True
        return False


def _extract_mlx(image, *, layout_only=False, allow_partial=False):
    global _LOADED
    import mlx.core as mx
    from mineru_vl_utils import MinerUClient
    from mineru_vl_utils.mlx_compat import load_mlx_model
    from loguru import logger
    logger.disable('mineru_vl_utils')
    started=monotonic();deadline=started+float(os.getenv('PDF_MINERU_PAGE_TIMEOUT','240'))
    with _LOCK:
        model=processor=client=None;calls=[];previous_limit=mx.set_cache_limit(MLX_CACHE_LIMIT)
        mx.reset_peak_memory()
        try:
            model,processor=load_mlx_model(str(model_path()),local_files_only=True)
            client=MinerUClient(backend='mlx-engine',model=model,processor=processor,
                image_analysis=False,batch_size=1,max_concurrency=1,use_tqdm=False,scored=False)
            mx.synchronize();_LOADED=True;original=client.client.generate
            _trace({'event':'loaded','seconds':monotonic()-started,'image_size':list(image.size),
                'device':'mlx','dtype':'bfloat16','cache_limit_bytes':MLX_CACHE_LIMIT})
            def completed_generate(*args,**kwargs):
                tick=monotonic();tokenizer=processor.tokenizer if hasattr(processor,'tokenizer') else processor
                eos=tokenizer.stopping_criteria;eos.reset(model.config.eos_token_id)
                guard=_MlxGenerationGuard(eos,lambda ids:tokenizer.decode(ids,skip_special_tokens=True),deadline)
                call={'call':len(calls)+1,'prompt_tail':kwargs.get('prompt','')[-600:],'max_new_tokens':kwargs.get('max_tokens')}
                _trace({'event':'generate_start','elapsed_seconds':tick-started,**call})
                kwargs['stopping_criteria']=guard
                try:response=original(*args,**kwargs)
                finally:tokenizer.stopping_criteria=eos
                mx.synchronize()
                call.update(prompt_tokens=response.prompt_tokens,generated_tokens=response.generation_tokens,
                    finish_reason=guard.reason or response.finish_reason,seconds=monotonic()-tick,output_tail=response.text[-600:])
                calls.append(call);_trace({'event':'generate_end',**call})
                if call['finish_reason']!='stop':
                    error=ValueError('MinerU '+str(call['finish_reason'])+': '+str(call['generated_tokens'])+' tokens / '+str(round(call['seconds'],2))+'s / call '+str(call['call']))
                    error.reason=call['finish_reason'];error.metrics={'calls':calls,'seconds':monotonic()-started,'device':'mlx'}
                    raise error
                return response
            client.client.generate=completed_generate
            blocks,retries,failures=_read_blocks(client,image,layout_only,_trace,allow_partial=allow_partial)
            return {'blocks':blocks,'region_failures':failures,'metrics':{'recognition_calls':len(calls),
                'prompt_tokens':sum(c['prompt_tokens'] for c in calls),'generated_tokens':sum(c['generated_tokens'] for c in calls),
                'seconds':monotonic()-started,'device':'mlx','backend':'mlx-engine','cache_limit_bytes':MLX_CACHE_LIMIT,
                'metal_peak_memory_bytes':mx.get_peak_memory(),'calls':calls,'region_retries':retries}}
        finally:
            if client is not None and 'original' in locals():client.client.generate=original
            model=processor=client=None
            if 'original' in locals():del original
            _LOADED=False;gc.collect();mx.synchronize();mx.clear_cache();mx.set_cache_limit(previous_limit)


def _extract_local(image, *, layout_only=False, allow_partial=False):
    """Only completed recognition calls contribute blocks."""
    global _LOADED
    if not supported():
        raise RuntimeError('MinerU Pro 런타임이 없습니다. 문서 OCR 의존성을 설치하세요.')
    if image.width*image.height>25_000_000:
        raise ValueError('문서 이미지가 25MP 한도를 초과했습니다.')
    return (_extract_mlx if backend()=='mlx' else _extract_torch)(image,layout_only=layout_only,allow_partial=allow_partial)


def _extract_torch(image, *, layout_only=False, allow_partial=False):
    global _LOADED
    import torch
    from transformers import AutoProcessor,Qwen2VLForConditionalGeneration,StoppingCriteria,StoppingCriteriaList
    from mineru_vl_utils import MinerUClient
    from loguru import logger
    logger.disable('mineru_vl_utils')
    started=monotonic()
    deadline=started+float(os.getenv('PDF_MINERU_PAGE_TIMEOUT','240'))
    with _LOCK:
        path=model_path()
        device='cuda' if torch.cuda.is_available() else 'mps' if torch.backends.mps.is_available() else 'cpu'
        dtype=torch.bfloat16 if device=='mps' or device=='cuda' and torch.cuda.is_bf16_supported() else torch.float32
        model=processor=client=None
        calls=[]
        try:
            torch.set_num_threads(int(os.getenv('PDF_MINERU_CPU_THREADS','4')))
            model=Qwen2VLForConditionalGeneration.from_pretrained(str(path),dtype=dtype,local_files_only=True,
                attn_implementation='sdpa',trust_remote_code=False).to(device).eval()
            processor=AutoProcessor.from_pretrained(str(path),use_fast=True,trust_remote_code=False,local_files_only=True)
            client=MinerUClient(backend='transformers',model=model,processor=processor,
                image_analysis=False,batch_size=1,max_concurrency=1,use_tqdm=False,scored=False)
            _LOADED=True
            original=model.generate
            trace=_trace
            trace({'event':'loaded','seconds':monotonic()-started,'image_size':list(image.size),'device':device,'dtype':str(dtype)})
            class GenerationStop(StoppingCriteria):
                def __init__(self,start):self.start=start;self.reason=None
                def __call__(self,input_ids,scores,**kwargs):
                    if monotonic()>deadline:self.reason='timeout';return True
                    generated=input_ids.shape[-1]-self.start
                    if generated>=64 and generated%16==0:
                        ids=input_ids[0,self.start:].cpu().tolist()
                        if repeated_output(ids,lambda values:processor.tokenizer.decode(values,skip_special_tokens=True)):
                            self.reason='repetition';return True
                    return False
            def completed_generate(*args,**kwargs):
                tick=monotonic();length=kwargs['input_ids'].shape[-1]
                prompt=processor.tokenizer.decode(kwargs['input_ids'][0].cpu().tolist(),skip_special_tokens=True)
                call={'call':len(calls)+1,'prompt_tokens':length,'prompt_tail':prompt[-600:],
                    'max_new_tokens':kwargs.get('max_new_tokens'),'image_grid':kwargs.get('image_grid_thw').cpu().tolist() if kwargs.get('image_grid_thw') is not None else None}
                trace({'event':'generate_start','elapsed_seconds':tick-started,**call})
                stop=GenerationStop(length)
                kwargs['stopping_criteria']=StoppingCriteriaList([stop])
                with torch.inference_mode():result=original(*args,**kwargs)
                ids=result[0,length:].cpu().tolist()
                eos=model.generation_config.eos_token_id
                eos=[eos] if isinstance(eos,int) else eos
                complete=bool(ids and ids[-1] in (eos or []))
                call.update(generated_tokens=len(ids),finish_reason='stop' if complete else stop.reason or 'length',
                    seconds=monotonic()-tick,output_tail=processor.tokenizer.decode(ids[-200:],skip_special_tokens=True))
                calls.append(call);trace({'event':'generate_end',**call})
                if not complete:
                    error=ValueError('MinerU '+call['finish_reason']+': '+str(len(ids))+' tokens / '+str(round(call['seconds'],2))+'s / call '+str(call['call']))
                    error.reason=call['finish_reason']
                    error.metrics={'calls':calls,'seconds':monotonic()-started,'device':device}
                    raise error
                return result
            model.generate=completed_generate
            with torch.inference_mode():
                blocks,retries,failures=_read_blocks(client,image,layout_only,trace,allow_partial=allow_partial)
            # Recognition is complete, but this is not a claim of optical accuracy.
            return {'blocks':blocks,'region_failures':failures,'metrics':{'recognition_calls':len(calls),
                'prompt_tokens':sum(c['prompt_tokens'] for c in calls),
                'generated_tokens':sum(c['generated_tokens'] for c in calls),
                'seconds':monotonic()-started,'device':device,'backend':'transformers','calls':calls,'region_retries':retries}}
        finally:
            # Break the instrumentation closure before releasing GPU weights.
            if model is not None and 'original' in locals():model.generate=original
            model=processor=client=None
            if 'original' in locals():del original
            _release(torch)


def extract(image, *, layout_only=False, allow_partial=False):
    """Own a bounded child so GPU/model tensors cannot survive the operation."""
    global _PROCESS,_LOADED
    if not supported():raise RuntimeError('MinerU Pro 런타임이 없습니다. 문서 OCR 의존성을 설치하세요.')
    if image.width*image.height>25_000_000:raise ValueError('문서 이미지가 25MP 한도를 초과했습니다.')
    with _LOCK,_process_slot(),tempfile.TemporaryDirectory(prefix='mineru-pro-') as temporary:
        folder=Path(temporary);source=folder/'page.png';output=folder/'result.json'
        image.convert('RGB').save(source)
        command=[os.getenv('PDF_MINERU_PYTHON') or sys.executable,str(Path(__file__).resolve()),'--input',str(source),'--output',str(output)]
        if layout_only:command.append('--layout-only')
        if allow_partial:command.append('--allow-partial')
        started=monotonic()
        try:
            _PROCESS=subprocess.Popen(command,stdout=subprocess.PIPE,stderr=subprocess.PIPE)
            _LOADED=True
            try:stdout,stderr=_PROCESS.communicate(timeout=float(os.getenv('PDF_MINERU_PAGE_TIMEOUT','240'))+30)
            except subprocess.TimeoutExpired:
                _PROCESS.kill();_PROCESS.communicate()
                raise ValueError('MinerU 작업 시간 한도에 도달했습니다.') from None
            if _PROCESS.returncode or not output.exists():
                raise RuntimeError('MinerU 인식 프로세스 실패: '+stderr.decode(errors='replace')[-1200:])
            result=json.loads(output.read_text())
            if result.get('error'):
                error=ValueError(result['error']);error.metrics=result.get('metrics',{});raise error
            result['metrics']['process_seconds']=monotonic()-started
            return result
        finally:
            if _PROCESS is not None and _PROCESS.poll() is None:
                _PROCESS.kill();_PROCESS.communicate()
            _PROCESS=None;_LOADED=False


def unload():
    process=_PROCESS
    if process is not None and process.poll() is None:process.terminate()


def _main():
    import argparse,threading,time
    parser=argparse.ArgumentParser();parser.add_argument('--input');parser.add_argument('--output');parser.add_argument('--layout-only',action='store_true')
    parser.add_argument('--allow-partial',action='store_true')
    parser.add_argument('--prepare-model',type=Path);parser.add_argument('--prepare-model-cache',action='store_true');parser.add_argument('--verify-model',type=Path)
    parser.add_argument('--check-runtime',action='store_true')
    args=parser.parse_args()
    if args.check_runtime:
        diagnostics=check_runtime()
        if not (args.prepare_model or args.prepare_model_cache):print(json.dumps(diagnostics));return
    if args.prepare_model:
        print(json.dumps(prepare_bundle(args.prepare_model),ensure_ascii=False));return
    if args.prepare_model_cache:
        print(json.dumps({'model':MODEL_ID,'revision':MODEL_REVISION,'path':str(prepare_cache())}));return
    if args.verify_model:
        print(json.dumps(validate_bundle(args.verify_model,hashes=True)));return
    if not args.input or not args.output:parser.error('--input and --output are required for extraction')
    import psutil
    from PIL import Image
    parent=os.getppid()
    def watch_parent():
        while True:
            time.sleep(1)
            if os.getppid()!=parent or not psutil.pid_exists(parent):os._exit(1)
    threading.Thread(target=watch_parent,daemon=True).start()
    try:
        with Image.open(args.input) as image:result=_extract_local(image.convert('RGB'),layout_only=args.layout_only,allow_partial=args.allow_partial)
        if os.name=='nt':
            result['metrics']['worker_peak_rss_bytes']=psutil.Process().memory_info().peak_wset
        else:
            import resource
            result['metrics']['worker_peak_rss_bytes']=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss*(1 if sys.platform=='darwin' else 1024)
    except Exception as error:result={'error':f'{type(error).__name__}: {error}','metrics':getattr(error,'metrics',{})}
    Path(args.output).write_text(json.dumps(result,ensure_ascii=False))


if __name__=='__main__':_main()
