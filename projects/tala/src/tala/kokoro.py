from __future__ import annotations

import json
import os
import time
from collections.abc import Iterator
from pathlib import Path
from typing import Any

from .audio import SAMPLE_RATE, trim_silence
from .phonemes import MAX_PHONEMES, VOCAB, chunk_phonemes, encode, espeak_phonemize, split_sentences

DEFAULT_VOICE = "af_heart"


def _ort_dtype(ort_type: str) -> Any:
    import numpy as np

    return {
        "tensor(int64)": np.int64,
        "tensor(int32)": np.int32,
        "tensor(float)": np.float32,
        "tensor(float16)": np.float16,
    }.get(ort_type, np.float32)


class KokoroEngine:
    """Thin ONNX Runtime wrapper for Kokoro-82M."""

    def __init__(
        self,
        model_path: Path,
        voices_path: Path,
        *,
        threads: int | None = None,
    ) -> None:
        import numpy as np
        import onnxruntime as ort

        opts = ort.SessionOptions()
        opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        opts.intra_op_num_threads = threads or int(os.environ.get("TALA_THREADS", "8"))
        opts.inter_op_num_threads = 1
        self._sess = ort.InferenceSession(
            str(model_path),
            sess_options=opts,
            providers=["CPUExecutionProvider"],
        )
        self._voices = np.load(str(voices_path))
        self._input_dtypes = {inp.name: _ort_dtype(inp.type) for inp in self._sess.get_inputs()}
        self._tokens_input = "input_ids" if "input_ids" in self._input_dtypes else "tokens"
        self.vocab = self._load_vocab()

    def _load_vocab(self) -> dict[str, int]:
        meta = self._sess.get_modelmeta().custom_metadata_map
        raw = meta.get("vocab")
        if raw:
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, dict) and parsed:
                    return {str(k): int(v) for k, v in parsed.items()}
            except (ValueError, TypeError):
                pass
        return VOCAB

    def voice_names(self) -> list[str]:
        return sorted(self._voices.files)

    def synthesize_tokens(
        self,
        tokens: list[int],
        *,
        voice: str = DEFAULT_VOICE,
        speed: float = 1.0,
    ) -> Any:
        import numpy as np

        if voice not in self._voices.files:
            raise ValueError(f"unknown voice {voice!r}; run `tala voices` to list available voices")
        table = self._voices[voice]
        idx = min(len(tokens), len(table) - 1)
        style = np.asarray(table[idx], dtype=self._input_dtypes["style"]).reshape(1, -1)
        speed_dtype = self._input_dtypes["speed"]
        speed_val = max(1, round(speed)) if np.issubdtype(speed_dtype, np.integer) else float(speed)
        inputs = {
            self._tokens_input: np.array(
                [[0, *tokens, 0]], dtype=self._input_dtypes[self._tokens_input]
            ),
            "style": style,
            "speed": np.array([speed_val], dtype=speed_dtype),
        }
        outputs = self._sess.run(None, inputs)
        return np.asarray(outputs[0], dtype=np.float32).ravel()

    def synthesize_stream(
        self,
        text: str,
        *,
        voice: str = DEFAULT_VOICE,
        speed: float = 1.0,
        lang: str = "en-us",
    ) -> Iterator[tuple[Any, float, float]]:
        """Yield (samples, synth_ms, audio_s) per sentence chunk."""
        for sentence in split_sentences(text):
            ipa = espeak_phonemize(sentence, lang=lang, vocab=self.vocab)
            for piece in chunk_phonemes(ipa, limit=MAX_PHONEMES):
                tokens = encode(piece, vocab=self.vocab, limit=MAX_PHONEMES)
                if not tokens:
                    continue
                t0 = time.perf_counter()
                samples = trim_silence(self.synthesize_tokens(tokens, voice=voice, speed=speed))
                elapsed_ms = (time.perf_counter() - t0) * 1000.0
                if samples.size > 0:
                    yield samples, elapsed_ms, samples.size / SAMPLE_RATE
