"""Import the authorized arm64 inference runtime from Anima 369."""
import hashlib
from pathlib import Path
import sys
from zipfile import ZipFile

apk = Path(sys.argv[1])
if hashlib.sha256(apk.read_bytes()).hexdigest() != '565c62978f0551cc23070dce2a1077c8f21da9efd55bd96325b13c486f10407a':
    raise SystemExit("Expected anima-369.apk")
main = Path(__file__).parent / "app/src/main"
libs = main / "jniLibs/arm64-v8a"
libs.mkdir(parents=True, exist_ok=True)
with ZipFile(apk) as archive:
    for name in ("anima", "LiteRt", "LiteRtDispatch_MediaTek", "LiteRtCompilerPlugin_MediaTek", "c++_shared"):
        path = libs / f"lib{name}.so"
        data = archive.read(f"lib/arm64-v8a/{path.name}")
        if path.exists() and path.read_bytes() != data:
            raise SystemExit(f"Conflicting runtime at {path}")
        path.write_bytes(data)
    (main / "assets/anima-tok.bin").write_bytes(archive.read("assets/tok.bin"))
