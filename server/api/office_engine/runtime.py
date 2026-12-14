"""One isolated LibreOffice/UNO process pair for read and write operations."""
from __future__ import annotations
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tempfile
import time
import sys
from contextlib import contextmanager
from xml.etree import ElementTree as ET

import psutil

ROOT = Path(__file__).resolve().parent
VERSION = 'libreoffice-uno-v1'


@contextmanager
def file_lock(path,timeout=300):
    path=Path(path);path.parent.mkdir(parents=True,exist_ok=True)
    with path.open('a+b') as handle:
        if os.name=='nt':
            import msvcrt
            handle.seek(0);handle.write(b'0');handle.flush()
        else:import fcntl
        deadline=time.monotonic()+timeout
        while True:
            try:
                if os.name=='nt':handle.seek(0);msvcrt.locking(handle.fileno(),msvcrt.LK_NBLCK,1)
                else:fcntl.flock(handle.fileno(),fcntl.LOCK_EX|fcntl.LOCK_NB)
                break
            except (BlockingIOError,OSError):
                if time.monotonic()>deadline:raise TimeoutError('Timed out waiting for the Office engine slot.')
                time.sleep(.1)
        try:yield
        finally:
            if os.name=='nt':handle.seek(0);msvcrt.locking(handle.fileno(),msvcrt.LK_UNLCK,1)
            else:fcntl.flock(handle.fileno(),fcntl.LOCK_UN)


def _managed_file(relative):
    configured = os.getenv('KNU_MANAGED_OFFICE_ROOT')
    if configured is None:
        return None
    root = Path(configured)
    if not root.is_absolute():
        raise RuntimeError('KNU 전용 LibreOffice 경로가 올바르지 않습니다.')
    root = root.resolve()
    file = (root / relative).resolve()
    if not file.is_relative_to(root) or not file.is_file():
        raise RuntimeError(f'KNU 전용 LibreOffice 파일이 없습니다: {relative}')
    return file


def executable():
    managed = _managed_file('MacOS/soffice')
    if managed is not None:
        return managed
    explicit = os.getenv('OFFICE_EXECUTABLE') or os.getenv('OFFICE_RENDER_EXECUTABLE')
    candidates = [explicit] if explicit else []
    home = os.getenv('OFFICE_HOME')
    if home:
        candidates += [str(Path(home)/'program/soffice.exe'), str(Path(home)/'program/soffice'), str(Path(home)/'Contents/MacOS/soffice')]
    if sys.platform == 'darwin':
        candidates.append(str(Path.home() / 'Applications/LibreOffice Converter.app/Contents/MacOS/soffice'))
    candidates += ['/Applications/LibreOffice.app/Contents/MacOS/soffice',
                   '/usr/bin/libreoffice', '/usr/bin/soffice']
    for env in ('PROGRAMFILES', 'PROGRAMFILES(X86)'):
        if os.getenv(env):candidates.append(str(Path(os.environ[env])/'LibreOffice/program/soffice.exe'))
    candidates += [shutil.which('soffice'), shutil.which('libreoffice')]
    for candidate in candidates:
        if candidate and Path(shutil.which(candidate) or candidate).is_file():
            return Path(shutil.which(candidate) or candidate).resolve()
    raise RuntimeError('LibreOffice is required. Install LibreOffice or set OFFICE_EXECUTABLE.')


def font_inventory():
    if sys.platform=='darwin':folders=[Path('/System/Library/Fonts'),Path('/Library/Fonts'),Path.home()/'Library/Fonts']
    elif os.name=='nt':folders=[Path(os.getenv('WINDIR','C:/Windows'))/'Fonts']
    else:folders=[Path('/usr/share/fonts'),Path('/usr/local/share/fonts'),Path.home()/'.local/share/fonts']
    records=[]
    for folder in folders:
        for path in folder.rglob('*'):
            if path.suffix.lower() in {'.ttf','.otf','.ttc'} and path.is_file():
                stat=path.stat();records.append((str(path),stat.st_size,stat.st_mtime_ns))
    return hashlib.sha256(json.dumps(sorted(records)).encode()).hexdigest()


