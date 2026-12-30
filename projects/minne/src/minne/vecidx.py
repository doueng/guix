"""16 KB page-aligned MINNEVC2 file-backed mmap vector index.

Binary layout matches spikes/moonshots/07-minne/vecidx_bench.zig:
  [0 .. 16384):      Header (<8sIIII: magic="MINNEVC2", dim=384, count=N, layout=1, flags)
                     followed by optional 32-byte model fingerprint and zero padding.
  [vecs_off ..):     N * dim int8 vectors, 16 KB aligned.
  [scales_off ..):   N * 4-byte float32 scales, 16 KB aligned.
  [ids_off ..):      N * 4-byte uint32 span_ids, 16 KB aligned.
"""

from __future__ import annotations

import array
import math
import mmap
import os
import pathlib
import struct
from dataclasses import dataclass
from typing import Iterable, Sequence

try:
    import numpy as np
except ImportError:
    np = None  # type: ignore[assignment]

MAGIC = b"MINNEVC2"
PAGE_ALIGN = 16384
VEC_DIM = 384
LAYOUT_SOA = 1
FLAG_NEURAL_ONNX = 1 << 0


def align_up(value: int, alignment: int = PAGE_ALIGN) -> int:
    if alignment <= 0:
        raise ValueError("alignment must be positive")
    return (value + alignment - 1) & ~(alignment - 1)


@dataclass(frozen=True)
class VecidxLayout:
    dim: int
    count: int
    layout: int
    flags: int
    model_fp: bytes
    vecs_off: int
    scales_off: int
    ids_off: int
    total_size: int


def compute_layout(count: int, dim: int = VEC_DIM, flags: int = 0, model_fp: bytes = b"") -> VecidxLayout:
    if count < 0 or dim <= 0:
        raise ValueError(f"invalid count={count} or dim={dim}")
    vecs_off = PAGE_ALIGN
    scales_off = vecs_off + align_up(count * dim, PAGE_ALIGN)
    ids_off = scales_off + align_up(count * 4, PAGE_ALIGN)
    total_size = ids_off + align_up(count * 4, PAGE_ALIGN)
    return VecidxLayout(
        dim=dim,
        count=count,
        layout=LAYOUT_SOA,
        flags=flags,
        model_fp=model_fp[:32].ljust(32, b"\x00"),
        vecs_off=vecs_off,
        scales_off=scales_off,
        ids_off=ids_off,
        total_size=total_size,
    )


def quantize_l2_int8(vec: Sequence[float]) -> tuple[bytes, float]:
    """L2-normalize VEC and symmetric-quantize to int8 in [-127, 127] with float32 scale."""
    if np is not None:
        arr = np.asarray(vec, dtype=np.float32)
        norm = float(np.linalg.norm(arr))
        if norm <= 1e-12:
            return bytes(arr.shape[0]), 1.0
        unit = arr / norm
        max_abs = float(np.max(np.abs(unit)))
        if max_abs <= 1e-12:
            return bytes(arr.shape[0]), 1.0
        scale = max_abs / 127.0
        q = np.clip(np.rint(unit / scale), -127, 127).astype(np.int8)
        return q.tobytes(), float(scale)

    sq = sum(float(v) * float(v) for v in vec)
    norm = math.sqrt(sq)
    if norm <= 1e-12:
        return bytes(len(vec)), 1.0
    inv = 1.0 / norm
    unit = [float(v) * inv for v in vec]
    max_abs = max(abs(v) for v in unit)
    if max_abs <= 1e-12:
        return bytes(len(vec)), 1.0
    scale = max_abs / 127.0
    q_arr = array.array("b", (max(-127, min(127, int(round(v / scale)))) for v in unit))
    return q_arr.tobytes(), float(scale)


