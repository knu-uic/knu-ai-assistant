"""Fetch the pinned Office archive for a build or install it from local media."""
from __future__ import annotations

import argparse
import hashlib
import json
import platform
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile

RELEASE = json.loads(Path(__file__).with_name('managed_office_release.json').read_text(encoding='utf-8'))
BUNDLED_ARCHIVE = Path(__file__).with_name('LibreOffice.dmg')
CONTENTS = Path('LibreOffice.app/Contents')
SOFFICE = CONTENTS / 'MacOS/soffice'
UNO_JAR = CONTENTS / 'Resources/java/libreoffice.jar'
ARCHIVE_MARKER = '.archive-sha256'
REVISION_MARKER = '.bundle-revision'
AGENT_IDENTIFIER = 'kr.ac.kongju.knu-server-manager.libreoffice'


def _run(args, *, timeout):
    try:
        return subprocess.run(args, check=True, capture_output=True, text=True, timeout=timeout).stdout
    except subprocess.CalledProcessError as error:
        detail = (error.stderr or error.stdout or str(error)).strip()[-1000:]
        raise RuntimeError(f'{Path(args[0]).name}: {detail}') from error
    except subprocess.TimeoutExpired as error:
        raise RuntimeError(f'{Path(args[0]).name}: 실행 시간이 초과됐습니다.') from error


def _download(destination, progress):
    digest = hashlib.sha256()
    received = 0
    last_percent = -1
    with destination.open('xb') as output, tempfile.TemporaryFile() as errors, subprocess.Popen(
        ['/usr/bin/curl', '--fail', '--silent', '--show-error', '--location',
         '--proto', '=https', '--proto-redir', '=https', '--connect-timeout', '15', '--max-time', '600',
         '--max-filesize', str(RELEASE['bytes']), RELEASE['url']],
        stdout=subprocess.PIPE, stderr=errors,
    ) as client:
        for chunk in iter(lambda: client.stdout.read(1024 * 1024), b''):
            received += len(chunk)
            if received > RELEASE['bytes']:
                raise RuntimeError('다운로드한 LibreOffice의 크기가 예상과 다릅니다.')
            digest.update(chunk)
            output.write(chunk)
            percent = received * 100 // RELEASE['bytes']
            if percent != last_percent:
                progress(f'LibreOffice 다운로드 중 · {percent}%')
                last_percent = percent
        if client.wait():
            errors.seek(0)
            detail = errors.read().decode(errors='replace').strip()[-1000:]
            raise RuntimeError(f'LibreOffice 다운로드 실패. {detail}')
    if received != RELEASE['bytes'] or digest.hexdigest() != RELEASE['sha256']:
        raise RuntimeError('다운로드한 LibreOffice의 SHA-256이 일치하지 않습니다.')


def _verify_archive(archive):
    if not archive.is_file():
        raise RuntimeError('LibreOffice 설치 파일이 없습니다. KNU Server Manager 설치 파일을 확인해 주세요.')
    if archive.stat().st_size != RELEASE['bytes']:
        raise RuntimeError('동봉된 LibreOffice 설치 파일의 크기가 예상과 다릅니다.')
    digest = hashlib.sha256()
    with archive.open('rb') as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b''):
            digest.update(chunk)
    if digest.hexdigest() != RELEASE['sha256']:
        raise RuntimeError('동봉된 LibreOffice 설치 파일의 SHA-256이 일치하지 않습니다.')


def download_archive(destination, progress):
    try:
        _verify_archive(destination)
    except RuntimeError:
        destination.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(prefix='.office-download-', dir=destination.parent) as name:
            pending = Path(name) / 'LibreOffice.dmg'
            _download(pending, progress)
            pending.replace(destination)


def _has_release(directory):
    contents = directory / CONTENTS
    try:
        return (
            contents.resolve() == contents
            and all((directory / path).resolve().is_relative_to(contents) and (directory / path).is_file()
                    for path in (SOFFICE, UNO_JAR))
            and (directory / ARCHIVE_MARKER).read_text(encoding='utf-8').strip() == RELEASE['sha256']
        )
    except (OSError, RuntimeError, UnicodeError):
        return False


def _ready(directory):
    try:
        return (_has_release(directory)
                and (directory / REVISION_MARKER).read_text(encoding='utf-8').strip() == str(RELEASE['bundleRevision']))
    except (OSError, UnicodeError):
        return False


def _verify_vendor(bundle):
    requirement = (f'=cdhash H"{RELEASE["vendorCodeDirectoryHash"]}" and anchor apple generic '
                   'and certificate leaf[subject.OU] = "7P5S3ZLCN7"')
    _run(['/usr/bin/codesign', '--verify', '--deep', '--strict', '-R', requirement, bundle], timeout=120)


