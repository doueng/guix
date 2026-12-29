from __future__ import annotations

import io
import math
import tempfile
import wave
from pathlib import Path

from hypothesis import given, settings
from hypothesis import strategies as st

from tala.audio import SAMPLE_RATE, float_to_pcm16, write_wav
from tala.cli import parse_args
from tala.phonemes import (
    MAX_PHONEMES,
    VOCAB,
    chunk_phonemes,
    encode,
    normalize_ipa,
    split_sentences,
)

VOCAB_CHARS = sorted(VOCAB.keys())


def test_chunk_phonemes_invariants() -> None:
    reached: set[str] = set()

    @settings(max_examples=120, deadline=None)
    @given(
        text=st.text(alphabet=VOCAB_CHARS, min_size=0, max_size=260),
        limit=st.integers(min_value=5, max_value=80),
    )
    def prop(text: str, limit: int) -> None:
        chunks = chunk_phonemes(text, limit=limit)
        stripped = text.strip()
        if not stripped:
            reached.add("empty")
            assert chunks == []
            return
        if len(stripped) <= limit:
            reached.add("single")
            assert chunks == [stripped]
        else:
            reached.add("multi")
            assert len(chunks) >= 2
        for chunk in chunks:
            assert chunk
            assert len(chunk) <= limit
        assert "".join(chunks).replace(" ", "") == stripped.replace(" ", "")

    prop()
    assert {"empty", "single", "multi"} <= reached, f"missed branches: {reached}"


def test_encode_and_normalize_invariants() -> None:
    reached: set[str] = set()

    @settings(max_examples=100, deadline=None)
    @given(raw=st.text(min_size=0, max_size=120))
    def prop(raw: str) -> None:
        ipa = normalize_ipa(raw)
        assert all(ch in VOCAB for ch in ipa)
        ids = encode(ipa, limit=MAX_PHONEMES)
        assert len(ids) == len(ipa)
        assert all(v in VOCAB.values() for v in ids)
        reached.add("nonempty" if ids else "empty")

    prop()
    assert {"empty", "nonempty"} <= reached


def test_pcm16_and_wav_boundaries() -> None:
    import numpy as np

    reached: set[str] = set()

    @settings(max_examples=80, deadline=None)
    @given(
        vals=st.lists(
            st.one_of(
                st.floats(min_value=-3.0, max_value=3.0, allow_nan=False, allow_infinity=False),
                st.sampled_from([float("nan"), float("inf"), float("-inf")]),
            ),
            min_size=0,
            max_size=64,
        )
    )
    def prop(vals: list[float]) -> None:
        pcm = float_to_pcm16(vals)
        assert len(pcm) == 2 * len(vals)
        arr = np.frombuffer(pcm, dtype="<i2")
        assert all(-32768 <= int(x) <= 32767 for x in arr)
        if any(math.isnan(v) or math.isinf(v) for v in vals):
            reached.add("nonfinite")
        if any(not math.isnan(v) and abs(v) > 1.0 for v in vals):
            reached.add("clipped")
        if not vals:
            reached.add("empty")
        else:
            reached.add("samples")

        with tempfile.TemporaryDirectory() as td:
            out = Path(td) / "out.wav"
            write_wav(out, [pcm], sample_rate=SAMPLE_RATE)
            with wave.open(io.BytesIO(out.read_bytes()), "rb") as w:
                assert w.getnchannels() == 1
                assert w.getsampwidth() == 2
                assert w.getframerate() == SAMPLE_RATE
                assert w.getnframes() == len(vals)

    prop()
    assert {"empty", "samples", "clipped", "nonfinite"} <= reached, f"missed: {reached}"


def test_split_sentences_and_cli_speed_bounds() -> None:
    assert split_sentences("   ") == []
    assert split_sentences("First. Second!\nThird?") == ["First.", "Second!", "Third?"]

    for bad in ("0", "-0.5", "5.0"):
        try:
            parse_args(["--speed", bad, "hi"])
            raise AssertionError(f"expected ValueError for --speed {bad}")
        except ValueError:
            pass
    ok = parse_args(["--voice", "af_bella", "--speed", "1.1", "hello", "world"])
    assert (ok.voice, ok.speed, ok.text) == ("af_bella", 1.1, ["hello", "world"])


if __name__ == "__main__":
    test_chunk_phonemes_invariants()
    test_encode_and_normalize_invariants()
    test_pcm16_and_wav_boundaries()
    test_split_sentences_and_cli_speed_bounds()
    print("tala properties: all passed")