def write_vecidx(
    path: pathlib.Path,
    span_ids: Sequence[int],
    quantized_vecs: Sequence[bytes],
    scales: Sequence[float],
    *,
    dim: int = VEC_DIM,
    flags: int = FLAG_NEURAL_ONNX,
    model_fp: bytes = b"",
) -> VecidxLayout:
    count = len(span_ids)
    if len(quantized_vecs) != count or len(scales) != count:
        raise ValueError("span_ids, quantized_vecs, and scales must have equal length")
    for q in quantized_vecs:
        if len(q) != dim:
            raise ValueError(f"vector byte length {len(q)} != dim {dim}")

    layout = compute_layout(count, dim=dim, flags=flags, model_fp=model_fp)
    hdr = bytearray(PAGE_ALIGN)
    struct.pack_into("<8sIIII", hdr, 0, MAGIC, dim, count, LAYOUT_SOA, flags)
    hdr[24:56] = layout.model_fp

    vecs_blob = b"".join(quantized_vecs)
    scales_blob = struct.pack(f"<{count}f", *scales) if count else b""
    ids_blob = struct.pack(f"<{count}I", *span_ids) if count else b""

    vecs_pad = (layout.scales_off - layout.vecs_off) - len(vecs_blob)
    scales_pad = (layout.ids_off - layout.scales_off) - len(scales_blob)
    ids_pad = (layout.total_size - layout.ids_off) - len(ids_blob)

    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + f".tmp.{os.getpid()}")
    try:
        with tmp_path.open("wb") as f:
            f.write(hdr)
            f.write(vecs_blob)
            if vecs_pad:
                f.write(b"\x00" * vecs_pad)
            f.write(scales_blob)
            if scales_pad:
                f.write(b"\x00" * scales_pad)
            f.write(ids_blob)
            if ids_pad:
                f.write(b"\x00" * ids_pad)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp_path, path)
    except Exception:
        if tmp_path.exists():
            tmp_path.unlink(missing_ok=True)
        raise
    return layout


def parse_header(header_bytes: bytes) -> VecidxLayout:
    if len(header_bytes) < 56:
        raise ValueError("vecidx header truncated")
    magic, dim, count, layout_code, flags = struct.unpack_from("<8sIIII", header_bytes, 0)
    if magic != MAGIC:
        raise ValueError(f"invalid vecidx magic: {magic!r}")
    if layout_code != LAYOUT_SOA:
        raise ValueError(f"unsupported vecidx layout: {layout_code}")
    if dim == 0:
        raise ValueError("vecidx dim must be > 0")
    model_fp = bytes(header_bytes[24:56])
    return compute_layout(count, dim=dim, flags=flags, model_fp=model_fp)


def evict_file_cache(path: pathlib.Path) -> bool:
    """Advise the kernel to drop clean page-cache pages for PATH before a cold mmap scan."""
    if not hasattr(os, "posix_fadvise") or not hasattr(os, "POSIX_FADV_DONTNEED"):
        return False
    fd = os.open(str(path), os.O_RDONLY)
    try:
        st = os.fstat(fd)
        if st.st_size > 0:
            os.posix_fadvise(fd, 0, st.st_size, os.POSIX_FADV_DONTNEED)
        return True
    finally:
        os.close(fd)


