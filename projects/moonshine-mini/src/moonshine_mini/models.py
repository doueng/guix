"""Where models live, and how the published ones get there.

~/.local/share/moonshine-mini/NAME holds one model: `tiny`, `base` and `small`
are the int8 files, `NAME-fp32` the float ones, and any other name is a model you
put there yourself, such as a fine-tuned `tiny-voice`.
"""

import hashlib
import json
import os
import shutil
import tempfile
import urllib.request
from pathlib import Path
from typing import NamedTuple


class Published(NamedTuple):
    url: str
    files: dict  # name -> (bytes, sha256)


# Moonshine's own files. The int8 streaming ones are the November 2026 export:
# the older `quantized/` directory loses 3 points of WER on tiny. Each size was
# checked against the metadata in Moonshine's repository.
PUBLISHED = {
    "tiny": Published(
        "https://download.moonshine.ai/model/tiny-streaming-en/quantized_26_11_02/",
        {
            "adapter.ort": (
                1319616,
                "c5f9f7cc98c27a965d8e200816f7e5c07b892712bb30cf07444bbde4ffd38199",
            ),
            "cross_kv.ort": (
                1287504,
                "5f68900da4ea20f40fbe67bbec36399f0d47faedbd7198b29abd9dc5f472ef9f",
            ),
            "decoder_kv.ort": (
                32748720,
                "6564f2c9a19de44195a53e336e07d05108f14babab57105d623bb68b79572d75",
            ),
            "encoder.ort": (
                7675392,
                "617e403b2aae48f2474e0b148bf835deb9510bc8692efeabfe27203959a3256e",
            ),
            "frontend.model.ort": (
                23392,
                "5662679f0e5758646d8eade3bc4b5d9ebda875feb6e696c0cc5f1a08fea2219e",
            ),
            "frontend.weights.ort": (
                2093416,
                "55c91d7efab9f7506d7d753131cba72145ff016be3447319fe414a31e13f25b4",
            ),
            "streaming_config.json": (
                509,
                "74fe5ddebd63b17caf59e8a3b18c17547ff7bce1642050edbb1c3962674f8950",
            ),
            "tokenizer.bin": (
                249974,
                "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d",
            ),
        },
    ),
    "tiny-fp32": Published(
        "https://download.moonshine.ai/model/tiny-streaming-en/float/",
        {
            "adapter.onnx": (
                5253228,
                "371250ed6f1458856b743594b3c37042cf0abc8fc1e5dd8b9f0fd17fc394df16",
            ),
            "cross_kv.onnx": (
                4970611,
                "a26db62cc852433b250722e283ac85994af52b6abb616c7f498d91d2e4e09f62",
            ),
            "decoder_kv.onnx": (
                86767611,
                "0727f5a5b7b186a45d6f9c3d3247e6d0994ecf2d1a9c37d16fa14bd0fc1d4cc5",
            ),
            "encoder.onnx": (
                29936542,
                "6b7cba75232313360e5fde1866ed6c3853397c2a93b51891094757e4cba3cce4",
            ),
            "frontend.onnx": (
                8310736,
                "578b807bdc90099bcc8e5d985f97537a2e3117dad93b2ac8d35976a665e4cbad",
            ),
            "streaming_config.json": (
                509,
                "74fe5ddebd63b17caf59e8a3b18c17547ff7bce1642050edbb1c3962674f8950",
            ),
            "tokenizer.bin": (
                249974,
                "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d",
            ),
        },
    ),
    "small": Published(
        "https://download.moonshine.ai/model/small-streaming-en/quantized_26_11_02/",
        {
            "adapter.ort": (
                2870320,
                "100d4806a3ba19b739fa9ae5c952e4d5267983090eea4a085e08d3e0bfd6875b",
            ),
            "cross_kv.ort": (
                5356496,
                "aa0ed033b7065ef744c36dce00228c708b43f2f2410e8ec782a960105c8595f7",
            ),
            "decoder_kv.ort": (
                82043616,
                "e4fae3869851b861177b5e1619c77ec9262365b2747ec322298d11753e88b38d",
            ),
            "encoder.ort": (
                44148536,
                "f61486dc7b017cee99196366dcc977a173f45f2f387b0b7977695d0f0565d234",
            ),
            "frontend.model.ort": (
                26992,
                "4a8d5ef7e99a5e3011dbf09ffac4176056587f2aec20f885d606b9f55fbed408",
            ),
            "frontend.weights.ort": (
                7769416,
                "5379f3dfebe849c6cbacf84f0aa7441956f9572efe1720d44aa267e7dff93056",
            ),
            "streaming_config.json": (
                512,
                "26f02b6afb22d60871a5efd85c3d38e569cc0ddb6c5eb6e93d3260152ae8a47a",
            ),
            "tokenizer.bin": (
                249974,
                "6884b35fd6377d4c4d32336a0bc152f36b64d1e45b6503683cdc238250a8472d",
            ),
        },
    ),
    "base": Published(
        "https://huggingface.co/moonshine-ai/moonshine/resolve/48b4e427b587bcf67797a5be706d6ddc4a298149/onnx/merged/base/quantized/",
        {
            "decoder_model_merged.onnx": (
                42498870,
                "cc9f3cd6698a369c6008b41aa60aa3fb3322e7f03c9bdf19d8e6b7200afca4f3",
            ),
            "encoder_model.onnx": (
                20513063,
                "1dd9ab0a7f987113d30affcba5a068d11c8f90fa0223caa3e491ade431ad9751",
            ),
            "tokenizer.bin": (
                241639,
                "04670d78994d030185c3dd843c60591788fed0a56cc6750747bd326825f13ca9",
            ),
        },
    ),
    "base-fp32": Published(
        "https://huggingface.co/moonshine-ai/moonshine/resolve/48b4e427b587bcf67797a5be706d6ddc4a298149/onnx/merged/base/float/",
        {
            "decoder_model_merged.onnx": (
                166211345,
                "58778763ca8438963190244d6b26572bdca2cedec56a4b91e828f3f2d69ef3c5",
            ),
            "encoder_model.onnx": (
                80818781,
                "153e128e7abd64a74ee47f2c3f585c3171c4d46cbb368b032827934c4e01e779",
            ),
            "tokenizer.bin": (
                241639,
                "04670d78994d030185c3dd843c60591788fed0a56cc6750747bd326825f13ca9",
            ),
        },
    ),
}


