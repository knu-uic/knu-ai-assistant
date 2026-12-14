import hashlib
from pathlib import Path
import plistlib
import sys

import pytest

from office_engine import runtime
from tools import managed_office


def test_managed_office_requires_both_files_from_its_own_directory(tmp_path, monkeypatch):
    existing = tmp_path / 'user' / 'LibreOffice.app' / 'Contents'
    private = tmp_path / 'private' / 'LibreOffice.app' / 'Contents'
    relative_files = ('MacOS/soffice', 'Resources/java/libreoffice.jar')
    for relative in relative_files:
        file = existing / relative
        file.parent.mkdir(parents=True, exist_ok=True)
        file.touch()
    monkeypatch.setenv('OFFICE_EXECUTABLE', str(existing / relative_files[0]))
    monkeypatch.setenv('KNU_MANAGED_OFFICE_ROOT', str(private))

    with pytest.raises(RuntimeError, match='MacOS/soffice'):
        runtime.executable()
    with pytest.raises(RuntimeError, match='Resources/java/libreoffice.jar'):
        runtime.uno_jar(existing / relative_files[0])

    for relative in relative_files:
        file = private / relative
        file.parent.mkdir(parents=True, exist_ok=True)
        file.touch()
    assert runtime.executable() == (private / relative_files[0]).resolve()
    assert runtime.uno_jar() == (private / relative_files[1]).resolve()


def test_private_bundle_is_an_agent_without_office_file_associations(tmp_path, monkeypatch):
    bundle = tmp_path / 'LibreOffice.app'
    info = bundle / 'Contents/Info.plist'
    info.parent.mkdir(parents=True)
    info.write_bytes(plistlib.dumps({
        'CFBundleExecutable': 'soffice',
        'CFBundleIdentifier': 'org.libreoffice.script',
        'CFBundleDocumentTypes': [],
        'CFBundleURLTypes': [],
        'UTExportedTypeDeclarations': [],
        'UTImportedTypeDeclarations': [],
    }))
    monkeypatch.setattr(managed_office, '_run', lambda args, *, timeout: None)

    managed_office._configure_agent(bundle)

    assert plistlib.loads(info.read_bytes()) == {
        'CFBundleExecutable': 'soffice',
        'CFBundleIdentifier': managed_office.AGENT_IDENTIFIER,
        'LSUIElement': True,
    }


@pytest.mark.parametrize('content, error', [(None, '설치 파일이 없습니다'), (b'wrong', 'SHA-256')])
def test_missing_or_corrupt_archive_is_rejected_before_mounting(tmp_path, monkeypatch, content, error):
    archive = tmp_path / 'LibreOffice.dmg'
    if content is not None:
        archive.write_bytes(content)
    monkeypatch.setitem(managed_office.RELEASE, 'bytes', len(b'stock'))
    monkeypatch.setitem(managed_office.RELEASE, 'sha256', hashlib.sha256(b'stock').hexdigest())
    monkeypatch.setattr(managed_office, '_run', lambda *a, **kw: pytest.fail('invalid archive reached hdiutil'))
    monkeypatch.setattr(managed_office, '_download', lambda *a, **kw: pytest.fail('first run attempted a download'))

    with pytest.raises(RuntimeError, match=error):
        managed_office._copy_vendor(tmp_path / 'private', tmp_path / 'LibreOffice.app', tmp_path, archive, lambda _: None)


@pytest.mark.skipif(sys.platform != 'darwin', reason='native macOS installation lock')
def test_unverified_revision_is_retried_and_verified_revision_is_reused(tmp_path, monkeypatch):
    monkeypatch.setattr(managed_office.platform, 'machine', lambda: 'arm64')
    root = tmp_path / 'runtime/libreoffice' / managed_office.RELEASE['version']
    attempts: list[Path] = []

    def install(destination, archive, progress):
        attempts.append(destination)
        for relative in (managed_office.SOFFICE, managed_office.UNO_JAR):
            file = destination / relative
            file.parent.mkdir(parents=True, exist_ok=True)
            file.touch()
        marker = destination / managed_office.ARCHIVE_MARKER
        marker.write_text(managed_office.RELEASE['sha256'], encoding='utf-8')
        if len(attempts) == 1:
            raise RuntimeError('Interrupted before verification')
        (destination / managed_office.REVISION_MARKER).write_text(
            str(managed_office.RELEASE['bundleRevision']), encoding='utf-8')

    monkeypatch.setattr(managed_office, '_install', install)

    with pytest.raises(RuntimeError, match='Interrupted'):
        managed_office.prepare(tmp_path, lambda _: None)
    assert managed_office.prepare(tmp_path, lambda _: None) == root.resolve()
    assert managed_office.prepare(tmp_path, lambda _: None) == root.resolve()
    assert attempts == [root.resolve(), root.resolve()]
