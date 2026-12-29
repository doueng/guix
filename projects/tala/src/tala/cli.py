from __future__ import annotations

import argparse
import os
import sys
import time
from pathlib import Path

from .audio import SAMPLE_RATE, AudioStream, float_to_pcm16, write_wav
from .kokoro import DEFAULT_VOICE, KokoroEngine
from .models import MODEL_FILES, ensure_models


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="tala",
        description="Local Kokoro-82M text-to-speech on ONNX Runtime and PipeWire.",
    )
    p.add_argument(
        "--voice",
        default=os.environ.get("TALA_VOICE", DEFAULT_VOICE),
        help=f"Voice style name (default: {DEFAULT_VOICE})",
    )
    p.add_argument(
        "--speed",
        type=float,
        default=float(os.environ.get("TALA_SPEED", "1.0")),
        help="Speech speed multiplier (default: 1.0)",
    )
    p.add_argument(
        "--lang",
        default=os.environ.get("TALA_LANG", "en-us"),
        help="espeak-ng language code (default: en-us)",
    )
    p.add_argument(
        "--model",
        choices=tuple(MODEL_FILES),
        default=os.environ.get("TALA_MODEL", "fp32"),
        help="Kokoro ONNX variant (default: fp32; fastest on M1 NEON)",
    )
    p.add_argument("--out", type=Path, default=None, help="Write WAV file instead of playing audio")
    p.add_argument("--voices", action="store_true", help="List available voices and exit")
    p.add_argument("--download", action="store_true", help="Download model + voices and exit")
    p.add_argument("--no-download", action="store_true", help="Fail instead of downloading models")
    p.add_argument("--stats", action="store_true", help="Print synthesis latency/RTF to stderr")
    p.add_argument("text", nargs="*", help="Text to speak (reads stdin if omitted)")
    return p


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    args = build_parser().parse_args(argv)
    if args.speed <= 0 or args.speed > 4.0:
        raise ValueError("--speed must be in (0, 4.0]")
    return args


def _read_text(args: argparse.Namespace) -> str:
    if args.text:
        return " ".join(args.text)
    if not sys.stdin.isatty():
        return sys.stdin.read()
    return ""


def main(argv: list[str] | None = None) -> int:
    try:
        args = parse_args(argv)
    except ValueError as err:
        print(f"tala: {err}", file=sys.stderr)
        return 2

    if args.download or (args.text == ["download"] and not args.out):
        model_path, voices_path = ensure_models(args.model, allow_download=True)
        print(f"model:  {model_path}")
        print(f"voices: {voices_path}")
        return 0

    if args.voices or (args.text == ["voices"] and not args.out):
        model_path, voices_path = ensure_models(args.model, allow_download=not args.no_download)
        engine = KokoroEngine(model_path, voices_path)
        for name in engine.voice_names():
            print(name)
        return 0

    text = _read_text(args).strip()
    if not text:
        print("tala: no text provided (pass text as args or pipe via stdin)", file=sys.stderr)
        return 2

    t_load0 = time.perf_counter()
    model_path, voices_path = ensure_models(args.model, allow_download=not args.no_download)
    engine = KokoroEngine(model_path, voices_path)
    load_ms = (time.perf_counter() - t_load0) * 1000.0

    total_synth_ms = 0.0
    total_audio_s = 0.0
    first_chunk_ms: float | None = None

    if args.out is not None:
        pcm_chunks: list[bytes] = []
        for samples, synth_ms, audio_s in engine.synthesize_stream(
            text, voice=args.voice, speed=args.speed, lang=args.lang
        ):
            if first_chunk_ms is None:
                first_chunk_ms = synth_ms
            total_synth_ms += synth_ms
            total_audio_s += audio_s
            pcm_chunks.append(float_to_pcm16(samples))
        write_wav(args.out, pcm_chunks, sample_rate=SAMPLE_RATE)
    else:
        with AudioStream(sample_rate=SAMPLE_RATE) as stream:
            for samples, synth_ms, audio_s in engine.synthesize_stream(
                text, voice=args.voice, speed=args.speed, lang=args.lang
            ):
                if first_chunk_ms is None:
                    first_chunk_ms = synth_ms
                total_synth_ms += synth_ms
                total_audio_s += audio_s
                stream.write(float_to_pcm16(samples))

    if args.stats:
        rtf = (total_synth_ms / 1000.0) / total_audio_s if total_audio_s > 0 else 0.0
        print(
            f"tala: load={load_ms:.0f}ms first={first_chunk_ms or 0:.0f}ms "
            f"synth={total_synth_ms:.0f}ms audio={total_audio_s:.2f}s rtf={rtf:.2f}x",
            file=sys.stderr,
        )
    return 0
