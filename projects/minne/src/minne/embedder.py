"""CPU ONNX Runtime 1.22.0 bge-small-en-v1.5 embedder with pure-Python WordPiece.

Zero transformers/tokenizers dependency so indexing runs directly on Guix's
onnxruntime + numpy packages and degrades cleanly to FTS5-only when absent.
"""

from __future__ import annotations

import hashlib
import os
import pathlib
import unicodedata
import urllib.request
from dataclasses import dataclass
from typing import Any, Sequence

try:
    import numpy as np
except ImportError:
    np = None  # type: ignore[assignment]

try:
    import onnxruntime as ort
except ImportError:
    ort = None  # type: ignore[assignment]

MODEL_ID = "BAAI/bge-small-en-v1.5"
EMBED_DIM = 384
MAX_SEQ_LEN = 512
BGE_QUERY_PREFIX = "Represent this sentence for searching relevant passages: "

MODEL_URLS = {
    "fp32": {
        "vocab.txt": "https://huggingface.co/BAAI/bge-small-en-v1.5/resolve/main/vocab.txt",
        "model.onnx": "https://huggingface.co/BAAI/bge-small-en-v1.5/resolve/main/onnx/model.onnx",
    },
    "int8": {
        "vocab.txt": "https://huggingface.co/BAAI/bge-small-en-v1.5/resolve/main/vocab.txt",
        "model_quantized.onnx": "https://huggingface.co/Xenova/bge-small-en-v1.5/resolve/main/onnx/model_quantized.onnx",
    },
}


def default_model_dir() -> pathlib.Path:
    env_dir = os.environ.get("MINNE_MODEL_DIR")
    if env_dir:
        return pathlib.Path(env_dir).expanduser()
    xdg = os.environ.get("XDG_DATA_HOME", str(pathlib.Path.home() / ".local/share"))
    return pathlib.Path(xdg) / "minne" / "models" / "bge-small-en-v1.5"


def _is_punctuation(ch: str) -> bool:
    cp = ord(ch)
    if (33 <= cp <= 47) or (58 <= cp <= 64) or (91 <= cp <= 96) or (123 <= cp <= 126):
        return True
    return unicodedata.category(ch).startswith("P")


def _is_control(ch: str) -> bool:
    if ch in ("\t", "\n", "\r"):
        return False
    return unicodedata.category(ch) in ("Cc", "Cf")


def _is_cjk(cp: int) -> bool:
    return (
        (0x4E00 <= cp <= 0x9FFF)
        or (0x3400 <= cp <= 0x4DBF)
        or (0x20000 <= cp <= 0x2A6DF)
        or (0x2A700 <= cp <= 0x2B73F)
        or (0x2B740 <= cp <= 0x2B81F)
        or (0x2B820 <= cp <= 0x2CEAF)
        or (0xF900 <= cp <= 0xFAFF)
        or (0x2F800 <= cp <= 0x2FA1F)
    )


def _strip_accents(text: str) -> str:
    return "".join(ch for ch in unicodedata.normalize("NFD", text) if unicodedata.category(ch) != "Mn")


