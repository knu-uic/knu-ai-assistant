import struct
import json
import extractors.attachments as attachments
from extractors.attachments import _hwp_record_stream_text
from extractors.hwp_structured import _counter_f1


def _record(tag_id: int, payload: bytes) -> bytes:
    header = tag_id | (len(payload) << 20)
    return struct.pack("<I", header) + payload


def test_hwp_record_stream_extracts_paragraph_text_and_skips_controls():
    # tab control은 8 UTF-16 units이고 나머지 7개 payload는 본문으로 읽으면 안 된다.
    tab_control = [9, 0xAC00, 0xB098, 0, 0, 0, 0, 0]
    units = [ord("공"), ord("주"), *tab_control, ord("대"), ord("학"), 13, ord("요"), ord("람")]
    paragraph = struct.pack(f"<{len(units)}H", *units)
    stream = _record(66, b"ignored") + _record(67, paragraph)

    assert _hwp_record_stream_text(stream) == "공주 대학\n요람"


def test_hwp_record_stream_combines_utf16_surrogate_pairs():
    payload = "학교 U0001F3EB".encode("utf-16le")

    assert _hwp_record_stream_text(_record(67, payload)) == "학교 U0001F3EB"


def test_distribution_bodytext_is_not_compared_with_viewtext(monkeypatch):
    import io
    class DistributionOle:
        def __enter__(self): return self
        def __exit__(self, *args): pass
        def exists(self, name): return name == 'FileHeader'
        def openstream(self, name):
            assert name == 'FileHeader', 'compatibility BodyText must not be used as audit text'
            header = bytearray(40)
            struct.pack_into('<I', header, 36, 0x5)
            return io.BytesIO(header)
    monkeypatch.setattr(attachments.olefile, 'OleFileIO', lambda *_: DistributionOle())
    assert attachments._hwp5_ole_body_text(b'distribution') is None


def test_cross_parser_score_ignores_spacing_but_detects_missing_content():
    complete = "2026학년도 장학금 신청 기간 9월 1일 문의 학생복지과"
    spacing_only = "2026학년도   장학금\n신청 기간 9월 1일 문의 학생복지과"
    missing = "2026학년도 장학금"

    assert _counter_f1(complete, spacing_only) == 1.0
    assert _counter_f1(complete, missing) < _counter_f1(complete, spacing_only)


def test_attachment_download_checkpoint_reuses_cached_file(tmp_path, monkeypatch):
    calls = []
    monkeypatch.setattr(attachments, "_document_assets_root", lambda: tmp_path)
    monkeypatch.setattr(
        attachments,
        "_download",
        lambda _url, _context: calls.append("download") or b"image-bytes",
    )
    monkeypatch.setattr(attachments, "_analyze_image", lambda *_args: {
        "status":"complete", "ocrText": "그림 내용", "description": "", "searchText":"그림 내용",
    })
    progress = []
    att = {
        "filename": "안내.png",
        "download_url": "https://example.test/guide.png",
        "preview_url": None,
    }

    attachments.attachment_to_text(att, object(), progress_callback=progress.append)
    saved_steps = progress[-1]["substeps"]
    monkeypatch.setattr(
        attachments,
        "_download",
        lambda *_args: (_ for _ in ()).throw(AssertionError("downloaded twice")),
    )
    restored = []
    text, meta = attachments.attachment_to_text(
        att,
        object(),
        progress_callback=restored.append,
        resume_substeps=saved_steps,
    )

    assert calls == ["download"]
    assert text.endswith("그림 내용")
    assert meta["raw_bytes"] == b"image-bytes"
    assert restored[0]["substeps"][0]["restored"] is True
