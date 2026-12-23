"""Moonshine on ONNX Runtime: audio in, text out, greedy decoding with a KV cache.

Two published shapes, told apart by the files in the model directory:

- Streaming (Moonshine v2: tiny 34M, small 123M): frontend, encoder, adapter,
  cross_kv and decoder_kv graphs plus streaming_config.json.
- Merged (Moonshine v1: base 58M): encoder_model and decoder_model_merged.

Both carry tokenizer.bin. Graphs may be .ort or .onnx.
"""

import json
import math
import time
from dataclasses import dataclass
from pathlib import Path

import numpy as np
import onnxruntime as ort

from . import wav

BOS, EOS = 1, 2
# The runtime's own caps: speech never needs more, and a decoder stuck in a
# loop would otherwise run to the end of its context.
TOKENS_PER_SECOND = 6.5
MAX_TOKENS = 448
# The frontend reads silence in place of audio when a chunk is not a multiple
# of its 80-sample frame; the reference runtime feeds 1280 at a time.
CHUNK = 1280
# Moonshine was trained on short utterances and drops words in longer ones.
MAX_SECONDS = 30
# Below this level (dBFS, loudest 20 ms) there is no speech to hear, and the
# model would make some up.
SILENCE_DB = -60


class BadModel(ValueError):
    """The directory does not hold a Moonshine model."""


@dataclass
class Result:
    text: str
    encode_ms: float = 0.0
    decode_ms: float = 0.0


def read_tokenizer(data):
    """tokenizer.bin: each entry is a length (one byte, or two from 128 up) and its bytes."""
    if data[:6] == b"\xff\xffBTOK":
        raise BadModel("tokenizer.bin has a BTOK header; only the flat English form is read")
    tokens, at = [], 0
    while at < len(data):
        size = data[at]
        at += 1
        if size >= 128:
            if at >= len(data):
                raise BadModel("tokenizer.bin is cut short")
            size += data[at] * 128 - 128
            at += 1
        if at + size > len(data):
            raise BadModel("tokenizer.bin is cut short")
        tokens.append(data[at : at + size])
        at += size
    return tokens


def detokenize(tokens, ids):
    """Token ids to text. Control tokens such as </s> and <<ST_1>> are not speech."""
    pieces = (tokens[i] for i in ids if 0 <= i < len(tokens))
    spoken = b"".join(p for p in pieces if not (p[:1] == b"<" and p[-1:] == b">" and len(p) > 2))
    return spoken.decode("utf-8", "replace").replace("\u2581", " ").strip()


def frames_rms(audio, size=320):
    """RMS of each 20 ms frame; the last one may be padded."""
    padded = np.pad(audio, (0, -len(audio) % size))
    return np.sqrt(np.mean(padded.reshape(-1, size) ** 2, axis=1))


def is_silent(audio):
    return not len(audio) or frames_rms(audio).max() < 10 ** (SILENCE_DB / 20)


def segments(audio, longest=MAX_SECONDS * wav.RATE):
    """Splits long audio at its quietest 20 ms in the second half of each window."""
    while len(audio) > longest:
        half = longest // 2
        window = audio[half:longest]
        cut = half + int(np.argmin(frames_rms(window))) * 320
        yield audio[:cut]
        audio = audio[cut:]
    yield audio


def greedy(step, limit, eos=EOS):
    """Feeds each best token back to `step(token) -> logits` until eos or `limit` tokens."""
    out, token = [], BOS
    while len(out) < limit:
        token = int(np.argmax(step(token)))
        if token == eos:
            break
        out.append(token)
    return out