def _copy_vendor(destination, bundle, scratch, archive, progress):
    if _has_release(destination):
        # A stock bundle from an earlier KNU setup can be upgraded offline.
        stock = scratch / 'stock' / 'LibreOffice.app'
        stock.parent.mkdir()
        try:
            _run(['/usr/bin/ditto', destination / 'LibreOffice.app', stock], timeout=120)
            _verify_vendor(stock)
        except RuntimeError:
            pass
        else:
            stock.rename(bundle)
            return

    progress('앱에 포함된 LibreOffice 설치 파일을 확인하고 있습니다.')
    _verify_archive(archive)
    mount = scratch / 'volume'
    mount.mkdir()
    progress('LibreOffice 파일을 KNU 전용 폴더에 준비하고 있습니다.')
    _run(['/usr/bin/hdiutil', 'attach', '-readonly', '-nobrowse', '-mountpoint', mount, archive], timeout=90)
    try:
        _run(['/usr/bin/ditto', mount / 'LibreOffice.app', bundle], timeout=120)
    finally:
        _run(['/usr/bin/hdiutil', 'detach', mount], timeout=45)
    _verify_vendor(bundle)


def _configure_agent(bundle):
    info = bundle / 'Contents/Info.plist'
    with info.open('rb') as source:
        properties = plistlib.load(source)
    properties['LSUIElement'] = True
    properties['CFBundleIdentifier'] = AGENT_IDENTIFIER
    for key in ('CFBundleDocumentTypes', 'CFBundleURLTypes', 'UTExportedTypeDeclarations', 'UTImportedTypeDeclarations'):
        properties.pop(key, None)
    with info.open('wb') as output:
        plistlib.dump(properties, output, sort_keys=False)
    # Only the app envelope changed. Keep the original signing options and the nested signatures.
    _run(['/usr/bin/codesign', '--force', '--sign', '-', '--preserve-metadata=entitlements,flags,runtime', bundle], timeout=120)
    _run(['/usr/bin/codesign', '--verify', '--deep', '--strict', bundle], timeout=120)


def _install(destination, archive, progress):
    with tempfile.TemporaryDirectory(prefix='.office-setup-', dir=destination.parent) as name:
        scratch = Path(name)
        pending = scratch / 'engine'
        pending.mkdir()
        bundle = pending / 'LibreOffice.app'
        _copy_vendor(destination, bundle, scratch, archive, progress)
        progress('KNU 전용 LibreOffice를 백그라운드 실행용으로 준비하고 있습니다.')
        _configure_agent(bundle)
        if not (pending / UNO_JAR).is_file():
            raise RuntimeError('LibreOffice의 Java UNO 라이브러리가 없습니다.')
        profile = (scratch / 'verify-profile').as_uri()
        version = _run([pending / SOFFICE, '-env:UserInstallation=' + profile, '--headless', '--version'], timeout=90)
        if not version.startswith(f"LibreOffice {RELEASE['version']} "):
            raise RuntimeError('준비된 LibreOffice의 버전이 예상과 다릅니다.')
        (pending / ARCHIVE_MARKER).write_text(RELEASE['sha256'] + '\n', encoding='utf-8')
        (pending / REVISION_MARKER).write_text(f"{RELEASE['bundleRevision']}\n", encoding='utf-8')

        previous = scratch / 'previous'
        if destination.exists() or destination.is_symlink():
            destination.rename(previous)
        try:
            pending.rename(destination)
        except OSError:
            if previous.exists() or previous.is_symlink():
                previous.rename(destination)
            raise


def prepare(data_root, progress, *, archive=BUNDLED_ARCHIVE):
    if sys.platform != 'darwin' or platform.machine() != 'arm64':
        raise RuntimeError('이 LibreOffice 패키지는 Apple Silicon Mac용입니다.')
    import fcntl

    root = data_root.resolve() / 'runtime/libreoffice'
    if root.resolve() != root:
        raise RuntimeError('KNU 전용 LibreOffice 폴더를 확인할 수 없습니다.')
    root.mkdir(parents=True, exist_ok=True)
    target = root / RELEASE['version']
    with (root / '.setup.lock').open('a+b') as lock:
        fcntl.flock(lock.fileno(), fcntl.LOCK_EX)
        if not _ready(target):
            _install(target, archive.resolve(), progress)
    return target


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    operation = parser.add_mutually_exclusive_group(required=True)
    operation.add_argument('--data-root', type=Path, help='Install the Office runtime in this data directory')
    operation.add_argument('--download-archive', type=Path, help='Fetch and cache the verified archive for a build')
    parser.add_argument('--archive', type=Path, default=BUNDLED_ARCHIVE, help='Install from this local archive')
    args = parser.parse_args()

    def progress(message):
        print(message, flush=True)

    try:
        if args.download_archive:
            download_archive(args.download_archive, progress)
        else:
            prepare(args.data_root, progress, archive=args.archive)
    except (OSError, RuntimeError, ValueError) as error:
        print(str(error), file=sys.stderr, flush=True)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
