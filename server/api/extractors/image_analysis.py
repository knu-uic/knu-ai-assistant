"""Source images and MinerU OCR/tables. Semantic interpretation belongs to the answer model."""
from pathlib import Path
from functools import partial
import hashlib
import io,os
from PIL import Image,ImageOps

IMAGE_ANALYSIS_VERSION=10

class DocumentAnalysisUnavailable(RuntimeError):
    """Required OCR runtime is unavailable; source pixels remain preserved."""



def image_mime(data,fallback='image/jpeg'):
    try:
        with Image.open(io.BytesIO(data)) as image:return Image.MIME.get(image.format,fallback)
    except (OSError,ValueError):return fallback


def image_pixel_key(data: bytes) -> tuple[tuple[int, int], bytes] | None:
    """Compare static images by oriented pixels, including transparency."""
    if not data:
        return None
    try:
        with Image.open(io.BytesIO(data)) as source:
            if getattr(source, "is_animated", False) or source.width * source.height > 25_000_000:
                return None
            image = ImageOps.exif_transpose(source).convert("RGBA")
            return image.size, hashlib.sha256(image.tobytes()).digest()
    except (OSError, ValueError, Image.DecompressionBombError):
        return None


def analysis_text(analysis):
    if analysis.get('requiresReview') and not analysis.get('safePartial'):return ''
    return str(analysis.get('searchText') or analysis.get('ocrText') or '')


def analyze_image(data,mime,filename='',document_context='',*,scope='page'):
    from office_engine.raster import preserve,read
    if scope=='figure':return preserve(data,mime,filename,document_context)
    if scope!='page':raise ValueError('Unknown image scope: '+scope)
    from api import document_model
    from api.asset_workspaces import working_root
    from parsers.pdf_engine import _table
    root=working_root(os.getenv('DOCUMENT_ASSETS_ROOT','data/assets'))
    if not document_model.enabled():return _preserve_page(data,filename,root)
    return read(data,filename,root,partial(document_model.extract,allow_partial=True),_table)


def _preserve_page(data,filename,root):
    import hashlib
    from PIL import ImageOps
    from office_engine.blocks import build
    from office_engine.raster import preserve
    with Image.open(io.BytesIO(data)) as source:
        if source.width*source.height>25_000_000:raise ValueError('문서 이미지 해상도가 너무 큽니다.')
        image=ImageOps.exif_transpose(source).convert('RGB')
    digest=hashlib.sha256(data).hexdigest()
    folder=Path(root)/'documents'/digest;folder.mkdir(parents=True,exist_ok=True)
    original=folder/'source-page-1.png';image.save(original,'PNG')
    document=build([],filename=filename,source_digest=digest,page_count=1,page_basis='image',ocr_status='disabled')
    return {**preserve(data),'status':'skipped','skipReason':'ocr_disabled','safePartial':True,
        'document':document,'blocks':[],'figures':[],'derived_assets':[],'figure_contents':[],
        'sourceImage':str(original),'width':image.width,'height':image.height,
        'errors':[],'metrics':{'ocr_calls':0,'vlm_calls':0}}
