"""Stream and verify the files of a pinned model revision."""

import hashlib
from pathlib import Path
from typing import Callable, Mapping


def download_verified_files(
    source: str,
    files: Mapping[str, tuple[int, str]],
    destination: Path,
    report: Callable[[int], None],
) -> None:
    import httpx

    downloaded = 0
    with httpx.Client(follow_redirects=True, timeout=60) as client:
        for name, (expected_size, expected_hash) in files.items():
            digest = hashlib.sha256()
            received = 0
            with client.stream("GET", f"{source}/{name}") as response:
                response.raise_for_status()
                with (destination / name).open("xb") as output:
                    for block in response.iter_bytes(chunk_size=1024 * 1024):
                        received += len(block)
                        if received > expected_size:
                            raise ValueError("모델 파일 크기가 배포 정보와 다릅니다.")
                        digest.update(block)
                        output.write(block)
                        report(downloaded + received)
            if received != expected_size or digest.hexdigest() != expected_hash:
                raise ValueError("모델 파일 무결성을 확인하지 못했습니다.")
            downloaded += received