class BertWordPieceTokenizer:
    """Minimal uncased BERT WordPiece tokenizer reading standard vocab.txt."""

    def __init__(self, vocab: dict[str, int], max_word_chars: int = 100):
        self.vocab = vocab
        self.max_word_chars = max_word_chars
        self.pad_id = vocab["[PAD]"]
        self.unk_id = vocab["[UNK]"]
        self.cls_id = vocab["[CLS]"]
        self.sep_id = vocab["[SEP]"]

    @classmethod
    def from_file(cls, vocab_path: pathlib.Path) -> "BertWordPieceTokenizer":
        vocab: dict[str, int] = {}
        with vocab_path.open("r", encoding="utf-8") as f:
            for idx, line in enumerate(f):
                tok = line.rstrip("\r\n")
                if tok:
                    vocab[tok] = idx
        return cls(vocab)

    def _basic_tokenize(self, text: str) -> list[str]:
        cleaned: list[str] = []
        for ch in text:
            cp = ord(ch)
            if cp == 0 or cp == 0xFFFD or _is_control(ch):
                continue
            if ch.isspace():
                cleaned.append(" ")
            elif _is_cjk(cp):
                cleaned.append(f" {ch} ")
            else:
                cleaned.append(ch)
        out: list[str] = []
        for raw_tok in "".join(cleaned).split():
            lowered = _strip_accents(raw_tok.lower())
            buf: list[str] = []
            for ch in lowered:
                if _is_punctuation(ch):
                    if buf:
                        out.append("".join(buf))
                        buf = []
                    out.append(ch)
                else:
                    buf.append(ch)
            if buf:
                out.append("".join(buf))
        return out

    def _wordpiece(self, token: str) -> list[int]:
        if len(token) > self.max_word_chars:
            return [self.unk_id]
        ids: list[int] = []
        start = 0
        n = len(token)
        while start < n:
            end = n
            found: int | None = None
            while start < end:
                sub = token[start:end] if start == 0 else "##" + token[start:end]
                tid = self.vocab.get(sub)
                if tid is not None:
                    found = tid
                    break
                end -= 1
            if found is None:
                return [self.unk_id]
            ids.append(found)
            start = end
        return ids

    def encode(self, text: str, max_length: int = MAX_SEQ_LEN) -> tuple[list[int], list[int], list[int]]:
        pieces: list[int] = []
        budget = max(0, max_length - 2)
        if budget > 0:
            for tok in self._basic_tokenize(text):
                for tid in self._wordpiece(tok):
                    if len(pieces) >= budget:
                        break
                    pieces.append(tid)
                if len(pieces) >= budget:
                    break
        input_ids = [self.cls_id] + pieces + [self.sep_id]
        attention_mask = [1] * len(input_ids)
        token_type_ids = [0] * len(input_ids)
        return input_ids, attention_mask, token_type_ids

    def encode_batch(
        self, texts: Sequence[str], max_length: int = MAX_SEQ_LEN
    ) -> tuple[list[list[int]], list[list[int]], list[list[int]]]:
        encoded = [self.encode(t, max_length=max_length) for t in texts]
        pad_len = max((len(x[0]) for x in encoded), default=2)
        ids_batch: list[list[int]] = []
        mask_batch: list[list[int]] = []
        type_batch: list[list[int]] = []
        for ids, mask, types in encoded:
            pad = pad_len - len(ids)
            ids_batch.append(ids + [self.pad_id] * pad)
            mask_batch.append(mask + [0] * pad)
            type_batch.append(types + [0] * pad)
        return ids_batch, mask_batch, type_batch


@dataclass(frozen=True)
class ModelStatus:
    ort_available: bool
    ort_version: str | None
    numpy_available: bool
    model_dir: str
    model_path: str | None
    vocab_path: str | None
    variant: str | None
    ready: bool
    reason: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "model_id": MODEL_ID,
            "ort_available": self.ort_available,
            "ort_version": self.ort_version,
            "numpy_available": self.numpy_available,
            "model_dir": self.model_dir,
            "model_path": self.model_path,
            "vocab_path": self.vocab_path,
            "variant": self.variant,
            "ready": self.ready,
            "reason": self.reason,
        }


def detect_model(model_dir: pathlib.Path | None = None) -> ModelStatus:
    mdir = pathlib.Path(model_dir) if model_dir is not None else default_model_dir()
    ort_ok = ort is not None
    ort_ver = getattr(ort, "__version__", None) if ort_ok else None
    np_ok = np is not None

    vocab = mdir / "vocab.txt"
    vocab_path = str(vocab) if vocab.is_file() and vocab.stat().st_size > 0 else None

    # Prefer int8 on M1 ARM64 NEON: measured 2.2x faster and 4x smaller than fp32 for bge-small.
    model_path = None
    variant = None
    for cand, vname in (("model_quantized.onnx", "int8"), ("model.onnx", "fp32")):
        p = mdir / cand
        if p.is_file() and p.stat().st_size > 0:
            model_path = str(p)
            variant = vname
            break

    if not ort_ok:
        reason = "onnxruntime Python module not available; running FTS5-only"
    elif not np_ok:
        reason = "numpy Python module not available; running FTS5-only"
    elif not vocab_path or not model_path:
        reason = (
            f"bge-small-en-v1.5 weights not cached in {mdir}; "
            "running FTS5-only (run `minne fetch-model` or set MINNE_MODEL_DIR)"
        )
    else:
        reason = "ready"

    return ModelStatus(
        ort_available=ort_ok,
        ort_version=ort_ver,
        numpy_available=np_ok,
        model_dir=str(mdir),
        model_path=model_path,
        vocab_path=vocab_path,
        variant=variant,
        ready=bool(ort_ok and np_ok and vocab_path and model_path),
        reason=reason,
    )


