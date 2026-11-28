"""LibreOffice document operations shared by Codmes and KNU."""
from __future__ import annotations
import hashlib
import json
import os
from pathlib import Path
import shutil
import tempfile
import math
import re

from .runtime import VERSION,run,prepare,file_lock,executable,font_inventory
from .document import serialize
from .cells import workbook
from .preservation import preserve_foreign_objects

EXTENSIONS={'.doc','.docx','.xls','.xlsx','.ppt','.pptx','.odt','.ods','.odp'}
REQUIRED={'append_paragraph':{'text'},'replace_text':{'find','replacement'},'add_sheet':{'sheet'},'rename_sheet':{'sheet','name'},
          'set_cell':{'sheet','cell','valueType','value'},'set_text':{'slide','shape','text'},'set_paragraph':{'unit','text'},
          'add_slide':set(),'add_textbox':{'slide','text'},'add_table':{'rows'},'add_chart':set(),'set_chart_values':{'values'}}
OPERATIONS=set(REQUIRED)


def _check(data,filename):
    if Path(filename).suffix.lower() not in EXTENSIONS:raise ValueError('Unsupported Office document extension.')
    if len(data)>256*1024**2:raise ValueError('Office documents are limited to 256 MiB.')


def extract(data,filename,assets_root,**kwargs):
    digest=hashlib.sha256(data).hexdigest();lock=Path(assets_root)/'documents'/digest/'.office-cache.lock'
    with file_lock(lock):return _extract(data,filename,assets_root,**kwargs)


def source_identity():
    """Source revision for extraction and durable-job cache invalidation."""
    root=Path(__file__).parent
    files={p.relative_to(root).as_posix():_file_hash(p) for p in root.rglob('*')
           if p.is_file() and p.suffix in {'.py','.java','.json'} and p.name!='source-manifest.json'
           and not {'build','__pycache__'}.intersection(p.relative_to(root).parts)}
    return hashlib.sha256(json.dumps(files,sort_keys=True).encode()).hexdigest()


def _extract(data,filename,assets_root,*,render=True,use_cache=True,timeout=None,memory_mb=None):
    _check(data,filename);digest=hashlib.sha256(data).hexdigest();root=Path(assets_root)/'documents'/digest/'office-native'
    code=source_identity()
    app=executable();stat=app.stat()
    identity={'version':VERSION,'source_sha256':digest,'code':code,'render':render,'runtime':[str(app),stat.st_size,stat.st_mtime_ns],
              'fonts':font_inventory() if render else None}
    manifest=root/'manifest.json'
    if use_cache and manifest.is_file():
        try:
            saved=json.loads(manifest.read_text());artifacts=saved.pop('artifacts',{})
            if saved==identity and artifacts and all(Path(name).name==name and not (root/name).is_symlink() and (root/name).is_file() and _file_hash(root/name)==expected for name,expected in artifacts.items()):
                native=json.loads((root/'native.json').read_text())
                result=serialize(native,root,data,filename);return {**result,'native':native,'folder':str(root),'source_sha256':digest,'engine':VERSION,'checkpoint_reused':True}
        except (OSError,ValueError,KeyError):pass
    root.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.office-',dir=root.parent) as temp:
        folder=Path(temp);source=folder/('original'+Path(filename).suffix.lower());source.write_bytes(data)
        native=run(source,folder,export_pdf=render,timeout=timeout,memory_mb=memory_mb)
        # Validate serialization before publishing a cache entry.
        result=serialize(native,folder,data,filename)
        (folder/'native.json').write_text(json.dumps(native,ensure_ascii=False))
        if root.exists():shutil.rmtree(root)
        folder.rename(root)
    # The TemporaryDirectory has been renamed; the source and all source-derived
    # artifacts stay together as the editable master and its derived views.
    files={p.name:_file_hash(p) for p in root.iterdir() if p.is_file() and p.suffix not in {'.log'} and p.name not in {'request.xml','manifest.json'}}
    manifest.write_text(json.dumps({**identity,'artifacts':files}))
    result=serialize(native,root,data,filename)
    return {**result,'native':native,'folder':str(root),'source_sha256':digest,'engine':VERSION,'checkpoint_reused':False}


def _file_hash(path):
    value=hashlib.sha256()
    with Path(path).open('rb') as handle:
        while chunk:=handle.read(1024*1024):value.update(chunk)
    return value.hexdigest()


def read_workbook(data,filename):
    if Path(filename).suffix.lower() not in {'.xls','.xlsx'}:raise ValueError('Workbook queries require XLS or XLSX.')
    _check(data,filename)
    with tempfile.TemporaryDirectory(prefix='office-cells-') as temp:
        source=Path(temp)/('source'+Path(filename).suffix);source.write_bytes(data)
        native=run(source,Path(temp)/'native',export_pdf=False)
        return workbook(data,filename,native)


def read_sheet_names(data,filename):
    if Path(filename).suffix.lower() not in {'.xls','.xlsx'}:raise ValueError('Workbook queries require XLS or XLSX.')
    _check(data,filename)
    with tempfile.TemporaryDirectory(prefix='office-sheets-') as temp:
        source=Path(temp)/('source'+Path(filename).suffix);source.write_bytes(data)
        return run(source,Path(temp)/'native',operation='sheets')['sheet_names']


