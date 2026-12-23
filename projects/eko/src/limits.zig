//! Every bound eko runs within. Memory is laid out from these at startup;
//! nothing grows after init (TIGER_STYLE). A recording that reaches
//! max_seconds is cut there and transcribed.
pub const sample_rate = 16_000;
pub const max_seconds = 300;
pub const max_samples = sample_rate * max_seconds;

/// The model's shape, checked against the GGUF at load: eko computes
/// Parakeet Unified EN 0.6B (FastConformer encoder, RNN-T head) only.
pub const n_mels = 128;
pub const n_fft = 512;
pub const win_length = 400;
pub const hop = 160;
pub const n_freq = n_fft / 2 + 1;
pub const max_mel_frames = max_samples / hop + 1;

pub const d_model = 1024;
pub const n_heads = 8;
pub const d_head = d_model / n_heads;
pub const d_ff = 4096;
/// The most encoder blocks a model may have: Parakeet's 24, of which a
/// depth-pruned model keeps fewer (Model.n_layers).
pub const max_layers = 24;
pub const conv_kernel = 9;
pub const sub_channels = 256;
pub const sub_freq = n_mels / 8; // 16 after three stride-2 convs
pub const max_enc_frames = (max_mel_frames - 1) / 8 + 1;

pub const pred_hidden = 640;
pub const pred_layers = 2;
pub const joint_hidden = 640;
pub const vocab = 1025; // 1024 tokens and the blank
pub const blank = 1024;
pub const max_symbols_per_frame = 10;
pub const max_tokens = max_enc_frames * 4;
pub const max_text_bytes = 64 * 1024;

/// Pre-encode runs in time tiles of this many encoder frames, so its
/// 256-channel intermediates stay a few MB at any recording length.
pub const sub_tile = 32;

/// Compute threads: the M1's four Firestorm (P) cores, CPUs 4-7.
pub const threads = 4;
pub const p_core_first = 4;

/// The M1 under Asahi runs 16 KiB pages.
pub const page = 16 * 1024;