def fetch_bge_model(model_dir: pathlib.Path | None = None, variant: str = "int8") -> dict[str, Any]:
    if variant not in MODEL_URLS:
        raise ValueError(f"unsupported variant {variant!r}; choose 'fp32' or 'int8'")
    mdir = pathlib.Path(model_dir) if model_dir is not None else default_model_dir()
    mdir.mkdir(parents=True, exist_ok=True)
    downloaded: dict[str, dict[str, Any]] = {}
    for fname, url in MODEL_URLS[variant].items():
        dest = mdir / fname
        tmp = mdir / f".{fname}.tmp.{os.getpid()}"
        req = urllib.request.Request(url, headers={"User-Agent": "minne/0.1"})
        h = hashlib.sha256()
        total = 0
        try:
            with urllib.request.urlopen(req, timeout=180) as resp, tmp.open("wb") as out:
                while True:
                    chunk = resp.read(1 << 18)
                    if not chunk:
                        break
                    out.write(chunk)
                    h.update(chunk)
                    total += len(chunk)
                out.flush()
                os.fsync(out.fileno())
            if total == 0:
                raise RuntimeError(f"empty download from {url}")
            os.replace(tmp, dest)
        except Exception:
            tmp.unlink(missing_ok=True)
            raise
        downloaded[fname] = {"path": str(dest), "bytes": total, "sha256": h.hexdigest()}
    return {"model_id": MODEL_ID, "variant": variant, "model_dir": str(mdir), "files": downloaded}


class OnnxBgeEmbedder:
    """CPU ONNX Runtime bge-small-en-v1.5 encoder yielding L2-normalized 384-d float32 vectors."""

    def __init__(self, model_dir: pathlib.Path | None = None, *, intra_threads: int = 4):
        status = detect_model(model_dir)
        if not status.ready or not status.model_path or not status.vocab_path:
            raise RuntimeError(status.reason)
        assert ort is not None and np is not None
        self.status = status
        self.tokenizer = BertWordPieceTokenizer.from_file(pathlib.Path(status.vocab_path))
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = max(1, intra_threads)
        opts.inter_op_num_threads = 1
        opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL
        self.session = ort.InferenceSession(
            status.model_path,
            sess_options=opts,
            providers=["CPUExecutionProvider"],
        )
        self.input_names = {inp.name for inp in self.session.get_inputs()}
        self.fingerprint = hashlib.sha256(
            f"{MODEL_ID}:{status.variant}:{pathlib.Path(status.model_path).stat().st_size}".encode()
        ).digest()

    def encode_passages(self, texts: Sequence[str], batch_size: int = 16, max_length: int = 256) -> Any:
        assert np is not None
        if not texts:
            return np.zeros((0, EMBED_DIM), dtype=np.float32)
        encoded = [self.tokenizer.encode(t, max_length=max_length) for t in texts]
        # Length-bucket batches so one long passage does not pad 15 short passages to max_length.
        order = sorted(range(len(encoded)), key=lambda idx: len(encoded[idx][0]))
        out = np.zeros((len(encoded), EMBED_DIM), dtype=np.float32)
        step = max(1, batch_size)
        for i in range(0, len(order), step):
            idxs = order[i : i + step]
            pad_len = max(len(encoded[idx][0]) for idx in idxs)
            ids_b = [encoded[idx][0] + [self.tokenizer.pad_id] * (pad_len - len(encoded[idx][0])) for idx in idxs]
            mask_b = [encoded[idx][1] + [0] * (pad_len - len(encoded[idx][1])) for idx in idxs]
            type_b = [encoded[idx][2] + [0] * (pad_len - len(encoded[idx][2])) for idx in idxs]
            feeds: dict[str, Any] = {
                "input_ids": np.asarray(ids_b, dtype=np.int64),
                "attention_mask": np.asarray(mask_b, dtype=np.int64),
            }
            if "token_type_ids" in self.input_names:
                feeds["token_type_ids"] = np.asarray(type_b, dtype=np.int64)
            hidden = self.session.run(None, feeds)[0]
            cls_vecs = hidden[:, 0, :].astype(np.float32)
            norms = np.linalg.norm(cls_vecs, axis=1, keepdims=True)
            norms = np.where(norms > 1e-12, norms, 1.0)
            normed = cls_vecs / norms
            for row_i, orig_idx in enumerate(idxs):
                out[orig_idx] = normed[row_i]
        return out

    def encode_query(self, query: str, max_length: int = 128) -> Any:
        prefixed = BGE_QUERY_PREFIX + query.strip()
        return self.encode_passages([prefixed], batch_size=1, max_length=max_length)[0]