class Model:
    def __init__(self, directory, threads=4):
        self.dir = Path(directory)
        options = ort.SessionOptions()
        options.intra_op_num_threads = threads
        options.inter_op_num_threads = 1
        options.log_severity_level = 3
        self.options = options
        started = time.perf_counter()
        self.config = None
        if (self.dir / "streaming_config.json").exists():
            self.config = json.loads((self.dir / "streaming_config.json").read_text())
            self._load_frontend()
            self.encoder, self.adapter, self.cross, self.decoder = (
                self._session(n) for n in ("encoder", "adapter", "cross_kv", "decoder_kv")
            )
            self._decode = self._decode_streaming
        else:
            self.encoder = self._session("encoder_model")
            self.decoder = self._session("decoder_model_merged")
            self._decode = self._decode_merged
        tokenizer = self.dir / "tokenizer.bin"
        if not tokenizer.exists():
            raise BadModel(f"{self.dir}: no tokenizer.bin")
        self.tokens = read_tokenizer(tokenizer.read_bytes())
        self.load_ms = (time.perf_counter() - started) * 1000

    def _session(self, name):
        for suffix in (".ort", ".onnx"):
            path = self.dir / (name + suffix)
            if path.exists():
                return ort.InferenceSession(
                    str(path), self.options, providers=["CPUExecutionProvider"]
                )
        raise BadModel(f"{self.dir}: no {name}.ort or {name}.onnx")

    def _load_frontend(self):
        """The int8 frontend ships its weights as a second graph whose outputs feed the first."""
        self.frontend_weights = {}
        if (self.dir / "frontend.model.ort").exists():
            weights = self._session("frontend.weights")
            names = [o.name for o in weights.get_outputs()]
            self.frontend_weights = dict(zip(names, weights.run(names, {}), strict=True))
            self.frontend = self._session("frontend.model")
        else:
            self.frontend = self._session("frontend")

    def transcribe(self, audio):
        """Text for float32 16 kHz samples; '' when nothing was said."""
        result = Result("")
        texts = []
        for part in segments(np.asarray(audio, np.float32)):
            if is_silent(part):
                continue
            t0 = time.perf_counter()
            limit = min(MAX_TOKENS, math.ceil(len(part) / wav.RATE * TOKENS_PER_SECOND))
            part = np.pad(part, (0, -len(part) % CHUNK))
            step = self._decode(part[None])
            t1 = time.perf_counter()
            texts.append(detokenize(self.tokens, greedy(step, limit)))
            result.encode_ms += (t1 - t0) * 1000
            result.decode_ms += (time.perf_counter() - t1) * 1000
        result.text = " ".join(t for t in texts if t)
        return result

    def _decode_streaming(self, audio):
        c = self.config
        shapes = c["frontend_state_shapes"]
        ints = ("sample_len", "frame_count")
        state = {k: np.zeros(s, np.int64 if k in ints else np.float32) for k, s in shapes.items()}
        features = self.frontend.run(
            ["features"], {"audio_chunk": audio, **state, **self.frontend_weights}
        )[0]
        encoded = self.encoder.run(["encoded"], {"features": features})[0]
        memory = self.adapter.run(
            ["memory"], {"encoded": encoded, "pos_offset": np.zeros(1, np.int64)}
        )[0]
        k_cross, v_cross = self.cross.run(["k_cross", "v_cross"], {"memory": memory})
        empty = np.zeros((c["depth"], 1, c["nheads"], 0, c["head_dim"]), np.float32)
        cache = [empty, empty]

        def step(token):
            logits, *cache[:] = self.decoder.run(
                ["logits", "out_k_self", "out_v_self"],
                {
                    "token": np.array([[token]], np.int64),
                    "k_self": cache[0],
                    "v_self": cache[1],
                    "out_k_cross": k_cross,
                    "out_v_cross": v_cross,
                },
            )
            return logits[0, -1]

        return step

    def _decode_merged(self, audio):
        def with_mask(session, feeds, name, length):
            if any(i.name == name for i in session.get_inputs()):
                feeds[name] = np.ones((1, length), np.int64)
            return feeds

        hidden = self.encoder.run(
            None, with_mask(self.encoder, {"input_values": audio}, "attention_mask", audio.shape[1])
        )[0]
        fixed = with_mask(
            self.decoder,
            {"encoder_hidden_states": hidden},
            "encoder_attention_mask",
            audio.shape[1],
        )
        past = {
            i.name: np.zeros((1, i.shape[1], 0, i.shape[3]), np.float32)
            for i in self.decoder.get_inputs()
            if i.name.startswith("past_key_values.")
        }
        names = [o.name for o in self.decoder.get_outputs()]
        first = [True]

        def step(token):
            out = dict(
                zip(
                    names,
                    self.decoder.run(
                        names,
                        {
                            "input_ids": np.array([[token]], np.int64),
                            "use_cache_branch": np.array([not first[0]]),
                            **fixed,
                            **past,
                        },
                    ),
                    strict=True,
                )
            )
            for name in past:
                # The cached branch returns empty cross-attention entries, so
                # the ones from the first step have to be kept.
                if first[0] or ".encoder." not in name:
                    past[name] = out[name.replace("past_key_values", "present")]
            first[0] = False
            return out["logits"][0, -1]

        return step