def uno_jar(app=None):
    managed = _managed_file('Resources/java/libreoffice.jar')
    if managed is not None:
        return managed
    app = Path(app or executable())
    candidates = [app.parent/'classes/libreoffice.jar', app.parent.parent/'Resources/java/libreoffice.jar',
                  Path('/usr/share/java/libreoffice.jar'), Path('/usr/lib/libreoffice/program/classes/libreoffice.jar')]
    for candidate in candidates:
        if candidate.is_file():return candidate
    raise RuntimeError('LibreOffice Java UNO libraries are missing (install libreoffice-java-common on Linux).')


def java_binary(name='java'):
    suffix = '.exe' if os.name == 'nt' else ''
    candidates = []
    for variable in ('OFFICE_JAVA_HOME','JAVA_HOME','KNU_OFFICE_JAVA_HOME'):
        if os.getenv(variable):candidates.append(Path(os.environ[variable])/'bin'/(name+suffix))
    for parent in ROOT.parents:
        candidates += [parent/'java/bin'/(name+suffix), parent/'runtime/java/bin'/(name+suffix),
                       parent/'server/manager/runtime/java/bin'/(name+suffix),
                       parent/'.codmes-runtime/office-java/bin'/(name+suffix)]
    if sys.platform=='darwin':
        for prefix in ('/opt/homebrew/opt','/usr/local/opt'):
            for package in ('openjdk@21','openjdk@17','openjdk'):
                candidates.append(Path(prefix)/package/'libexec/openjdk.jdk/Contents/Home/bin'/name)
    found=shutil.which(name)
    if found:candidates.append(Path(found))
    for candidate in candidates:
        if candidate.is_file():return str(candidate)
    raise RuntimeError('Java 17+ is required for LibreOffice UNO. Set OFFICE_JAVA_HOME.')


def prepare():
    if os.getenv('KNU_MANAGED_OFFICE_ROOT') is not None:
        return _prepare(compile_missing=False)
    with file_lock(ROOT/'build/.prepare.lock'):return _prepare()


def _prepare(*, compile_missing=True):
    """Use the packaged adapter or compile it in a writable development tree."""
    app=executable();jar=uno_jar(app);source=ROOT/'java/OfficeEngine.java';build=ROOT/'build'
    # UNO interfaces are supplied by the installed suite at runtime. Updating
    # LibreOffice must not force end users with a packaged JRE to install javac.
    digest=hashlib.sha256(source.read_bytes()).hexdigest()
    marker=build/'version.json';expected={'source':digest,'version':VERSION}
    if (build/'OfficeEngine.class').is_file() and marker.is_file() and json.loads(marker.read_text())==expected:
        return build
    if not compile_missing:
        raise RuntimeError('Server Manager에 포함된 Office 연결 도구가 올바르지 않습니다.')
    build.mkdir(exist_ok=True)
    result=subprocess.run([java_binary('javac'),'-encoding','UTF-8','--release','17','-cp',str(jar),'-d',str(build),str(source)],
                          capture_output=True,text=True,timeout=60)
    if result.returncode:raise RuntimeError('LibreOffice UNO adapter build failed: '+result.stderr[-2000:])
    temporary=marker.with_suffix('.tmp');temporary.write_text(json.dumps(expected));os.replace(temporary,marker)
    return build


def _stop(process):
    try:
        root=psutil.Process(process.pid);children=root.children(recursive=True)
    except psutil.Error:children=[]
    for child in reversed(children):
        try:child.terminate()
        except psutil.Error:pass
    if process.poll() is None:process.terminate()
    _,alive=psutil.wait_procs(children,timeout=2)
    for child in alive:
        try:child.kill()
        except psutil.Error:pass
    try:process.wait(timeout=2)
    except subprocess.TimeoutExpired:process.kill();process.wait()


def run(source,output,**kwargs):
    with file_lock(Path(tempfile.gettempdir())/'codmes-libreoffice-engine.lock'):
        return _run(source,output,**kwargs)


