from __future__ import annotations

import contextlib
import os
import shutil
import subprocess
import wave
from pathlib import Path
from typing import Any

SAMPLE_RATE = 24000


def float_to_pcm16(samples: Any) -> bytes:
    """Convert float audio samples in [-1, 1] to little-endian signed 16-bit PCM bytes."""
    import numpy as np

    arr = np.asarray(samples, dtype=np.float32).ravel()
    if arr.size == 0:
        return b""
    clean = np.nan_to_num(arr, nan=0.0, posinf=1.0, neginf=-1.0)
    clipped = np.clip(clean, -1.0, 1.0)
    pcm = np.rint(clipped * 32767.0).astype("<i2")
    return pcm.tobytes()


def trim_silence(samples: Any, threshold: float = 0.01, pad: int = 1200) -> Any:
    """Trim leading and trailing near-silence while keeping PAD samples of tail."""
    import numpy as np

    arr = np.asarray(samples, dtype=np.float32).ravel()
    if arr.size == 0:
        return arr
    loud = np.flatnonzero(np.abs(arr) >= threshold)
    if loud.size == 0:
        return arr[:0]
    start = max(0, int(loud[0]) - pad)
    end = min(arr.size, int(loud[-1]) + pad + 1)
    return arr[start:end]


def write_wav(path: Path, pcm_chunks: list[bytes], sample_rate: int = SAMPLE_RATE) -> None:
    """Write 16-bit mono PCM chunks to a standard WAV file."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as wav:
        wav.setnchannels(1)
        wav.setsampwidth(2)
        wav.setframerate(sample_rate)
        for chunk in pcm_chunks:
            if chunk:
                wav.writeframes(chunk)


def player_argv(sample_rate: int = SAMPLE_RATE) -> list[str]:
    """Return the argv for streaming raw s16le mono PCM to PipeWire (or ALSA)."""
    override = os.environ.get("TALA_PLAYER")
    if override:
        return override.split()
    if pw_cat := shutil.which("pw-cat"):
        return [
            pw_cat,
            "--playback",
            "--raw",
            "--rate",
            str(sample_rate),
            "--channels",
            "1",
            "--format",
            "s16",
            "-",
        ]
    if aplay := shutil.which("aplay"):
        return [aplay, "-q", "-t", "raw", "-f", "S16_LE", "-r", str(sample_rate), "-c", "1", "-"]
    raise FileNotFoundError("neither pw-cat nor aplay found on PATH")


class AudioStream:
    """Streams raw 16-bit mono PCM chunks to the desktop audio sink."""

    def __init__(self, sample_rate: int = SAMPLE_RATE) -> None:
        self._argv = player_argv(sample_rate)
        self._proc: subprocess.Popen[bytes] | None = None

    def __enter__(self) -> AudioStream:
        self._proc = subprocess.Popen(self._argv, stdin=subprocess.PIPE)
        return self

    def write(self, pcm: bytes) -> None:
        if not pcm:
            return
        if self._proc is None or self._proc.stdin is None:
            raise RuntimeError("AudioStream is not open")
        self._proc.stdin.write(pcm)
        self._proc.stdin.flush()

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        if self._proc is None:
            return
        if self._proc.stdin is not None:
            with contextlib.suppress(BrokenPipeError):
                self._proc.stdin.close()
        if exc_type is not None:
            self._proc.terminate()
        rc = self._proc.wait()
        if exc_type is None and rc != 0:
            raise RuntimeError(f"audio player exited with {rc}: {' '.join(self._argv)}")
