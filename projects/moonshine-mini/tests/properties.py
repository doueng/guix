"""Properties of the runtime, on real ONNX Runtime sessions, processes and sockets.

python3 tests/properties.py [NAME...]   (see props.py for seeds and the soak)
"""

import concurrent.futures
import contextlib
import functools
import http.server
import io
import json
import os
import shutil
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import wave
from pathlib import Path

import graphs
import numpy as np
from hypothesis import given
from hypothesis import strategies as st
from props import main, prop, reached

from moonshine_mini import bench, dictation, model, models, score, wav

CLI = [sys.executable, "-m", "moonshine_mini"]
TMP = Path(tempfile.mkdtemp(prefix="moonshine-mini-test."))


def wav_bytes(samples):
    out = io.BytesIO()
    with wave.open(out, "wb") as w:
        w.setparams((1, 2, wav.RATE, 0, "NONE", None))
        w.writeframes(np.asarray(samples, "<i2").tobytes())
    return out.getvalue()


# --- WAV ---------------------------------------------------------------------

chunk = st.tuples(st.sampled_from([b"LIST", b"fact", b"JUNK", b"bext"]), st.binary(max_size=9))


@st.composite
def wav_files(draw):
    """(bytes, samples or None when it must be refused), as real recorders write them."""
    samples = draw(st.lists(st.integers(-32768, 32767), max_size=40))
    raw = struct.pack(f"<{len(samples)}h", *samples)
    fields = [1, 1, wav.RATE, 32000, 2, 16]
    tail = b""
    if draw(st.booleans()):
        reached("extensible")
        fields[0], tail = 0xFFFE, struct.pack("<HHI", 22, 16, 4) + bytes(16)
    # Which field, if any, makes this a file the model cannot take.
    wrong = [(0, 3), (1, 2), (2, 44100), (2, 8000), (5, 24)]
    broken = draw(st.sampled_from([None, None, None, *wrong]))
    if broken:
        reached("wrong format")
        fields[broken[0]] = broken[1]
    size = len(raw)
    ending = draw(st.sampled_from(["whole", "whole", "size 0", "size -1", "cut"]))
    if ending == "size 0":
        size = 0
    elif ending == "size -1":
        size = 0xFFFFFFFF
    elif ending == "cut" and raw:
        raw = raw[: draw(st.integers(0, len(raw) - 1))]
        samples = samples[: len(raw) // 2]
        reached("cut mid-write")

    def pack(kind, body, size=None):
        pad = b"\0" * (len(body) % 2)
        return kind + struct.pack("<I", len(body) if size is None else size) + body + pad

    parts = [pack(*c) for c in draw(st.lists(chunk, max_size=3))]
    parts.append(pack(b"fmt ", struct.pack("<HHIIHH", *fields) + tail))
    parts += [pack(*c) for c in draw(st.lists(chunk, max_size=3))]
    parts.append(b"data" + struct.pack("<I", size) + raw)
    if ending == "whole":
        parts += [pack(*c) for c in draw(st.lists(chunk, max_size=2))]
    body = b"WAVE" + b"".join(parts)
    # A header that was never finished counts none of the samples, or nothing at all.
    riff = draw(st.sampled_from([0, len(body) - len(raw)])) if ending == "size 0" else len(body)
    if ending == "size 0" and raw:
        reached("unfinished header")
    return b"RIFF" + struct.pack("<I", riff) + body, None if broken else samples


@prop(300, ["extensible", "wrong format", "cut mid-write", "unfinished header"])
@given(wav_files())
def every_recorders_wav_is_read_exactly_or_refused(file):
    data, samples = file
    try:
        got = wav.decode(data)
    except wav.BadWav:
        assert samples is None
        return
    assert samples is not None, "took a format the model cannot hear"
    assert (got * 32768).astype(int).tolist() == samples


@prop(300, ["refused", "read"])
@given(
    st.lists(st.integers(-9, 9), max_size=6),
    st.lists(st.tuples(st.integers(0, 60), st.integers(0, 255)), max_size=3),
    st.sampled_from([None, None, 0, 7, 11, 12, 19, 20, 35, 36, 43, 44, 45, 46]),
)
def damaged_wav_gives_samples_or_badwav(samples, pokes, cut):
    data = bytearray(wav_bytes(samples))
    for at, byte in pokes:
        if at < len(data):
            data[at] = byte
    try:
        wav.decode(bytes(data[:cut]))
        reached("read")
    except wav.BadWav:
        reached("refused")


# --- Scoring -----------------------------------------------------------------

word_lists = st.lists(st.sampled_from(["a", "b", "c", "don't"]), max_size=7)


@functools.cache
def distance(a, b):
    """Edit distance as it is defined, without the table."""
    if not a or not b:
        return len(a) + len(b)
    if a[0] == b[0]:
        return distance(a[1:], b[1:])
    return 1 + min(distance(a[1:], b), distance(a, b[1:]), distance(a[1:], b[1:]))


@prop(300, ["different lengths", "over 100%", "no reference"])
@given(
    st.lists(st.tuples(word_lists, word_lists), max_size=4), st.sampled_from([" ", ", ", " -- "])
)
def wer_is_the_edit_distance_over_the_reference(pairs, separator):
    errors = sum(distance(tuple(r), tuple(h)) for r, h in pairs)
    total = sum(len(r) for r, _ in pairs)
    # Case and punctuation are the engine's style, not errors.
    texts = [(" ".join(r), separator.join(h).upper() + ".") for r, h in pairs]
    got = score.wer(texts)
    if any(len(r) != len(h) for r, h in pairs):
        reached("different lengths")
    if not total:
        reached("no reference")
        assert got is None
        return
    if errors > total:
        reached("over 100%")
    assert abs(got - 100 * errors / total) < 1e-9


@prop(200, ["one value", "many"])
@given(st.lists(st.integers(0, 9), min_size=1, max_size=45), st.sampled_from([50, 95, 1, 100]))
def a_percentile_is_the_least_value_covering_that_share(values, p):
    reached("one value" if len(values) == 1 else "many")
    got = score.percentile(values, p)
    covers = [v for v in values if sum(x <= v for x in values) * 100 >= p * len(values)]
    assert got == min(covers)


# --- Tokenizer and segments --------------------------------------------------

sizes = st.sampled_from([0, 1, 2, 126, 127, 128, 129, 255, 256, 300])


@prop(200, ["two-byte length", "cut inside a token"])
@given(st.lists(sizes, max_size=6), st.integers(0, 2000))
def a_tokenizer_is_read_whole_or_refused(lengths, cut):
    tokens = [bytes([65 + i]) * n for i, n in enumerate(lengths)]
    data = graphs.tokenizer_bytes(tokens)
    if any(n > 127 for n in lengths):
        reached("two-byte length")
    assert model.read_tokenizer(data) == tokens
    if cut >= len(data):
        return
    try:
        got = model.read_tokenizer(data[:cut])
        assert got == tokens[: len(got)]
        assert len(graphs.tokenizer_bytes(got)) == cut
    except model.BadModel:
        reached("cut inside a token")


@prop(100, ["split", "exactly the limit", "quiet spot"])
@given(
    st.sampled_from([640, 6400, 12800]),
    st.sampled_from([0, 1, 1, 1, 2, 5]),
    st.sampled_from([-320, -1, 0, 0, 1, 319, 320]),
    st.integers(0, 2**32 - 1),
)
def long_audio_is_split_without_losing_a_sample(longest, times, extra, seed):
    count = max(0, longest * times + extra)
    audio = np.random.default_rng(seed).uniform(0.5, 1, count).astype(np.float32)
    if count == longest:
        reached("exactly the limit")
    quiet = longest // 2 + 320 * (seed % (longest // 2 // 320))
    if count > longest:
        audio[quiet : quiet + 320] = 0
    parts = list(model.segments(audio, longest))
    assert np.array_equal(np.concatenate(parts), audio)
    assert all(len(p) <= longest for p in parts)
    if count > longest:
        reached("split")
        assert all(len(p) for p in parts)
        if quiet > longest // 2:
            reached("quiet spot")
        assert len(parts[0]) == quiet, "cut through speech instead of the pause"


# --- Decoding on ONNX Runtime --------------------------------------------------

BUILT = {
    "streaming": graphs.streaming(TMP / "share/moonshine-mini/streaming"),
    "merged": graphs.merged(TMP / "share/moonshine-mini/merged", masks=False),
    "merged with masks": graphs.merged(TMP / "share/moonshine-mini/masked", masks=True),
}
LOADED = {name: model.Model(path) for name, path in BUILT.items()}


def speech(heard, length):
    """s16 samples whose value at each hop is `heard`, with sound in between."""
    audio = np.full(length, 1000, np.int16)
    at = np.arange(0, length, graphs.HOP)
    audio[at] = np.resize(heard, len(at))
    return audio


def spoken(ids):
    text = b"".join(graphs.TOKENS[i] for i in ids if graphs.TOKENS[i][:1] != b"<")
    return text.decode("utf-8", "replace").replace("\u2581", " ").strip()


lengths = st.sampled_from([640, 1279, 1280, 1281, 2560, 16000, 16001, 48000, 100000])


@prop(150, ["ended by itself", "hit the cap", "streaming", "merged", "merged with masks"])
@given(
    st.sampled_from(sorted(BUILT)),
    st.lists(st.integers(-32768, 32767), min_size=1, max_size=12),
    lengths,
)
def greedy_decoding_follows_the_models_recurrence(kind, heard, length):
    audio = speech(heard, length)
    # 6.5 tokens a second, rounded up.
    limit = -(-length * 13 // 32000)
    ids = graphs.expected(audio.tolist(), limit)
    reached(kind)
    reached("hit the cap" if len(ids) == limit else "ended by itself")
    got = LOADED[kind].transcribe(audio.astype(np.float32) / 32768)
    assert got.text == spoken(ids)


@prop(60, ["above the floor", "below the floor", "empty"])
@given(
    st.integers(0, 60), st.sampled_from([0, 1, 300, 1280, 20000]), st.sampled_from(sorted(BUILT))
)
def silence_gives_no_text(level, length, kind):
    # -60 dBFS is an RMS of 32.8 in s16 steps; these graphs give text for any sound.
    audio = np.full(length, level, np.float32) / 32768
    got = LOADED[kind].transcribe(audio)
    if not length:
        reached("empty")
    reached("above the floor" if length and level > 33 else "below the floor")
    if length == 0 or level < 32:
        assert (got.text, got.encode_ms) == ("", 0), "ran the model on silence"
    elif level > 33 and length >= 320:
        assert got.encode_ms > 0, "threw sound away"


# --- Download ------------------------------------------------------------------


SERVED = {}


class Files(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = SERVED.get(self.path)
        self.send_response(200 if body is not None else 404)
        self.end_headers()
        self.wfile.write(body or b"")

    def log_message(self, *_):
        pass


SERVER = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Files)
threading.Thread(target=SERVER.serve_forever, daemon=True).start()
contents = st.dictionaries(
    st.sampled_from(["a.ort", "b.ort", "c.bin"]), st.binary(max_size=30), min_size=1
)


@prop(80, ["damaged", "missing", "replaced", "kept the old"])
@given(
    contents,
    contents,
    st.sampled_from(["none", "missing", "flip", "missing", "cut", "longer"]),
    st.data(),
)
def a_download_installs_the_pinned_files_or_changes_nothing(old, new, damage, data):
    shutil.rmtree(models.root() / "m", ignore_errors=True)
    url = f"http://127.0.0.1:{SERVER.server_port}/"

    def install(files):
        pinned = {
            n: (len(b), models.hashlib.sha256(b).hexdigest()) for n, b in sorted(files.items())
        }
        return models.download("m", published={"m": models.Published(url, pinned)}, log=lambda _: 0)

    def installed():
        found = {p.name: p.read_bytes() for p in (models.root() / "m").iterdir()}
        manifest = json.loads(found.pop("manifest.json"))
        assert {n: len(b) for n, b in found.items()} == {
            n: f["bytes"] for n, f in manifest["files"].items()
        }
        return found

    def serve(files):
        SERVED.clear()
        SERVED.update({f"/{n}": b for n, b in files.items()})

    serve(old)
    install(old)
    assert installed() == old
    serve(new)
    victim = "/" + data.draw(st.sampled_from(sorted(new)))
    body = SERVED[victim]
    if damage == "missing":
        del SERVED[victim]
        reached("missing")
    elif damage == "longer":
        SERVED[victim] = body + b"!"
    elif damage == "cut" and body:
        SERVED[victim] = body[:-1]
    elif damage == "flip" and body:
        SERVED[victim] = bytes([body[0] ^ 1]) + body[1:]
    else:
        install(new)
        reached("replaced")
        assert installed() == new
        return
    reached("damaged")
    try:
        install(new)
    except (models.ModelError, OSError):
        reached("kept the old")
        assert installed() == old
        assert [p.name for p in models.root().iterdir() if p.name.startswith(".m.")] == []
        return
    raise AssertionError("installed files that are not the pinned ones")


# --- The command line, as processes ----------------------------------------------


def cli(*args, **env):
    done = subprocess.run(
        [*CLI, *map(str, args)], capture_output=True, text=True, env={**os.environ, **env}
    )
    return done.returncode, done.stdout, done.stderr


def exit_codes():
    """What scripts such as spejare branch on."""
    good, silent, stereo = (TMP / n for n in ("good.wav", "silent.wav", "stereo.wav"))
    # Hears 7, then 7 + 4 * BOS = 11, and so on: any text will do here.
    good.write_bytes(wav_bytes(speech([7], 16000)))
    silent.write_bytes(wav_bytes([0] * 16000))
    data = bytearray(wav_bytes([1, 2]))
    data[22] = 2
    stereo.write_bytes(data)
    text = spoken(graphs.expected(speech([7], 16000).tolist(), 7)) + "\n"
    table = [
        ([], 2, ""),
        (["transcribe"], 2, ""),
        (["download", "huge"], 2, ""),
        (["download", "tiny", "--quant", "int4"], 2, ""),
        (["dictation", "pause"], 2, ""),
        (["download", "small", "--quant", "fp32"], 1, ""),
        (["transcribe", "--model", "absent", good], 1, ""),
        (["transcribe", "--model-dir", TMP, good], 1, ""),
        (["transcribe", "--model", "streaming", TMP / "absent.wav"], 1, ""),
        (["transcribe", "--model", "streaming", good], 0, text),
        (["transcribe", "--model-dir", BUILT["merged"], good, silent], 0, text + "\n"),
        # One bad file does not lose the others.
        (["transcribe", "--model", "streaming", stereo, good], 1, text),
        (["bench", TMP / "absent", "--models", "streaming"], 1, ""),
        (["dictation", "start", "--model", "absent"], 1, ""),
        (["dictation", "stop"], 0, ""),
        (["dictation", "stop", "--print"], 4, ""),
    ]
    for args, status, out in table:
        got = cli(*args)
        assert got[:2] == (status, out), (args, got)
        assert "Traceback" not in got[2], (args, got)
        assert not (status and status != 4) or got[2], (args, "failed without a reason")
    print(f"ok exit_codes ({len(table)} rows)", flush=True)


wrong_words = st.integers(0, 3)


@prop(4)
@given(st.lists(wrong_words, min_size=1, max_size=3), st.lists(wrong_words, max_size=3))
def bench_scores_the_held_out_clips(held_out, trained_on):
    """Each reference is what the model says plus some more words, so the WER is known."""
    directory = Path(tempfile.mkdtemp(dir=TMP))
    (directory / "wav").mkdir()
    said = spoken(graphs.expected(speech([7], 16000).tolist(), 7))
    rows = []
    for i, wrong in enumerate([*trained_on, *held_out]):
        (directory / f"wav/{i}.wav").write_bytes(wav_bytes(speech([7], 16000)))
        split = "train" if i < len(trained_on) else "test"
        text = said + " extra" * wrong
        rows.append({"audio_filepath": f"wav/{i}.wav", "text": text, "split": split})

    def score_of(wrong):
        return 100 * sum(wrong) / sum(len(score.words(said)) + w for w in wrong)

    def write_manifest(kept):
        lines = [json.dumps({k: r[k] for k in kept}) for r in rows]
        (directory / "manifest.jsonl").write_text("\n".join(lines) + "\n")

    every = [*trained_on, *held_out]
    [row] = bench.run(directory, ["streaming"])
    assert (row.clips, row.wer) == (len(every), None)
    write_manifest(["audio_filepath", "text"])
    [row] = bench.run(directory, ["streaming"])
    assert (row.clips, round(row.wer, 9)) == (len(every), round(score_of(every), 9))
    write_manifest(["audio_filepath", "text", "split"])
    [row] = bench.run(directory, ["streaming"])
    assert (row.clips, round(row.wer, 9)) == (len(held_out), round(score_of(held_out), 9))
    [row] = bench.run(directory, ["streaming"], everything=True)
    assert (row.clips, round(row.wer, 9)) == (len(every), round(score_of(every), 9))
    assert row.disk == sum(p.stat().st_size for p in BUILT["streaming"].iterdir())
    assert row.p50 <= row.p95
    assert row.rss_kib > 10_000


def wait_for(condition):
    deadline = time.monotonic() + 60
    while not condition():
        assert time.monotonic() < deadline, "nothing happened for a minute"
        os.sched_yield()


class Dictation:
    """One user's sessions, with a file for the microphone and one for the keyboard."""

    def __init__(self):
        self.dir = Path(tempfile.mkdtemp(dir=TMP))
        self.typed, self.heard = self.dir / "typed", self.dir / "heard"
        self.recordings = self.dir / "recordings"
        self.typed.touch()
        self.recordings.touch()
        os.mkfifo(self.heard)
        here = Path(__file__).parent
        self.env = {
            "MOONSHINE_MINI_SOCKET": str(self.dir / "socket"),
            "MOONSHINE_MINI_RECORDER": str(here / "fake-recorder"),
            "MOONSHINE_MINI_TYPER": str(here / "fake-typer"),
            "XDG_STATE_HOME": str(self.dir / "state"),
            "FAKE_DIR": str(self.dir),
        }

    def run(self, *args):
        # The session outlives `start`, so it must not hold the caller's pipes.
        return cli("dictation", *args, "--model", "streaming", **self.env)[:2]

    def say(self, audio):
        (self.dir / "pcm").write_bytes(np.asarray(audio, "<i2").tobytes())

    def wait_until_heard(self):
        """Blocks until the recorder has handed over all its audio."""
        self.heard.read_bytes()

    def unplug(self):
        """Ends the recorder; returns once a new session may start, with the old one still busy."""
        os.kill(int(self.recordings.read_text().split()[-1]), signal.SIGTERM)
        wait_for(lambda: not (self.dir / "socket").exists())


@prop(60, ["checked first", "heard in the tail"])
@given(
    st.lists(st.binary(min_size=1, max_size=70000), max_size=3),
    st.lists(st.binary(min_size=1, max_size=9000), max_size=3),
    st.integers(0, 3),
    st.sampled_from([b"s", b"p"]),
)
def a_stop_frees_the_key_before_the_tail_is_recorded(before, after, checks, command):
    """A press right after a release finds no session, and the tail is still in the audio."""
    path = tempfile.mktemp(dir=TMP)
    listener = socket.socket(socket.AF_UNIX)
    listener.bind(path)
    listener.listen(8)
    source, microphone = os.pipe()
    # A tail that outlives the test: the recording ends when the microphone closes.
    with concurrent.futures.ThreadPoolExecutor() as pool:
        recording = pool.submit(dictation.record, listener, path, source, tail=3600)
        for _ in range(checks):
            reached("checked first")
            with socket.socket(socket.AF_UNIX) as check:
                check.connect(path)
        try:
            with socket.socket(socket.AF_UNIX) as client, open(microphone, "wb", 0) as sound:
                for block in before:
                    sound.write(block)
                client.connect(path)
                client.sendall(command)
                wait_for(lambda: not Path(path).exists())
                assert not recording.done()
                for block in after:
                    reached("heard in the tail")
                    sound.write(block)
        finally:
            audio, answered, got = recording.result()
            answered and answered.close()
            os.close(source)
    assert (audio, got) == (b"".join([*before, *after]), command)


@st.composite
def key_presses(draw):
    """(command, what the microphone hears) pairs: whole dictations in any order, with strays."""
    sound = st.sampled_from(["speech", "silence"])
    blocks = [
        [("start", "speech"), ("stop", None)],
        [("start", "speech"), ("start", "silence"), ("print", None)],
        [("start", "silence"), (draw(st.sampled_from(["stop", "print"])), None)],
        [("start", "speech"), ("unplug", None), ("start", "speech"), ("print", None)],
        [("toggle", draw(sound)), (draw(st.sampled_from(["toggle", "stop", "print"])), None)],
        [(draw(st.sampled_from(["stop", "print"])), None)],
    ]
    presses = [press for block in draw(st.permutations(blocks)) for press in block]
    stray = st.tuples(st.sampled_from(["start", "stop", "print", "toggle", "unplug"]), sound)
    for at, press in draw(st.lists(st.tuples(st.integers(0, len(presses)), stray), max_size=3)):
        presses.insert(at, press)
    # Ends idle, so that no session outlives its case.
    return [*presses, ("print", None)]


@prop(6, ["typed", "printed", "silence", "second start", "stop while idle", "after an ending"])
@given(key_presses())
def dictation_keeps_ekos_contract(presses):
    """start and toggle record once however often they come; stop types, --print prints.

    A session whose recorder ends by itself types what it heard, and leaves the next one alone.
    """
    sounds = {"speech": speech([7], 16000), "silence": np.zeros(16000, np.int16)}
    text = spoken(graphs.expected(sounds["speech"].tolist(), 7))
    user = Dictation()
    recording, recordings, typed, ending = None, 0, [], False
    for command, sound in presses:
        if command == "unplug":
            if recording:
                user.unplug()
                ending = recording == "speech"
                recording = None
            continue
        starts = command == "start" or (command == "toggle" and not recording)
        if starts and not recording:
            user.say(sounds[sound])
        args = ["stop", "--print"] if command == "print" else [command]
        status, out = user.run(*args)
        if starts:
            assert (status, out) == (0, "")
            if recording:
                reached("second start")
            else:
                user.wait_until_heard()
                recording = sound
                recordings += 1
                if ending:
                    reached("after an ending")
        elif not recording:
            reached("stop while idle")
            assert (status, out) == ((4, "") if command == "print" else (0, ""))
        elif recording == "silence":
            reached("silence")
            assert (status, out) == (4, "")
            recording = None
        elif command == "print":
            reached("printed")
            assert (status, out) == (0, text + "\n")
            recording = None
        else:
            reached("typed")
            assert (status, out) == (0, "")
            typed.append(text)
            recording = None
        if ending:
            typed.append(text)
            wait_for(lambda: len(user.typed.read_text().splitlines()) >= len(typed))
            ending = False
        assert user.typed.read_text().splitlines() == typed
        if recordings and not recording:
            heard = user.recordings.read_text().split()
            assert len(heard) == recordings, "a second session was listening"


def end_sessions():
    """A failed case leaves its sessions recording; each ends with its recorder."""
    for pid in " ".join(p.read_text() for p in TMP.glob("*/recordings")).split():
        with contextlib.suppress(OSError):
            if str(TMP).encode() in Path(f"/proc/{pid}/environ").read_bytes():
                os.kill(int(pid), signal.SIGTERM)


if __name__ == "__main__":
    os.environ["XDG_DATA_HOME"] = str(TMP / "share")
    os.environ["MOONSHINE_MINI_SOCKET"] = str(TMP / "no-session")
    with contextlib.ExitStack() as stack:
        stack.callback(shutil.rmtree, TMP, ignore_errors=True)
        stack.callback(end_sessions)
        if len(sys.argv) == 1:
            exit_codes()
        main(sys.argv[1:])
