from dataclasses import dataclass
from io import BytesIO
from types import SimpleNamespace

import pytest
from PIL import Image

from parsers.mineru_runtime import _detect_layout, _read_blocks, repeated_output


class Block(dict):
    type = property(lambda self: self["type"])
    bbox = property(lambda self: self.get("bbox", (0.0, 0.0, 1.0, 1.0)))
    content = property(lambda self: self.get("content"), lambda self, value: self.update(content=value))

def test_prose_token_loop_is_detected_but_html_empty_cells_are_not():
 assert repeated_output([1]*96,lambda ids:'repeat')
 assert repeated_output([1,2]*48,lambda ids:'same word')
 assert not repeated_output([1,2,3,4]*40,lambda ids:'<td></td>')
 assert not repeated_output(list(range(256)),lambda ids:'distinct text')
 assert not repeated_output([1]*16,lambda ids:'word')


@pytest.mark.parametrize(
    "size,padding_pixel,boxes,expected",
    [
        ((200, 100), (50, 5), [(0.1, 0.2, 0.3, 0.5), (0.1, 0.0, 0.3, 0.25)], (0.1, 0.0, 0.3, 0.5)),
        ((100, 200), (5, 50), [(0.5, 0.2, 0.9, 0.8), (0.75, 0.2, 1.0, 0.8)], (0.5, 0.2, 1.0, 0.8)),
    ],
)
def test_layout_padding_restores_source_boxes_and_ignores_empty_padding(size, padding_pixel, boxes, expected):
    def detect(canvas, *, scored):
        assert canvas.size == (100, 100)
        assert canvas.getpixel(padding_pixel) == (255, 255, 255)
        assert canvas.getpixel((50, 50)) == (0, 0, 0)
        assert scored is False
        return [SimpleNamespace(bbox=bbox, type="image") for bbox in boxes]

    client = SimpleNamespace(helper=SimpleNamespace(layout_image_size=(100, 100)), layout_detect=detect)
    blocks = _detect_layout(client, Image.new("RGB", size))
    assert len(blocks) == 1
    assert isinstance(blocks[0].bbox, list)
    assert blocks[0].bbox == pytest.approx(expected)
    assert blocks[0].type == "image"


def test_raster_recognition_keeps_text_after_a_failed_margin_region():
    @dataclass
    class Sampling:
        max_new_tokens: int | None = None

    def predict(region, prompt, sampling):
        if region.width == 100:
            if sampling.max_new_tokens is not None:
                assert sampling.max_new_tokens == 256
            error = ValueError("Token limit reached")
            error.reason = "length"
            raise error
        assert sampling.max_new_tokens is None
        return "인식된 본문"

    client = SimpleNamespace(
        layout_detect=lambda *_a, **_kw: [Block(type="header"), Block(type="text")],
        client=SimpleNamespace(predict=predict),
        helper=SimpleNamespace(
            layout_image_size=(192, 108),
            prepare_for_extract=lambda *_a, **_kw: (
                [Image.new("RGB", (100, 97)), Image.new("RGB", (800, 50))],
                ["Text Recognition:"] * 2, [Sampling(), Sampling()], [0, 1],
            ),
            post_process=lambda blocks: blocks,
        ),
    )
    source = Image.new("RGB", (1920, 1080))
    blocks, retries, failures = _read_blocks(client, source, False, lambda _: None, allow_partial=True)
    assert blocks == [{"type": "text", "content": "인식된 본문"}]
    assert retries == []
    assert failures == [{"block_index": 0, "kind": "header", "reason": "length"}]
    with pytest.raises(ValueError, match="Token limit reached"):
        _read_blocks(client, source, False, lambda _: None)


@pytest.mark.parametrize("response,needs_review", [("[Non-Text]", False), ("", True), ("기관명", False)])
def test_raster_review_distinguishes_non_text_from_empty_footer(response, needs_review, tmp_path):
    from office_engine.raster import read

    def post_process(blocks):
        for block in blocks:
            if block.content == "[Non-Text]":
                block.content = ""
        return blocks

    client = SimpleNamespace(
        layout_detect=lambda *_args, **_kwargs: [
            Block(type="text", bbox=[0, 0, 1, .5]), Block(type="footer", bbox=[0, .8, 1, 1]),
        ],
        client=SimpleNamespace(predict=lambda _region, prompt, _sampling: prompt),
        helper=SimpleNamespace(
            layout_image_size=(100, 100),
            prepare_for_extract=lambda image, _layout, **_kwargs: (
                [image, image], ["인식된 본문", response], [None, None], [0, 1],
            ),
            post_process=post_process,
        ),
    )

    def recognize(image):
        blocks, _, failures = _read_blocks(client, image, False, lambda _event: None, allow_partial=True)
        return {"blocks": blocks, "region_failures": failures}

    source = BytesIO()
    Image.new("RGB", (100, 100), "white").save(source, "PNG")
    result = read(source.getvalue(), "poster.png", tmp_path, recognize, None)

    assert result["requiresReview"] is needs_review
    assert result["errors"] == (["Empty MinerU footer region."] if needs_review else [])
    assert result["ocrText"] == ("인식된 본문\n\n기관명" if response == "기관명" else "인식된 본문")
