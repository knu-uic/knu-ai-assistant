"""Status for the lazily loaded MinerU Pro recognizer."""
from __future__ import annotations
import gc
import sys
from parsers import mineru_runtime as runtime
from api import mineru_download
from api.runtime_settings import load_settings

MODEL_ID=runtime.MODEL_ID
MODEL_REVISION=runtime.MODEL_REVISION


class OcrDisabled(RuntimeError):
    """OCR was explicitly disabled, rather than failing to extract a source."""


def enabled():
    return load_settings()['document_analysis']['enabled']


def supported():
    return runtime.supported()


def installed():
    return runtime.installed()


def model_root():
    return runtime.model_path()


def status():
    value=runtime.status()
    error=None
    try:path=str(runtime.model_path())
    except (OSError,RuntimeError,ImportError) as exception:path=None;error=str(exception)
    active=enabled()
    state=('ready' if value['installed'] and value['supported'] else 'missing') if active else 'disabled'
    if not value['supported']:error=' '.join(filter(None,[error,'내장 문서 인식 실행 환경을 확인하세요. 앱을 다시 설치하세요.']))
    return {**value,'enabled':active,'state':state,'error':error,'path':path,'artifactModel':MODEL_ID,
            'download':mineru_download.status(installed=value['installed'])}


def extract(image,*,layout_only=False,allow_partial=False):
    if not enabled():raise OcrDisabled('OCR 사용이 꺼져 있습니다.')
    from model import local_inference_slot
    with local_inference_slot("local"):
        if not enabled():raise OcrDisabled('OCR 사용이 꺼져 있습니다.')
        return runtime.extract(image,layout_only=layout_only,allow_partial=allow_partial)


def unload():
    runtime.unload()
    # Extraction already releases its own model. Do not import Torch on an
    # API-only machine merely because the HTTP server is shutting down.
    gc.collect()
    torch=sys.modules.get('torch')
    if torch is not None and not runtime.status()["loaded"]:
        if torch.backends.mps.is_available():torch.mps.empty_cache()
        if torch.cuda.is_available():torch.cuda.empty_cache()
