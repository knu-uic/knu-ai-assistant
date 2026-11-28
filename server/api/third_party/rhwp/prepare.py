"""Build the pinned source snapshot once; the app runs only the native binary."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tarfile

ROOT = Path(__file__).resolve().parent
SOURCE_SHA256 = "3de7f37c13703a5718d02f81790fa710040a7f508c0765e17cacbee54c193519"


def prepare_source():
    archive = ROOT / "upstream.tar.gz"
    if hashlib.sha256(archive.read_bytes()).hexdigest() != SOURCE_SHA256:
        raise ValueError("rhwp source snapshot checksum mismatch")
    upstream = ROOT / "build/upstream"
    upstream.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive) as source:
        source.extractall(upstream, filter="data")
    return upstream


if __name__ == "__main__":
    prepare_source()
    subprocess.run(["cargo", "build", "--release", "--locked"], cwd=ROOT, check=True)
    suffix = ".exe" if __import__("sys").platform == "win32" else ""
    binary = ROOT / ("target/release/knu-hwp-reader" + suffix)
    shutil.copy2(binary, ROOT / ("build/knu-hwp-reader" + suffix))
    (ROOT / "build/version.json").write_text(json.dumps({
        "rhwp": "0.7.17", "revision": "03351190ec35436e58cbfee0aa9278a8fdc04a59",
        "source_sha256": SOURCE_SHA256,
    }) + "\n")
    # Keep only the executable and version marker in release staging.
    if "--clean-build" in __import__("sys").argv:
        shutil.rmtree(ROOT / "target")
        shutil.rmtree(ROOT / "build/upstream")