def _run(source, output, *, operation='extract', operations=(), document_type=None, export_pdf=False, target=None,
        timeout=None, memory_mb=None):
    output=Path(output).resolve();output.mkdir(parents=True,exist_ok=True)
    source=Path(source).resolve() if source else None
    before=hashlib.sha256(source.read_bytes()).hexdigest() if source else None
    request=ET.Element('request',operation=operation,output=str(output),exportPdf=str(bool(export_pdf)).lower())
    if source:request.set('source',str(source))
    if target:request.set('target',str(Path(target).resolve()))
    if document_type:request.set('documentType',document_type)
    for item in operations:
        node=ET.SubElement(request,'operation')
        for key,value in item.items():ET.SubElement(node,key).text=json.dumps(value,ensure_ascii=False) if isinstance(value,(dict,list)) else str(value)
    # List-shaped operations use repeated XML children; values remain literal text.
    for node,item in zip(request.findall('operation'),operations):
        for key in ('rows','values','categories'):
            if isinstance(item.get(key),list):
                child=node.find(key);child.text=None
                for value in item[key]:
                    entry=ET.SubElement(child,'item')
                    if isinstance(value,list):
                        for cell in value:ET.SubElement(entry,'cell').text=str(cell)
                    else:entry.text=str(value)
    control=output/'request.xml';ET.ElementTree(request).write(control,encoding='utf-8',xml_declaration=True)
    build=prepare();app=executable();jar=uno_jar(app)
    limit=float(memory_mb or os.getenv('OFFICE_MEMORY_MB','4096'))*1024**2
    deadline=float(timeout or os.getenv('OFFICE_TIMEOUT_SECONDS','240'))
    with socket.socket() as sock:sock.bind(('127.0.0.1',0));port=sock.getsockname()[1]
    started=time.monotonic();peak=0
    # Profiles are temporary and never connect to a user's interactive instance.
    with tempfile.TemporaryDirectory(prefix='office-profile-') as temp:
        profile=Path(temp).resolve();processes=[]
        with (output/'office.log').open('wb') as office_log,(output/'adapter.log').open('wb') as adapter_log:
            try:
                office=subprocess.Popen([str(app),'-env:UserInstallation='+profile.as_uri(),'--headless','--nologo','--nodefault','--norestore','--nofirststartwizard',
                    f'--accept=socket,host=127.0.0.1,port={port},tcpNoDelay=1;urp;StarOffice.ServiceManager'],stdout=office_log,stderr=office_log)
                processes.append(office)
                address=f'uno:socket,host=127.0.0.1,port={port},tcpNoDelay=1;urp;StarOffice.ComponentContext'
                client=subprocess.Popen([java_binary(),'-Dfile.encoding=UTF-8','-Xmx768m','-cp',os.pathsep.join([str(build),str(jar)]),'OfficeEngine',address,str(control)],stdout=adapter_log,stderr=adapter_log)
                processes.append(client)
                while client.poll() is None:
                    members={}
                    for process in processes:
                        try:
                            parent=psutil.Process(process.pid)
                            for member in [parent,*parent.children(recursive=True)]:members[member.pid]=member
                        except psutil.Error:pass
                    rss=0
                    for member in members.values():
                        try:rss+=member.memory_info().rss
                        except psutil.Error:pass
                    peak=max(peak,rss)
                    if time.monotonic()-started>deadline:raise TimeoutError(f'LibreOffice operation exceeded {deadline:g} seconds.')
                    if peak>limit:raise MemoryError('LibreOffice operation exceeded its memory limit.')
                    time.sleep(.1)
                if client.returncode:
                    raise RuntimeError('LibreOffice operation failed: '+(output/'adapter.log').read_text(errors='replace')[-2000:])
            finally:
                for process in reversed(processes):_stop(process)
    if source and before!=hashlib.sha256(source.read_bytes()).hexdigest():raise RuntimeError('Office input was unexpectedly modified.')
    result=json.loads((output/'native.json').read_text())
    result.update(engine=VERSION,source_sha256=before,metrics={'seconds':round(time.monotonic()-started,3),'peak_rss_mib':round(peak/1024**2,2)})
    return result