class MmapVecIndex:
    """Read-only file-backed mmap scanner over a MINNEVC2 .vecidx file."""

    def __init__(self, path: pathlib.Path, *, evict_cold: bool = False):
        self.path = pathlib.Path(path)
        self._fd = os.open(str(self.path), os.O_RDONLY)
        try:
            st = os.fstat(self._fd)
            if st.st_size < PAGE_ALIGN:
                raise ValueError(f"vecidx too small: {st.st_size} bytes")
            if evict_cold and hasattr(os, "posix_fadvise") and hasattr(os, "POSIX_FADV_DONTNEED"):
                os.posix_fadvise(self._fd, 0, st.st_size, os.POSIX_FADV_DONTNEED)
            self._mm = mmap.mmap(self._fd, st.st_size, mmap.MAP_SHARED, mmap.PROT_READ)
            self.layout = parse_header(self._mm[:64])
            if st.st_size < self.layout.total_size:
                raise ValueError(
                    f"vecidx file truncated: {st.st_size} < expected {self.layout.total_size}"
                )
        except Exception:
            os.close(self._fd)
            raise

    def close(self) -> None:
        if getattr(self, "_mm", None) is not None:
            self._mm.close()
            self._mm = None  # type: ignore[assignment]
        if getattr(self, "_fd", -1) >= 0:
            os.close(self._fd)
            self._fd = -1

    def __enter__(self) -> "MmapVecIndex":
        return self

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def search_quantized(
        self,
        query_q: bytes,
        query_scale: float,
        *,
        top_k: int = 20,
        allowed_span_ids: Iterable[int] | None = None,
    ) -> list[tuple[int, float]]:
        """Score all allowed rows via int8 dot product and return top_k (span_id, score) pairs."""
        n = self.layout.count
        dim = self.layout.dim
        if n == 0 or top_k <= 0:
            return []
        if len(query_q) != dim:
            raise ValueError(f"query length {len(query_q)} != index dim {dim}")

        allowed_set = set(allowed_span_ids) if allowed_span_ids is not None else None
        if allowed_set is not None and not allowed_set:
            return []

        if np is not None:
            vecs = np.frombuffer(
                self._mm, dtype=np.int8, count=n * dim, offset=self.layout.vecs_off
            ).reshape((n, dim))
            scales = np.frombuffer(
                self._mm, dtype=np.float32, count=n, offset=self.layout.scales_off
            )
            ids = np.frombuffer(
                self._mm, dtype=np.uint32, count=n, offset=self.layout.ids_off
            )
            qv = np.frombuffer(query_q, dtype=np.int8).astype(np.float32) * np.float32(query_scale)
            # Materialize in float32 against int8 rows directly over the mmap view without copying the slab.
            dots = vecs.astype(np.float32) @ qv
            scores = dots * scales
            if allowed_set is not None:
                mask = np.isin(ids, np.fromiter(allowed_set, dtype=np.uint32, count=len(allowed_set)))
                scores = np.where(mask, scores, -1e9)
            k = min(top_k, n)
            if k < n:
                idx = np.argpartition(scores, -k)[-k:]
                idx = idx[np.argsort(scores[idx])[::-1]]
            else:
                idx = np.argsort(scores)[::-1]
            out: list[tuple[int, float]] = []
            for i in idx:
                sc = float(scores[i])
                if allowed_set is not None and sc <= -1e8:
                    continue
                out.append((int(ids[i]), sc))
            return out

        q_arr = array.array("b")
        q_arr.frombytes(query_q)
        scales_arr = array.array("f")
        scales_arr.frombytes(self._mm[self.layout.scales_off : self.layout.scales_off + n * 4])
        ids_arr = array.array("I")
        ids_arr.frombytes(self._mm[self.layout.ids_off : self.layout.ids_off + n * 4])

        scored: list[tuple[float, int]] = []
        base = self.layout.vecs_off
        for i in range(n):
            sid = int(ids_arr[i])
            if allowed_set is not None and sid not in allowed_set:
                continue
            row = array.array("b")
            row.frombytes(self._mm[base + i * dim : base + (i + 1) * dim])
            dot = sum(a * b for a, b in zip(q_arr, row))
            scored.append((float(dot) * float(scales_arr[i]) * float(query_scale), sid))
        scored.sort(key=lambda x: x[0], reverse=True)
        return [(sid, sc) for sc, sid in scored[:top_k]]

    def search_float(
        self,
        query_vec: Sequence[float],
        *,
        top_k: int = 20,
        allowed_span_ids: Iterable[int] | None = None,
    ) -> list[tuple[int, float]]:
        q_bytes, q_scale = quantize_l2_int8(query_vec)
        return self.search_quantized(
            q_bytes, q_scale, top_k=top_k, allowed_span_ids=allowed_span_ids
        )