def inspect(path,assets_root=None):
    source=Path(path);data=source.read_bytes()
    if assets_root is not None:return extract(data,source.name,assets_root)
    with tempfile.TemporaryDirectory(prefix='office-inspect-') as temp:
        result=extract(data,source.name,temp)
        # Inspection without an asset store returns values, not expired paths.
        return {'engine':VERSION,'source_sha256':result['source_sha256'],'native':result['native'],
                'text':result['text'],'chart_contexts':result['chart_contexts'],'warnings':result['warnings']}


def write(target,operations,*,source=None,document_type=None,expected_sha256=None,overwrite=False,render=True):
    target=Path(target).resolve();source=Path(source).resolve() if source else None
    if target.suffix.lower() not in EXTENSIONS:raise ValueError('Unsupported Office output extension.')
    if not isinstance(operations,list) or len(operations)>5000:raise ValueError('Office operations must be a list of at most 5000 items.')
    for operation in operations:
        if not isinstance(operation,dict) or operation.get('op') not in OPERATIONS:raise ValueError('Unsupported Office edit operation.')
        if not REQUIRED[operation['op']].issubset(operation):raise ValueError('Office operation is missing required fields: '+', '.join(sorted(REQUIRED[operation['op']]-operation.keys())))
        if operation.get('op')=='replace_text' and not operation.get('find'):raise ValueError('Text replacement requires a nonempty find value.')
        if 'shape' in operation and not re.fullmatch(r'[1-9][0-9]*(?:\.[1-9][0-9]*)*',str(operation['shape'])):raise ValueError('Invalid inspected shape path.')
        if operation.get('op')=='set_cell' and not re.fullmatch(r'[A-Z]+[1-9][0-9]*',operation['cell']):raise ValueError('Invalid Excel cell address.')
        if operation.get('valueType')=='number' and not math.isfinite(float(operation.get('value',0))):raise ValueError('Office numbers must be finite.')
        if any(not math.isfinite(float(v)) for v in operation.get('values',[])):raise ValueError('Chart numbers must be finite.')
        if len(operation.get('text',''))>500000:raise ValueError('Office text operation exceeds 500000 characters.')
    source_hash=None
    if source:
        source_hash=hashlib.sha256(source.read_bytes()).hexdigest()
        if not expected_sha256 or source_hash!=expected_sha256:raise ValueError('Office source changed or expected_sha256 is missing. Inspect it again before editing.')
    if target.exists() and not overwrite:raise FileExistsError('Office output already exists; overwrite must be explicit.')
    if source is None and document_type not in {'writer','calc','impress'}:raise ValueError('Creating Office files requires writer, calc, or impress.')
    target.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.office-write-',dir=target.parent) as temp:
        folder=Path(temp);staged=folder/('saved'+target.suffix)
        working_source=None
        if source:
            working_source=folder/('source'+source.suffix);shutil.copy2(source,working_source)
        native=run(working_source,folder/'verified',operation='edit' if source else 'create',operations=operations,
                   document_type=document_type,target=staged,export_pdf=render)
        preserved=preserve_foreign_objects(working_source,staged) if source else 0
        if preserved:
            # Verify and render the published bytes after restoring foreign OLE
            # bindings, rather than the exporter's intermediate package.
            native=run(staged,folder/'preserved-verified',export_pdf=render)
            native['preservedForeignObjects']=preserved
            if render:shutil.copy2(folder/'preserved-verified/view.pdf',folder/'verified/view.pdf')
        if not staged.is_file() or staged.stat().st_size==0:raise RuntimeError('Office save produced no file.')
        # Every write has been reopened and parsed by the same engine before it
        # replaces an output. Never reconstruct editable files from search HTML.
        if source and hashlib.sha256(source.read_bytes()).hexdigest()!=source_hash:raise ValueError('Office input changed while editing.')
        if target.exists() and not overwrite:raise FileExistsError('Office output appeared while editing.')
        if target==source and not overwrite:raise ValueError('In-place Office edits require explicit overwrite.')
        preview=None
        if render and (folder/'verified/view.pdf').is_file():
            previews=target.parent/'.office-previews';previews.mkdir(exist_ok=True)
            preview=previews/(hashlib.sha256(staged.read_bytes()).hexdigest()+'.pdf')
            if not preview.exists():shutil.copy2(folder/'verified/view.pdf',preview)
        publication=Path(tempfile.gettempdir())/('office-output-'+hashlib.sha256(str(target).encode()).hexdigest()+'.lock')
        with file_lock(publication):
            if target.exists() and not overwrite:raise FileExistsError('Office output appeared while editing.')
            if source and hashlib.sha256(source.read_bytes()).hexdigest()!=source_hash:raise ValueError('Office input changed while editing.')
            os.replace(staged,target)
    return {'engine':VERSION,'path':str(target),'sha256':hashlib.sha256(target.read_bytes()).hexdigest(),
            'source_sha256':source_hash,'reopened':True,'native':native,'preview_path':str(preview) if preview else None}