class ModelError(Exception):
    """A model that is not published, not downloaded, or not intact."""


def root():
    data = os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share"
    return Path(data) / "moonshine-mini"


def directory(name):
    """The directory of an installed model, by name or by path."""
    path = Path(name) if "/" in str(name) else root() / name
    if not path.is_dir():
        hint = f"; run: moonshine-mini download {name}" if name in PUBLISHED else ""
        raise ModelError(f"no model at {path}{hint}")
    return path


def disk_bytes(path):
    return sum(f.stat().st_size for f in Path(path).iterdir() if f.is_file())


def sha256_of(path):
    with open(path, "rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def fetch(url, target, size, sha256):
    """Downloads one file and refuses it unless its size and hash are the pinned ones."""
    digest, got = hashlib.sha256(), 0
    # Moonshine's server answers 403 to urllib's own name.
    request = urllib.request.Request(url, headers={"User-Agent": "moonshine-mini"})
    with urllib.request.urlopen(request, timeout=60) as source, open(target, "wb") as out:
        while block := source.read(1 << 20):
            digest.update(block)
            got += len(block)
            out.write(block)
    if (got, digest.hexdigest()) != (size, sha256):
        raise ModelError(f"{url}: got {got} bytes, sha256 {digest.hexdigest()}; expected {sha256}")


def download(name, quant="int8", published=PUBLISHED, log=print):
    """Installs a published model whole or not at all; returns its directory."""
    key = name if quant == "int8" else f"{name}-{quant}"
    if key not in published:
        raise ModelError(f"Moonshine publishes no {quant} ONNX files for {name}")
    base, files = published[key]
    target = root() / key
    target.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=f".{key}.", dir=target.parent))
    try:
        for file, (size, sha256) in files.items():
            log(f"{key}/{file} ({size / 1e6:.1f} MB)")
            fetch(base + file, staging / file, size, sha256)
        manifest = {
            "model": name,
            "quant": quant,
            "source": base,
            "files": {f: {"bytes": n, "sha256": h} for f, (n, h) in files.items()},
        }
        (staging / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        staging.chmod(0o755)
        if target.exists():
            shutil.rmtree(target)
        staging.rename(target)
    finally:
        shutil.rmtree(staging, ignore_errors=True)
    return target
