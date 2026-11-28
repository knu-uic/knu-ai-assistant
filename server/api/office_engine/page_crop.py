"""Crop only coordinates selected by the answer model on a delivered page."""
from hashlib import sha256
import io,math
from PIL import Image


def crop(image_bytes,bbox,page_image_sha256):
    digest=sha256(image_bytes).hexdigest()
    if digest!=page_image_sha256:
        raise ValueError('페이지 이미지가 바뀌었습니다. 원본 페이지를 다시 조회하세요.')
    if not isinstance(bbox,(list,tuple)) or len(bbox)!=4 or any(type(v) not in {int,float} or not math.isfinite(v) for v in bbox):
        raise ValueError('bbox는 [x0,y0,x1,y1] 좌표 4개여야 합니다.')
    x0,y0,x1,y1=bbox
    if not 0<=x0<x1<=1 or not 0<=y0<y1<=1:
        raise ValueError('좌표는 조회한 전체 페이지 기준 0–1 범위여야 합니다.')
    with Image.open(io.BytesIO(image_bytes)) as image:
        pixels=[math.floor(x0*image.width),math.floor(y0*image.height),math.ceil(x1*image.width),math.ceil(y1*image.height)]
        if pixels[2]-pixels[0]<2 or pixels[3]-pixels[1]<2:
            raise ValueError('잘라낼 영역이 너무 작습니다.')
        part=image.crop(tuple(pixels));output=io.BytesIO();part.save(output,'PNG')
        return output.getvalue(),{'bbox_normalized':list(bbox),'bbox_pixels':pixels,
            'coordinate_size':list(image.size),'width':part.width,'height':part.height,
            'page_image_sha256':digest}
