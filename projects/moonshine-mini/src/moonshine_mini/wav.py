"""16 kHz mono s16 audio, from WAV files or raw recorder bytes."""

import struct
from pathlib import Path

import numpy as np

RATE = 16000
PCM = 1
EXTENSIBLE = 0xFFFE


class BadWav(ValueError):
    """The file is not 16 kHz mono s16 WAV."""


def from_pcm(raw):
    """Little-endian s16 bytes to float32 in [-1, 1). A trailing odd byte is dropped."""
    return np.frombuffer(raw, "<i2", len(raw) // 2).astype(np.float32) / 32768


def decode(data):
    """WAV bytes to float32 samples."""
    if data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise BadWav("not a WAV file")
    at, fmt = 12, None
    while at + 8 <= len(data):
        kind, size = struct.unpack_from("<4sI", data, at)
        body = at + 8
        if kind == b"fmt ":
            if size < 16 or body + 16 > len(data):
                raise BadWav("short fmt chunk")
            fmt = struct.unpack_from("<HHIIHH", data, body)
            tag, channels, rate, _, _, bits = fmt
            if tag not in (PCM, EXTENSIBLE) or (channels, rate, bits) != (1, RATE, 16):
                raise BadWav(
                    f"need 16 kHz mono s16, got {rate} Hz, {channels} channels, {bits} bits"
                )
        elif kind == b"data":
            if fmt is None:
                raise BadWav("data chunk before fmt")
            # A recorder killed mid-write leaves a size of 0 or 0xFFFFFFFF, so
            # the bytes that are really there win. An empty recording also has
            # size 0, but its RIFF size covers the whole file.
            unfinished = struct.unpack_from("<I", data, 4)[0] + 8 < len(data)
            end = len(data) if size == 0 and unfinished else min(len(data), body + size)
            return from_pcm(data[body:end])
        at = body + size + (size & 1)
    raise BadWav("no data chunk")


def read(path):
    return decode(Path(path).read_bytes())
