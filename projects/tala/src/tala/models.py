from __future__ import annotations

import os
import sys
import urllib.request
from pathlib import Path

RELEASE_BASE = "https://github.com/thewh1teagle/kokoro-onnx/releases/download/model-files-v1.0"

MODEL_FILES: dict[str, str] = {
    "int8": "kokoro-v1.0.int8.onnx",
    "fp16": "kokoro-v1.0.fp16.onnx",
    "fp32": "kokoro-v1.0.onnx",
}
VOICES_FILE = "voices-v1.0.bin"


def data_dir(env: dict[str, str] | None = None) -> Path:
    """Resolve where tala stores Kokoro ONNX weights and voices."""
    e = os.environ if env is None else env
    if custom := e.get("TALA_DATA_DIR"):
        return Path(custom)
    xdg = e.get("XDG_DATA_HOME")
    base = Path(xdg) if xdg else Path(e.get("HOME", str(Path.home()))) / ".local" / "share"
    return base / "tala"


def download_file(url: str, dest: Path) -> Path:
    """Atomically download URL to DEST."""
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_name(dest.name + ".part")
    print(f"tala: downloading {dest.name} ...", file=sys.stderr, flush=True)
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "tala/0.1"})
        with urllib.request.urlopen(req, timeout=120) as resp, part.open("wb") as out:
            while chunk := resp.read(1 << 18):
                out.write(chunk)
        part.replace(dest)
    except BaseException:
        part.unlink(missing_ok=True)
        raise
    return dest


def ensure_models(
    variant: str = "fp32",
    *,
    root: Path | None = None,
    allow_download: bool = True,
) -> tuple[Path, Path]:
    """Return (model_path, voices_path), downloading missing files when allowed."""
    if variant not in MODEL_FILES:
        raise ValueError(f"unknown model variant {variant!r}; choose from {', '.join(MODEL_FILES)}")
    base = root or data_dir()
    model_name = MODEL_FILES[variant]
    model_path = base / model_name
    voices_path = base / VOICES_FILE

    for name, path in ((model_name, model_path), (VOICES_FILE, voices_path)):
        if not path.is_file():
            if not allow_download:
                raise FileNotFoundError(
                    f"missing {path}; run `tala download --model {variant}` first"
                )
            download_file(f"{RELEASE_BASE}/{name}", path)
    return model_path, voices_path
