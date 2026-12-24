"""Small but real ONNX models in both of Moonshine's published shapes.

They compute a recurrence instead of speech: the token at step n is

    (audio[n * 1280] + sum over the tokens fed so far of (4 * token + position)) mod V

`expected` states that in plain Python. A runtime that drops, reorders or
repeats a cache entry, feeds back the wrong token, stops late or reads the wrong
input decodes something else.
"""

import json

import numpy as np
import onnx
from onnx import TensorProto as T
from onnx import helper as h
from onnx import numpy_helper

HOP = 1280
VOCAB = 23
BOS, EOS = 1, 2
# Entries are multi-byte, longer than 127 bytes and control tokens as well as words.
TOKENS = [
    b"<unk>",
    b"<s>",
    b"</s>",
    "\u2581caf\u00e9".encode(),
    b"<<ST_0>>",
    b"\xe2\x96\x81\xc3",
    b"\xa9",
]
TOKENS += ["\u2581".encode() + b"y" * n for n in (124, 125, 130, 300)]
TOKENS += ["\u2581".encode() + bytes([97 + i]) for i in range(VOCAB - len(TOKENS))]


def tokenizer_bytes(tokens):
    out = b""
    for token in tokens:
        size = len(token)
        out += bytes([size]) if size < 128 else bytes([size % 128 + 128, size // 128])
        out += token
    return out


def expected(audio, limit):
    """The token ids that greedy decoding must give for s16 samples."""
    padded = list(audio) + [0] * (-len(audio) % HOP)
    source = padded[::HOP]
    fed, out = [BOS], []
    while len(out) < limit:
        history = sum(4 * token + at for at, token in enumerate(fed))
        token = (source[len(out) % len(source)] + history) % VOCAB
        if token == EOS:
            break
        out.append(token)
        fed.append(token)
    return out


def value(name, kind, shape):
    return h.make_tensor_value_info(name, kind, shape)


def const(name, array):
    return numpy_helper.from_array(np.asarray(array), name)


def save(path, nodes, inputs, outputs, constants=()):
    graph = h.make_graph(nodes, path.stem, inputs, outputs, list(constants))
    model = h.make_model(graph, opset_imports=[h.make_opsetid("", 17)], ir_version=8)
    onnx.checker.check_model(model, full_check=True)
    onnx.save(model, path)


# Samples arrive as s16 / 32768, so this gives back the integer at each hop.
PICK = [
    h.make_node("Slice", ["audio", "zero", "end", "axis1", "hop"], ["picked"]),
    h.make_node("Mul", ["picked", "scale"], ["scaled"]),
    h.make_node("Unsqueeze", ["scaled", "axis2"], ["out"]),
]
PICK_CONSTANTS = [
    const("zero", np.array([0], np.int64)),
    const("end", np.array([2**31 - 1], np.int64)),
    const("axis1", np.array([1], np.int64)),
    const("axis2", np.array([2], np.int64)),
    const("hop", np.array([HOP], np.int64)),
    const("scale", np.array(32768, np.float32)),
]

# From cross (T values), the key and value caches (L each) and the token: the
# grown caches and the logits. The key cache holds 4 * token, the value cache
# the position, taken from the cache's own length.
STEP = [
    h.make_node("Shape", ["past_k"], ["past_len"], start=3, end=4),
    h.make_node("Cast", ["past_len"], ["past_len_f"], to=T.FLOAT),
    h.make_node("Reshape", ["past_len_f", "ones5"], ["new_v"]),
    h.make_node("Cast", ["token"], ["token_f"], to=T.FLOAT),
    h.make_node("Mul", ["token_f", "four"], ["token4"]),
    h.make_node("Reshape", ["token4", "ones5"], ["new_k"]),
    h.make_node("Concat", ["past_k", "new_k"], ["next_k"], axis=3),
    h.make_node("Concat", ["past_v", "new_v"], ["next_v"], axis=3),
    h.make_node("ReduceSum", ["next_k"], ["sum_k"], keepdims=0),
    h.make_node("ReduceSum", ["next_v"], ["sum_v"], keepdims=0),
    h.make_node("Reshape", ["cross", "flat"], ["source"]),
    h.make_node("Shape", ["source"], ["source_len"]),
    h.make_node("Mod", ["past_len", "source_len"], ["at"]),
    h.make_node("Gather", ["source", "at"], ["heard"]),
    h.make_node("Sum", ["heard", "sum_k", "sum_v"], ["total"]),
    h.make_node("Cast", ["total"], ["total_i"], to=T.INT64),
    h.make_node("Mod", ["total_i", "vocab"], ["best"]),
    h.make_node("OneHot", ["best", "depth", "off_on"], ["row"]),
    h.make_node("Reshape", ["row", "logits_shape"], ["logits"]),
]
STEP_CONSTANTS = [
    const("four", np.array(4, np.float32)),
    const("flat", np.array([-1], np.int64)),
    const("vocab", np.array([VOCAB], np.int64)),
    const("depth", np.array(VOCAB, np.int64)),
    const("off_on", np.array([0, 1], np.float32)),
    const("logits_shape", np.array([1, 1, VOCAB], np.int64)),
]


def streaming(directory):
    """Moonshine v2: frontend, encoder, adapter, cross_kv, decoder_kv."""
    directory.mkdir(parents=True)
    state = {"sample_buffer": [1, 79], "sample_len": [1], "frame_count": [1]}
    kinds = {"sample_buffer": T.FLOAT, "sample_len": T.INT64, "frame_count": T.INT64}
    save(
        directory / "frontend.onnx",
        [
            h.make_node("Identity", ["audio_chunk"], ["audio"]),
            *PICK,
            h.make_node("Identity", ["out"], ["features"]),
        ],
        [value("audio_chunk", T.FLOAT, [1, "samples"])]
        + [value(name, kinds[name], shape) for name, shape in state.items()],
        [value("features", T.FLOAT, [1, "frames", 1])],
        PICK_CONSTANTS,
    )
    save(
        directory / "encoder.onnx",
        [h.make_node("Identity", ["features"], ["encoded"])],
        [value("features", T.FLOAT, [1, "frames", 1])],
        [value("encoded", T.FLOAT, [1, "frames", 1])],
    )
    save(
        directory / "adapter.onnx",
        [
            h.make_node("Cast", ["pos_offset"], ["offset"], to=T.FLOAT),
            h.make_node("Add", ["encoded", "offset"], ["memory"]),
        ],
        [value("encoded", T.FLOAT, [1, "frames", 1]), value("pos_offset", T.INT64, [1])],
        [value("memory", T.FLOAT, [1, "frames", 1])],
    )
    cross = [1, 1, 1, "frames", 1]
    save(
        directory / "cross_kv.onnx",
        [
            h.make_node("Reshape", ["memory", "shape"], ["k_cross"]),
            h.make_node("Neg", ["k_cross"], ["v_cross"]),
        ],
        [value("memory", T.FLOAT, [1, "frames", 1])],
        [value("k_cross", T.FLOAT, cross), value("v_cross", T.FLOAT, cross)],
        [const("shape", np.array([1, 1, 1, -1, 1], np.int64))],
    )
    past, grown = [1, 1, 1, "past", 1], [1, 1, 1, "grown", 1]
    save(
        directory / "decoder_kv.onnx",
        [
            h.make_node("Identity", ["k_self"], ["past_k"]),
            h.make_node("Identity", ["v_self"], ["past_v"]),
            # v_cross is -k_cross, so the sum is zero and swapping the two shows.
            h.make_node("Add", ["out_k_cross", "out_v_cross"], ["nothing"]),
            h.make_node("Add", ["out_k_cross", "nothing"], ["cross"]),
            *STEP,
            h.make_node("Identity", ["next_k"], ["out_k_self"]),
            h.make_node("Identity", ["next_v"], ["out_v_self"]),
        ],
        [
            value("token", T.INT64, [1, 1]),
            value("k_self", T.FLOAT, past),
            value("v_self", T.FLOAT, past),
            value("out_k_cross", T.FLOAT, cross),
            value("out_v_cross", T.FLOAT, cross),
        ],
        [
            value("logits", T.FLOAT, [1, 1, VOCAB]),
            value("out_k_self", T.FLOAT, grown),
            value("out_v_self", T.FLOAT, grown),
        ],
        [*STEP_CONSTANTS, const("ones5", np.array([1] * 5, np.int64))],
    )
    config = {"depth": 1, "nheads": 1, "head_dim": 1, "frontend_state_shapes": state}
    (directory / "streaming_config.json").write_text(json.dumps(config))
    (directory / "tokenizer.bin").write_bytes(tokenizer_bytes(TOKENS))
    return directory


def merged(directory, masks):
    """Moonshine v1: encoder_model and decoder_model_merged, with or without masks."""
    directory.mkdir(parents=True)
    save(
        directory / "encoder_model.onnx",
        [
            h.make_node("Identity", ["input_values"], ["audio"]),
            *PICK,
            h.make_node("Identity", ["out"], ["last_hidden_state"]),
        ],
        [value("input_values", T.FLOAT, [1, "samples"])]
        + ([value("attention_mask", T.INT64, [1, "samples"])] if masks else []),
        [value("last_hidden_state", T.FLOAT, [1, "frames", 1])],
        PICK_CONSTANTS,
    )
    free = [None, 1, None, 1]
    cross = ["present.0.encoder.key", "present.0.encoder.value"]
    first = h.make_graph(
        [
            h.make_node("Reshape", ["encoder_hidden_states", "cross_shape"], ["first_k"]),
            h.make_node("Neg", ["first_k"], ["first_v"]),
            h.make_node("Identity", ["first_k"], ["first_cross"]),
        ],
        "first",
        [],
        [value(n, T.FLOAT, None) for n in ("first_k", "first_v", "first_cross")],
    )
    # As Optimum's merged decoders do: the cached branch returns no cross entries.
    cached = h.make_graph(
        [
            h.make_node("Identity", ["no_entries"], ["cached_k"]),
            h.make_node("Identity", ["no_entries"], ["cached_v"]),
            h.make_node("Identity", ["past_key_values.0.encoder.key"], ["cached_cross"]),
        ],
        "cached",
        [],
        [value(n, T.FLOAT, None) for n in ("cached_k", "cached_v", "cached_cross")],
    )
    past = [f"past_key_values.0.{m}.{k}" for m in ("decoder", "encoder") for k in ("key", "value")]
    save(
        directory / "decoder_model_merged.onnx",
        [
            h.make_node(
                "If", ["use_cache_branch"], [*cross, "cross"], then_branch=cached, else_branch=first
            ),
            h.make_node("Identity", [past[0]], ["past_k"]),
            h.make_node("Identity", [past[1]], ["past_v"]),
            h.make_node("Identity", ["input_ids"], ["token"]),
            # This shape keeps its cache in 4 dimensions, with length third.
            h.make_node("Shape", ["past_k"], ["past_len"], start=2, end=3),
            *STEP[1:6],
            h.make_node("Concat", ["past_k", "new_k"], ["next_k"], axis=2),
            h.make_node("Concat", ["past_v", "new_v"], ["next_v"], axis=2),
            *STEP[8:],
            h.make_node("Identity", ["next_k"], ["present.0.decoder.key"]),
            h.make_node("Identity", ["next_v"], ["present.0.decoder.value"]),
        ],
        [
            value("input_ids", T.INT64, [1, 1]),
            value("encoder_hidden_states", T.FLOAT, [1, "frames", 1]),
            value("use_cache_branch", T.BOOL, [1]),
            *(value(n, T.FLOAT, free) for n in past),
        ]
        + ([value("encoder_attention_mask", T.INT64, [1, "samples"])] if masks else []),
        [
            value("logits", T.FLOAT, [1, 1, VOCAB]),
            *(value(n.replace("past_key_values", "present"), T.FLOAT, free) for n in past),
        ],
        [
            *STEP_CONSTANTS,
            const("ones5", np.array([1] * 4, np.int64)),
            const("cross_shape", np.array([1, 1, -1, 1], np.int64)),
            const("no_entries", np.zeros((0, 1, 1, 1), np.float32)),
        ],
    )
    (directory / "tokenizer.bin").write_bytes(tokenizer_bytes(TOKENS))
    return directory
