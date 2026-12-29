from __future__ import annotations

import os
import re
import shutil
import subprocess

MAX_PHONEMES = 510

VOCAB: dict[str, int] = {
    ";": 1,
    ":": 2,
    ",": 3,
    ".": 4,
    "!": 5,
    "?": 6,
    "—": 9,
    "…": 10,
    '"': 11,
    "(": 12,
    ")": 13,
    "“": 14,
    "”": 15,
    " ": 16,
    "\u0303": 17,
    "ʣ": 18,
    "ʥ": 19,
    "ʦ": 20,
    "ʨ": 21,
    "ᵝ": 22,
    "ꭧ": 23,
    "A": 24,
    "I": 25,
    "O": 31,
    "Q": 33,
    "S": 35,
    "T": 36,
    "W": 39,
    "Y": 41,
    "ᵊ": 42,
    "a": 43,
    "b": 44,
    "c": 45,
    "d": 46,
    "e": 47,
    "f": 48,
    "h": 50,
    "i": 51,
    "j": 52,
    "k": 53,
    "l": 54,
    "m": 55,
    "n": 56,
    "o": 57,
    "p": 58,
    "q": 59,
    "r": 60,
    "s": 61,
    "t": 62,
    "u": 63,
    "v": 64,
    "w": 65,
    "x": 66,
    "y": 67,
    "z": 68,
    "ɑ": 69,
    "ɐ": 70,
    "ɒ": 71,
    "æ": 72,
    "β": 75,
    "ɔ": 76,
    "ɕ": 77,
    "ç": 78,
    "ɖ": 80,
    "ð": 81,
    "ʤ": 82,
    "ə": 83,
    "ɚ": 85,
    "ɛ": 86,
    "ɜ": 87,
    "ɟ": 90,
    "ɡ": 92,
    "ɥ": 99,
    "ɨ": 101,
    "ɪ": 102,
    "ʝ": 103,
    "ɯ": 110,
    "ɰ": 111,
    "ŋ": 112,
    "ɳ": 113,
    "ɲ": 114,
    "ɴ": 115,
    "ø": 116,
    "ɸ": 118,
    "θ": 119,
    "œ": 120,
    "ɹ": 123,
    "ɾ": 125,
    "ɻ": 126,
    "ʁ": 128,
    "ɽ": 129,
    "ʂ": 130,
    "ʃ": 131,
    "ʈ": 132,
    "ʧ": 133,
    "ʊ": 135,
    "ʋ": 136,
    "ʌ": 138,
    "ɣ": 139,
    "ɤ": 140,
    "χ": 142,
    "ʎ": 143,
    "ʒ": 147,
    "ʔ": 148,
    "ˈ": 156,
    "ˌ": 157,
    "ː": 158,
    "ʰ": 162,
    "ʲ": 164,
    "↓": 169,
    "→": 171,
    "↗": 172,
    "↘": 173,
    "ᵻ": 177,
}

_AFFRICATES: tuple[tuple[str, str], ...] = (
    ("t\u0361ʃ", "ʧ"),
    ("d\u0361ʒ", "ʤ"),
    ("t\u0361s", "ʦ"),
    ("d\u0361z", "ʣ"),
    ("t\u0361ɕ", "ʨ"),
    ("d\u0361ʑ", "ʥ"),
    ("tʃ", "ʧ"),
    ("dʒ", "ʤ"),
)

_SENTENCE_SPLIT = re.compile(r"(?<=[.!?…])\s+|\n+")
_PUNCT_SPLIT = re.compile(r'([.;:!?,"()—…“”]+)')
_WHITESPACE = re.compile(r"\s+")


def split_sentences(text: str) -> list[str]:
    """Split TEXT into speakable sentence chunks for low-latency streaming."""
    cleaned = text.strip()
    if not cleaned:
        return []
    return [part.strip() for part in _SENTENCE_SPLIT.split(cleaned) if part.strip()]


def normalize_ipa(raw: str, vocab: dict[str, int] = VOCAB) -> str:
    """Normalize espeak-ng IPA output to Kokoro's phoneme alphabet."""
    text = raw.replace("\ufeff", "")
    for src, dst in _AFFRICATES:
        text = text.replace(src, dst)
    text = text.replace("\u0361", "").replace("\u035c", "")
    text = _WHITESPACE.sub(" ", text)
    filtered = "".join(ch for ch in text if ch in vocab)
    return _WHITESPACE.sub(" ", filtered).strip()


def chunk_phonemes(phonemes: str, limit: int = MAX_PHONEMES) -> list[str]:
    """Split PHONEMES into non-empty chunks each at most LIMIT characters."""
    if limit < 1:
        raise ValueError("limit must be positive")
    remaining = phonemes.strip()
    if not remaining:
        return []
    chunks: list[str] = []
    while remaining:
        if len(remaining) <= limit:
            chunks.append(remaining)
            break
        window = remaining[:limit]
        cut = -1
        for sep in (". ", "! ", "? ", "; ", ": ", ", ", "—", "…", " "):
            pos = window.rfind(sep)
            if pos > 0:
                cut = pos + len(sep)
                break
        if cut <= 0:
            cut = limit
        piece = remaining[:cut].strip()
        if piece:
            chunks.append(piece)
        remaining = remaining[cut:].strip()
    return chunks


def encode(phonemes: str, vocab: dict[str, int] = VOCAB, limit: int = MAX_PHONEMES) -> list[int]:
    """Map PHONEMES to Kokoro token IDs (dropping unknown symbols)."""
    ids = [vocab[ch] for ch in phonemes if ch in vocab]
    if len(ids) > limit:
        raise ValueError(f"phoneme sequence too long: {len(ids)} > {limit}")
    return ids


def espeak_phonemize(
    text: str,
    lang: str = "en-us",
    vocab: dict[str, int] = VOCAB,
    espeak_bin: str | None = None,
) -> str:
    """Convert TEXT to Kokoro IPA phonemes via espeak-ng, preserving punctuation."""
    stripped = text.strip()
    if not stripped:
        return ""
    binary = espeak_bin or os.environ.get("TALA_ESPEAK_BIN") or shutil.which("espeak-ng")
    if not binary:
        raise FileNotFoundError("espeak-ng not found on PATH")

    parts = _PUNCT_SPLIT.split(stripped)
    word_indices: list[int] = []
    word_spans: list[str] = []
    for idx, part in enumerate(parts):
        if idx % 2 == 0 and part.strip():
            word_indices.append(idx)
            word_spans.append(_WHITESPACE.sub(" ", part.strip()))

    if not word_spans:
        return normalize_ipa(stripped, vocab)

    proc = subprocess.run(
        [binary, "-q", "--ipa", "-v", lang, "--stdin"],
        input="\n".join(word_spans) + "\n",
        capture_output=True,
        text=True,
        check=True,
    )
    ipa_lines = [line.strip() for line in proc.stdout.splitlines()]
    if len(ipa_lines) != len(word_spans):
        ipa_lines = [
            subprocess.run(
                [binary, "-q", "--ipa", "-v", lang, span],
                capture_output=True,
                text=True,
                check=True,
            ).stdout.strip()
            for span in word_spans
        ]

    out = list(parts)
    for idx, ipa in zip(word_indices, ipa_lines, strict=True):
        orig = parts[idx]
        lead = " " if orig[:1].isspace() else ""
        trail = " " if orig[-1:].isspace() else ""
        out[idx] = f"{lead}{ipa}{trail}"
    rejoined = "".join(out)
    return normalize_ipa(rejoined, vocab)
