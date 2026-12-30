//! SKARGARD (Project 10) — Native Apple M1 Air (aarch64) Post-Quantum Capability Chain Benchmark
//!
//! Benchmarks REAL Zig 0.17.1 cryptography + Z3-verified Malm capability policy (`cap_mesh_core_malm.zig`):
//!   - Experiment 1 (Like-for-Like Wire-Byte Verify): N=10,000 with warm-up & 64 distinct random messages:
//!       * MLDSA65.PublicKey.fromBytes(wire) + verifyWithContext  vs  Ed25519.PublicKey.fromBytes(wire) + verify
//!       * Explicit side-by-side comparison vs PK-cached ML-DSA-65 verify (excludes ExpandA + H(pk))
//!   - Experiment 2 (Verify-Path Burst Mask & Scope Containment):
//!       * Compiles & tests in BOTH -O ReleaseSafe and -O ReleaseFast
//!       * Verifies TIER_BURST carrying RIGHT_CRDT_SYNC (signed by TIER_BUILDER) is REJECTED on verify path
//!       * Verifies BOTH Z3-Malm scope_mask bitmask containment AND hierarchical scope_prefix containment
//!   - Experiment 3 (Unified Two-Tier Revocation Semantics):
//!       * Routine per-cap tombstone revokes target chain while keeping unrelated honest roots valid
//!       * Emergency global root_fence_epoch bump invalidates all stale min_root_epoch certs
//!   - Real PK-cached chain verifier over canonical domain-separated payload (identical sigs in full & cached modes)
//!   - Batched non-constant Z3-Malm 5-hop policy timing (avoids 24 MHz single-tick clock artefact)
//!
//! Emits human-readable report on stdout and exact machine-readable metrics to `bench_metrics.json`.

const std = @import("std");
const linux = std.os.linux;
const policy = @import("cap_mesh_core_malm.zig");

const Ed25519 = std.crypto.sign.Ed25519;
const EcdsaP256 = std.crypto.sign.ecdsa.EcdsaP256Sha256;
const MLDSA44 = std.crypto.sign.mldsa.MLDSA44;
const MLDSA65 = std.crypto.sign.mldsa.MLDSA65;
const XWing = std.crypto.kem.hybrid.MlKem768X25519;
const Sha256 = std.crypto.hash.sha2.Sha256;
const Blake3 = std.crypto.hash.Blake3;

const SIG_CTX = "skargard-cap-v1";
const CANON_DOMAIN: [16]u8 = "skargard-cap-v1\x00".*;

/// 144-byte fixed binary capability header (zero-parse extern layout; carries Z3-verified
/// `scope_mask` bitmask AND canonical null-padded hierarchical `scope_prefix`).
pub const MeshCertHeader = extern struct {
    magic: [4]u8 = .{ 'S', 'K', 'G', 1 },
    depth: u8,
    max_depth: u8,
    node_tier: u8,
    flags: u8 = 0,
    rights: u32,
    scope_mask: u32,
    cap_id: u64,
    parent_id: u64,
    sep_epoch: u64,
    issued_ns: u64,
    expiry_ns: u64,
    min_root_epoch: u64,
    parent_cert_sha256: [32]u8,
    scope_prefix: [32]u8,
    nonce: [16]u8,

    comptime {
        std.debug.assert(@sizeOf(MeshCertHeader) == 144);
    }

    pub fn toMeshCap(self: *const MeshCertHeader) policy.MeshCap {
        return .{
            .cap_id = self.cap_id,
            .parent_id = self.parent_id,
            .sep_epoch = self.sep_epoch,
            .rights = self.rights,
            .scope_mask = self.scope_mask,
            .issued_ns = self.issued_ns,
            .expiry_ns = self.expiry_ns,
            .depth = self.depth,
            .max_depth = self.max_depth,
            .min_root_epoch = self.min_root_epoch,
            .node_tier = self.node_tier,
        };
    }

    pub fn scopePrefixSlice(self: *const MeshCertHeader) []const u8 {
        const end = std.mem.indexOfScalar(u8, &self.scope_prefix, 0) orelse self.scope_prefix.len;
        return self.scope_prefix[0..end];
    }
};

fn encodeScopePrefix(s: []const u8) [32]u8 {
    var out: [32]u8 = @splat(0);
    const n = @min(s.len, out.len);
    @memcpy(out[0..n], s[0..n]);
    return out;
}

/// Hierarchical path-prefix containment check (rejects ".." traversal and requires
/// empty parent wildcard, exact match, or prefix boundary at '/' or ':').
fn scopePrefixContains(parent_prefix: []const u8, child_prefix: []const u8) bool {
    if (std.mem.indexOf(u8, child_prefix, "..") != null) return false;
    if (std.mem.indexOf(u8, parent_prefix, "..") != null) return false;
    if (parent_prefix.len == 0) return true; // Root wildcard ""
    if (child_prefix.len < parent_prefix.len) return false;
    if (!std.mem.startsWith(u8, child_prefix, parent_prefix)) return false;
    if (child_prefix.len == parent_prefix.len) return true;
    const p_last = parent_prefix[parent_prefix.len - 1];
    if (p_last == '/' or p_last == ':') return true;
    const next_ch = child_prefix[parent_prefix.len];
    return next_ch == '/' or next_ch == ':';
}

/// Compute canonical 32-byte subject KeyID = SHA-256(subject_ed_pk || subject_pq_pk).
/// Both full-wire mode and PK-cached mode sign the EXACT SAME 192-byte canonical payload
/// `CANON_DOMAIN (16 B) || MeshCertHeader (144 B) || subject_key_id (32 B)`!
fn computeSubjectKeyId(ed_pk: *const [Ed25519.PublicKey.encoded_length]u8, pq_pk: *const [MLDSA65.PublicKey.encoded_length]u8) [32]u8 {
    var h = Sha256.init(.{});
    h.update(ed_pk);
    h.update(pq_pk);
    var out: [32]u8 = undefined;
    h.final(&out);
    return out;
}

/// Uncached wire hop: carries full subject hybrid public keys + hybrid signatures.
pub const HybridCertHopFull = struct {
    header: MeshCertHeader,
    subject_ed_pk: [Ed25519.PublicKey.encoded_length]u8,
    subject_pq_pk: [MLDSA65.PublicKey.encoded_length]u8,
    sig_ed: [Ed25519.Signature.encoded_length]u8,
    sig_pq: [MLDSA65.Signature.encoded_length]u8,

    pub const canonical_payload_len: usize = 16 + @sizeOf(MeshCertHeader) + 32; // 192 B

    pub const wire_size: usize =
        @sizeOf(MeshCertHeader) +
        Ed25519.PublicKey.encoded_length +
        MLDSA65.PublicKey.encoded_length +
        Ed25519.Signature.encoded_length +
        MLDSA65.Signature.encoded_length;

    pub const wire_size_pk_cached: usize =
        @sizeOf(MeshCertHeader) +
        32 + // subject KeyID = SHA-256(subject_ed_pk || subject_pq_pk)
        Ed25519.Signature.encoded_length +
        MLDSA65.Signature.encoded_length;

    pub const wire_size_classical_ed25519: usize =
        @sizeOf(MeshCertHeader) +
        Ed25519.PublicKey.encoded_length +
        Ed25519.Signature.encoded_length;

    pub fn canonicalSigningPayload(self: *const HybridCertHopFull, out: *[canonical_payload_len]u8) void {
        const key_id = computeSubjectKeyId(&self.subject_ed_pk, &self.subject_pq_pk);
        @memcpy(out[0..16], &CANON_DOMAIN);
        @memcpy(out[16 .. 16 + 144], std.mem.asBytes(&self.header));
        @memcpy(out[16 + 144 ..], &key_id);
    }

    pub fn digestBytes(self: *const HybridCertHopFull) [32]u8 {
        var payload: [canonical_payload_len]u8 = undefined;
        self.canonicalSigningPayload(&payload);
        var h = Sha256.init(.{});
        h.update(&payload);
        h.update(&self.sig_ed);
        h.update(&self.sig_pq);
        var out: [32]u8 = undefined;
        h.final(&out);
        return out;
    }

    pub fn toCachedHop(self: *const HybridCertHopFull) HybridCertHopCached {
        return .{
            .header = self.header,
            .subject_key_id = computeSubjectKeyId(&self.subject_ed_pk, &self.subject_pq_pk),
            .sig_ed = self.sig_ed,
            .sig_pq = self.sig_pq,
        };
    }
};

/// PK-cached wire hop: carries 32-byte subject KeyID instead of 1,984 B raw PKs,
/// producing the EXACT SAME canonical signing payload and parent digest as full mode!
pub const HybridCertHopCached = struct {
    header: MeshCertHeader,
    subject_key_id: [32]u8,
    sig_ed: [Ed25519.Signature.encoded_length]u8,
    sig_pq: [MLDSA65.Signature.encoded_length]u8,

    pub fn canonicalSigningPayload(self: *const HybridCertHopCached, out: *[HybridCertHopFull.canonical_payload_len]u8) void {
        @memcpy(out[0..16], &CANON_DOMAIN);
        @memcpy(out[16 .. 16 + 144], std.mem.asBytes(&self.header));
        @memcpy(out[16 + 144 ..], &self.subject_key_id);
    }

    pub fn digestBytes(self: *const HybridCertHopCached) [32]u8 {
        var payload: [HybridCertHopFull.canonical_payload_len]u8 = undefined;
        self.canonicalSigningPayload(&payload);
        var h = Sha256.init(.{});
        h.update(&payload);
        h.update(&self.sig_ed);
        h.update(&self.sig_pq);
        var out: [32]u8 = undefined;
        h.final(&out);
        return out;
    }
};

const CachedPeerKey = struct {
    key_id: [32]u8,
    ed_pk: Ed25519.PublicKey,
    pq_pk: MLDSA65.PublicKey, // Pre-expanded MatKxL + tr
};

const HybridKeyPair = struct {
    ed: Ed25519.KeyPair,
    pq: MLDSA65.KeyPair,

    fn generateSeeded(seed_byte: u8) !HybridKeyPair {
        var seed_ed: [32]u8 = @splat(seed_byte);
        var seed_pq: [32]u8 = @splat(seed_byte ^ 0xA5);
        seed_ed[0] = seed_byte;
        seed_pq[0] = seed_byte +% 17;
        return .{
            .ed = try Ed25519.KeyPair.generateDeterministic(seed_ed),
            .pq = try MLDSA65.KeyPair.generateDeterministic(seed_pq),
        };
    }

    fn keyId(self: *const HybridKeyPair) [32]u8 {
        const ed_b = self.ed.public_key.toBytes();
        const pq_b = self.pq.public_key.toBytes();
        return computeSubjectKeyId(&ed_b, &pq_b);
    }
};

fn nowNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn pinCore(cpu_id: u6) bool {
    var mask: usize = @as(usize, 1) << cpu_id;
    const rc = linux.syscall3(.sched_setaffinity, 0, @sizeOf(usize), @intFromPtr(&mask));
    return rc == 0;
}

fn writeStdout(s: []const u8) void {
    var off: usize = 0;
    while (off < s.len) {
        const rc = linux.write(1, s.ptr + off, s.len - off);
        if (@as(isize, @bitCast(rc)) <= 0) break;
        off += rc;
    }
}

fn writeFileAll(path: [*:0]const u8, data: []const u8) void {
    const fd_rc = linux.openat(
        linux.AT.FDCWD,
        path,
        .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true },
        0o644,
    );
    const fd: i32 = @intCast(@as(isize, @bitCast(fd_rc)));
    if (fd < 0) return;
    defer _ = linux.close(fd);
    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data.ptr + off, data.len - off);
        if (@as(isize, @bitCast(rc)) <= 0) break;
        off += rc;
    }
}

const Stats = struct {
    min_us: f64,
    p50_us: f64,
    p95_us: f64,
    p99_us: f64,
    mean_us: f64,
    ops_per_sec: f64,
};

fn computeStats(samples_ns: []u64) Stats {
    std.mem.sort(u64, samples_ns, {}, std.sort.asc(u64));
    const n = samples_ns.len;
    var sum: u128 = 0;
    for (samples_ns) |v| sum += v;
    const mean_ns: f64 = @as(f64, @floatFromInt(sum)) / @as(f64, @floatFromInt(n));
    const p50_ns: f64 = @floatFromInt(samples_ns[n / 2]);
    return .{
        .min_us = @as(f64, @floatFromInt(samples_ns[0])) / 1000.0,
        .p50_us = p50_ns / 1000.0,
        .p95_us = @as(f64, @floatFromInt(samples_ns[(n * 95) / 100])) / 1000.0,
        .p99_us = @as(f64, @floatFromInt(samples_ns[(n * 99) / 100])) / 1000.0,
        .mean_us = mean_ns / 1000.0,
        .ops_per_sec = if (mean_ns > 0.0) 1_000_000_000.0 / mean_ns else 0.0,
    };
}

fn signHop(
    issuer: *const HybridKeyPair,
    subject: *const HybridKeyPair,
    cap: policy.MeshCap,
    parent_digest: [32]u8,
    scope_prefix: []const u8,
) !HybridCertHopFull {
    var hop = HybridCertHopFull{
        .header = .{
            .depth = cap.depth,
            .max_depth = cap.max_depth,
            .node_tier = cap.node_tier,
            .rights = cap.rights,
            .scope_mask = cap.scope_mask,
            .cap_id = cap.cap_id,
            .parent_id = cap.parent_id,
            .sep_epoch = cap.sep_epoch,
            .issued_ns = cap.issued_ns,
            .expiry_ns = cap.expiry_ns,
            .min_root_epoch = cap.min_root_epoch,
            .parent_cert_sha256 = parent_digest,
            .scope_prefix = encodeScopePrefix(scope_prefix),
            .nonce = @splat(@as(u8, @truncate(cap.cap_id))),
        },
        .subject_ed_pk = subject.ed.public_key.toBytes(),
        .subject_pq_pk = subject.pq.public_key.toBytes(),
        .sig_ed = undefined,
        .sig_pq = undefined,
    };

    var payload: [HybridCertHopFull.canonical_payload_len]u8 = undefined;
    hop.canonicalSigningPayload(&payload);

    // Domain-separated canonical payload signed by BOTH Ed25519 and FIPS 204 ML-DSA-65
    const ed_sig = try issuer.ed.sign(&payload, null);
    const pq_sig = try issuer.pq.signWithContext(&payload, null, SIG_CTX);
    hop.sig_ed = ed_sig.toBytes();
    hop.sig_pq = pq_sig.toBytes();
    return hop;
}

/// Full uncached wire-byte chain verification for K hops (1 <= K <= 5):
/// decodes every intermediate Ed25519 + ML-DSA-65 PK from raw wire bytes,
/// verifies both signatures, checks hierarchical scope_prefix containment, and
/// enforces Z3-verified Malm policy (including burst mask & scope_mask on verify path).
fn verifyHybridChain(
    root_ed_pk_bytes: [Ed25519.PublicKey.encoded_length]u8,
    root_pq_pk_bytes: [MLDSA65.PublicKey.encoded_length]u8,
    hops: []const HybridCertHopFull,
    now_ns: u64,
    node_root_fence_epoch: u64,
    tombstoned_flags: []const bool,
) !bool {
    if (hops.len == 0 or hops.len > 5) return false;

    var cur_ed_pk = Ed25519.PublicKey.fromBytes(root_ed_pk_bytes) catch return false;
    var cur_pq_pk = MLDSA65.PublicKey.fromBytes(root_pq_pk_bytes) catch return false;
    var expected_parent_digest: [32]u8 = @splat(0);
    var prev_cap: policy.MeshCap = undefined;
    var prev_prefix: []const u8 = "";

    for (hops, 0..) |*hop, i| {
        if (!std.mem.eql(u8, &hop.header.magic, &.{ 'S', 'K', 'G', 1 })) return false;
        if (!std.mem.eql(u8, &hop.header.parent_cert_sha256, &expected_parent_digest)) return false;

        // Verify hierarchical resource-scope path prefix containment
        const cur_prefix = hop.header.scopePrefixSlice();
        if (i == 0) {
            if (!scopePrefixContains("", cur_prefix)) return false;
        } else {
            if (!scopePrefixContains(prev_prefix, cur_prefix)) return false;
        }

        // Verify BOTH Ed25519 and FIPS 204 ML-DSA-65 over canonical domain-separated payload
        var payload: [HybridCertHopFull.canonical_payload_len]u8 = undefined;
        hop.canonicalSigningPayload(&payload);

        const ed_sig = Ed25519.Signature.fromBytes(hop.sig_ed);
        ed_sig.verify(&payload, cur_ed_pk) catch return false;

        const pq_sig = MLDSA65.Signature.fromBytes(hop.sig_pq) catch return false;
        pq_sig.verifyWithContext(&payload, cur_pq_pk, SIG_CTX) catch return false;

        // Verify Z3-proved Malm capability policy invariants (enforces burst mask & scope_mask!)
        const cur_cap = hop.header.toMeshCap();
        if (i == 0) {
            if (!policy.verify_root_cap(cur_cap, now_ns, node_root_fence_epoch, tombstoned_flags[0])) return false;
        } else {
            if (!policy.verify_link(prev_cap, cur_cap, now_ns, node_root_fence_epoch, tombstoned_flags[i - 1], tombstoned_flags[i])) return false;
        }

        // Decode next hop's issuer public keys from wire bytes (includes ML-DSA-65 ExpandA + H(pk))
        if (i + 1 < hops.len) {
            cur_ed_pk = Ed25519.PublicKey.fromBytes(hop.subject_ed_pk) catch return false;
            cur_pq_pk = MLDSA65.PublicKey.fromBytes(hop.subject_pq_pk) catch return false;
        }
        expected_parent_digest = hop.digestBytes();
        prev_cap = cur_cap;
        prev_prefix = cur_prefix;
    }

    if (hops.len == 3) {
        return policy.verify_chain_3(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            now_ns,
            node_root_fence_epoch,
            tombstoned_flags[0],
            tombstoned_flags[1],
            tombstoned_flags[2],
        );
    } else if (hops.len == 5) {
        return policy.verify_chain_5(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            hops[3].header.toMeshCap(),
            hops[4].header.toMeshCap(),
            now_ns,
            node_root_fence_epoch,
            tombstoned_flags[0],
            tombstoned_flags[1],
            tombstoned_flags[2],
            tombstoned_flags[3],
            tombstoned_flags[4],
        );
    }
    return true;
}

/// Real PK-cached chain verifier: resolves subject KeyIDs against a pre-expanded session peer
/// table (skips ML-DSA-65 fromBytes/ExpandA on every hop!) over the EXACT SAME canonical signatures.
fn lookupCachedKey(cache: []const CachedPeerKey, key_id: *const [32]u8) ?*const CachedPeerKey {
    for (cache) |*entry| {
        if (std.mem.eql(u8, &entry.key_id, key_id)) return entry;
    }
    return null;
}

fn verifyHybridChainCached(
    root_ed_pk: Ed25519.PublicKey,
    root_pq_pk: MLDSA65.PublicKey,
    peer_cache: []const CachedPeerKey,
    hops: []const HybridCertHopCached,
    now_ns: u64,
    node_root_fence_epoch: u64,
    tombstoned_flags: []const bool,
) !bool {
    if (hops.len == 0 or hops.len > 5) return false;

    var cur_ed_pk = root_ed_pk;
    var cur_pq_pk = root_pq_pk;
    var expected_parent_digest: [32]u8 = @splat(0);
    var prev_cap: policy.MeshCap = undefined;
    var prev_prefix: []const u8 = "";

    for (hops, 0..) |*hop, i| {
        if (!std.mem.eql(u8, &hop.header.magic, &.{ 'S', 'K', 'G', 1 })) return false;
        if (!std.mem.eql(u8, &hop.header.parent_cert_sha256, &expected_parent_digest)) return false;

        const cur_prefix = hop.header.scopePrefixSlice();
        if (i == 0) {
            if (!scopePrefixContains("", cur_prefix)) return false;
        } else {
            if (!scopePrefixContains(prev_prefix, cur_prefix)) return false;
        }

        var payload: [HybridCertHopFull.canonical_payload_len]u8 = undefined;
        hop.canonicalSigningPayload(&payload);

        const ed_sig = Ed25519.Signature.fromBytes(hop.sig_ed);
        ed_sig.verify(&payload, cur_ed_pk) catch return false;

        const pq_sig = MLDSA65.Signature.fromBytes(hop.sig_pq) catch return false;
        pq_sig.verifyWithContext(&payload, cur_pq_pk, SIG_CTX) catch return false;

        const cur_cap = hop.header.toMeshCap();
        if (i == 0) {
            if (!policy.verify_root_cap(cur_cap, now_ns, node_root_fence_epoch, tombstoned_flags[0])) return false;
        } else {
            if (!policy.verify_link(prev_cap, cur_cap, now_ns, node_root_fence_epoch, tombstoned_flags[i - 1], tombstoned_flags[i])) return false;
        }

        if (i + 1 < hops.len) {
            const peer = lookupCachedKey(peer_cache, &hop.subject_key_id) orelse return false;
            cur_ed_pk = peer.ed_pk;
            cur_pq_pk = peer.pq_pk;
        }
        expected_parent_digest = hop.digestBytes();
        prev_cap = cur_cap;
        prev_prefix = cur_prefix;
    }

    if (hops.len == 3) {
        return policy.verify_chain_3(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            now_ns,
            node_root_fence_epoch,
            tombstoned_flags[0],
            tombstoned_flags[1],
            tombstoned_flags[2],
        );
    } else if (hops.len == 5) {
        return policy.verify_chain_5(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            hops[3].header.toMeshCap(),
            hops[4].header.toMeshCap(),
            now_ns,
            node_root_fence_epoch,
            tombstoned_flags[0],
            tombstoned_flags[1],
            tombstoned_flags[2],
            tombstoned_flags[3],
            tombstoned_flags[4],
        );
    }
    return true;
}

pub fn main() !void {
    const build_mode = @import("builtin").mode;
    const build_mode_name = @tagName(build_mode);
    // In ReleaseSafe we run the complete adversarial & policy self-test suite (proving burst-mask,
    // scope-mask, scope-prefix, and 2-tier revocation hold with runtime safety checks enabled);
    // in ReleaseFast we run the exact same self-test suite (proving checks live on the verify path
    // even with safety assertions compiled out!) followed by the N=10,000 benchmarks.
    const self_test_only = (build_mode == .safe or build_mode == .debug);
    const pinned_p = pinCore(4); // Apple M1 Firestorm P-core 4

    const T0: u64 = 1_000_000_000;
    const NOW: u64 = T0 + 600_000_000_000; // T0 + 600s

    // Generate 5 real hybrid keypairs (M1 Air -> Builder -> Burst-Relay -> Burst-GPU -> Sub-Task)
    var kps: [5]HybridKeyPair = undefined;
    var peer_cache: [5]CachedPeerKey = undefined;
    for (0..5) |i| {
        kps[i] = try HybridKeyPair.generateSeeded(@as(u8, @intCast(0x10 + i)));
        peer_cache[i] = .{
            .key_id = kps[i].keyId(),
            .ed_pk = kps[i].ed.public_key,
            .pq_pk = kps[i].pq.public_key,
        };
    }

    const root_ed_bytes = kps[0].ed.public_key.toBytes();
    const root_pq_bytes = kps[0].pq.public_key.toBytes();

    const mldsa44_kp = try MLDSA44.KeyPair.generateDeterministic(@splat(0x44));
    const p256_kp = try EcdsaP256.KeyPair.generateDeterministic(@splat(0x25));
    const xwing_kp = try XWing.KeyPair.generateDeterministic(@splat(0x76));
    const xwing_enc_seed: [XWing.encaps_seed_length]u8 = @splat(0x99);

    // Derive valid 5-hop attenuated capability chain using Z3-proved Malm `derive_attenuated_cap`
    const root_cap = policy.MeshCap{
        .cap_id = 1,
        .parent_id = 0,
        .sep_epoch = 42,
        .rights = policy.RIGHT_ALL_MASK,
        .scope_mask = policy.SCOPE_ALL_MASK,
        .issued_ns = T0,
        .expiry_ns = T0 + policy.MESH_MAX_TTL_NS,
        .depth = 0,
        .max_depth = 5,
        .min_root_epoch = 1,
        .node_tier = policy.TIER_PERSONAL,
    };

    const c1 = policy.derive_attenuated_cap(
        root_cap,
        2,
        policy.RIGHT_READ_FS | policy.RIGHT_WRITE_FS | policy.RIGHT_EXEC_BAZEL | policy.RIGHT_MOUNT_REPO | policy.RIGHT_CRDT_SYNC | policy.RIGHT_DELEGATE | policy.RIGHT_GPU_BURST,
        policy.BUILDER_ALLOWED_SCOPE_MASK,
        T0,
        T0 + policy.MESH_MAX_TTL_NS,
        5,
        policy.TIER_BUILDER,
        NOW,
        1,
    ) orelse unreachable;

    const c2 = policy.derive_attenuated_cap(
        c1,
        3,
        policy.RIGHT_READ_FS | policy.RIGHT_EXEC_BAZEL | policy.RIGHT_MOUNT_REPO | policy.RIGHT_DELEGATE | policy.RIGHT_GPU_BURST,
        policy.BURST_ALLOWED_SCOPE_MASK,
        T0,
        T0 + policy.BURST_MAX_TTL_NS,
        4,
        policy.TIER_BURST,
        NOW,
        1,
    ) orelse unreachable;

    const c3 = policy.derive_attenuated_cap(
        c2,
        4,
        policy.RIGHT_READ_FS | policy.RIGHT_EXEC_BAZEL | policy.RIGHT_DELEGATE | policy.RIGHT_GPU_BURST,
        policy.SCOPE_PUBLIC_REPO | policy.SCOPE_GUIX_BUILD | policy.SCOPE_GPU_COMPUTE,
        T0,
        T0 + 7_200_000_000_000, // 2 h
        4,
        policy.TIER_BURST,
        NOW,
        1,
    ) orelse unreachable;

    const c4 = policy.derive_attenuated_cap(
        c3,
        5,
        policy.RIGHT_READ_FS | policy.RIGHT_EXEC_BAZEL | policy.RIGHT_GPU_BURST,
        policy.SCOPE_PUBLIC_REPO | policy.SCOPE_GUIX_BUILD,
        T0,
        T0 + 3_600_000_000_000, // 1 h
        4,
        policy.TIER_BURST,
        NOW,
        1,
    ) orelse unreachable;

    // Sign all 5 hybrid hops cryptographically with strictly narrowing hierarchical prefixes
    var chain: [5]HybridCertHopFull = undefined;
    chain[0] = try signHop(&kps[0], &kps[0], root_cap, @splat(0), "");
    chain[1] = try signHop(&kps[0], &kps[1], c1, chain[0].digestBytes(), "guix");
    chain[2] = try signHop(&kps[1], &kps[2], c2, chain[1].digestBytes(), "guix/desktop/biogate");
    chain[3] = try signHop(&kps[2], &kps[3], c3, chain[2].digestBytes(), "guix/desktop/biogate:bazel");
    chain[4] = try signHop(&kps[3], &kps[4], c4, chain[3].digestBytes(), "guix/desktop/biogate:bazel:exec");

    var cached_chain: [5]HybridCertHopCached = undefined;
    for (0..5) |i| cached_chain[i] = chain[i].toCachedHop();

    const no_revs = [_]bool{ false, false, false, false, false };

    // ==================== ADVERSARIAL, SCOPE & BIOGATE SELF-TESTS ====================
    var tests_passed: u32 = 0;
    const total_tests: u32 = 12;

    // 1. Valid 1-hop, 3-hop, 5-hop chains pass in BOTH full wire mode AND PK-cached mode
    if (!try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..1], NOW, 1, no_revs[0..1])) return error.Valid1HopFailed;
    if (!try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..3], NOW, 1, no_revs[0..3])) return error.Valid3HopFailed;
    if (!try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..5], NOW, 1, no_revs[0..5])) return error.Valid5HopFailed;
    tests_passed += 1;

    if (!try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..1], NOW, 1, no_revs[0..1])) return error.Cached1HopFailed;
    if (!try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..3], NOW, 1, no_revs[0..3])) return error.Cached3HopFailed;
    if (!try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..5], NOW, 1, no_revs[0..5])) return error.Cached5HopFailed;
    tests_passed += 1;

    // 2. Tampered ML-DSA-65 signature byte -> REJECTED
    var bad_sig_chain = chain;
    bad_sig_chain[2].sig_pq[100] ^= 0x01;
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_sig_chain[0..3], NOW, 1, no_revs[0..3])) return error.TamperedPqSigAccepted;
    tests_passed += 1;

    // 3. Tampered Ed25519 signature byte -> REJECTED
    var bad_ed_chain = chain;
    bad_ed_chain[1].sig_ed[0] ^= 0x80;
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_ed_chain[0..3], NOW, 1, no_revs[0..3])) return error.TamperedEdSigAccepted;
    tests_passed += 1;

    // 4. Routine per-cap tombstone (hop 2 tombstoned, root_fence_epoch stays 1):
    //    5-hop burst chain REJECTED while root + builder chains STILL PASS! (Unified M3)
    const rev_mid = [_]bool{ false, false, true, false, false };
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..5], NOW, 1, rev_mid[0..5])) return error.RevokedMidAccepted;
    if (!try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..2], NOW, 1, no_revs[0..2])) return error.HonestBuilderBrokenByBurstTombstone;
    tests_passed += 1;

    // 5. Emergency global root-compromise fence (node_root_fence_epoch bumped to 2) -> REJECTED
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..3], NOW, 2, no_revs[0..3])) return error.StaleRootFenceAccepted;
    tests_passed += 1;

    // 6. EXPERIMENT 2 FIX: TIER_BURST hop carrying RIGHT_CRDT_SYNC signed by kps[1] (builder,
    //    which legitimately holds RIGHT_CRDT_SYNC | RIGHT_DELEGATE!) MUST BE REJECTED on verify path
    //    in BOTH -O ReleaseSafe AND -O ReleaseFast!
    const bad_burst_crdt_cap = policy.MeshCap{
        .cap_id = 777,
        .parent_id = c1.cap_id,
        .sep_epoch = c1.sep_epoch,
        .rights = policy.RIGHT_READ_FS | policy.RIGHT_CRDT_SYNC,
        .scope_mask = policy.SCOPE_PUBLIC_REPO,
        .issued_ns = T0,
        .expiry_ns = T0 + 3_600_000_000_000,
        .depth = 2,
        .max_depth = 4,
        .min_root_epoch = 1,
        .node_tier = policy.TIER_BURST,
    };
    var bad_burst_crdt_chain: [3]HybridCertHopFull = .{
        chain[0],
        chain[1],
        try signHop(&kps[1], &kps[2], bad_burst_crdt_cap, chain[1].digestBytes(), "guix/desktop/biogate"),
    };
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_burst_crdt_chain[0..3], NOW, 1, no_revs[0..3])) return error.BurstForbiddenRightAccepted;
    tests_passed += 1;

    // 7. Parent-subset rights escalation (hop 3 adds RIGHT_WRITE_FS not held by parent c2) -> REJECTED
    var bad_rights_chain = chain;
    bad_rights_chain[3] = try signHop(&kps[2], &kps[3], policy.MeshCap{
        .cap_id = 99,
        .parent_id = c2.cap_id,
        .sep_epoch = c2.sep_epoch,
        .rights = c2.rights | policy.RIGHT_WRITE_FS,
        .scope_mask = c2.scope_mask,
        .issued_ns = c2.issued_ns,
        .expiry_ns = c2.expiry_ns,
        .depth = 3,
        .max_depth = 4,
        .min_root_epoch = 1,
        .node_tier = policy.TIER_BURST,
    }, chain[2].digestBytes(), "guix/desktop/biogate:bazel");
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_rights_chain[0..4], NOW, 1, no_revs[0..4])) return error.EscalatedRightsAccepted;
    tests_passed += 1;

    // 8. EXPERIMENT 2 / M4: Burst hop claiming SCOPE_SECOND_BRAIN (forbidden scope bit on burst) -> REJECTED
    const bad_burst_scope_cap = policy.MeshCap{
        .cap_id = 778,
        .parent_id = c1.cap_id,
        .sep_epoch = c1.sep_epoch,
        .rights = policy.RIGHT_READ_FS,
        .scope_mask = policy.SCOPE_PUBLIC_REPO | policy.SCOPE_SECOND_BRAIN,
        .issued_ns = T0,
        .expiry_ns = T0 + 3_600_000_000_000,
        .depth = 2,
        .max_depth = 4,
        .min_root_epoch = 1,
        .node_tier = policy.TIER_BURST,
    };
    var bad_burst_scope_chain: [3]HybridCertHopFull = .{
        chain[0],
        chain[1],
        try signHop(&kps[1], &kps[2], bad_burst_scope_cap, chain[1].digestBytes(), "guix/desktop/biogate"),
    };
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_burst_scope_chain[0..3], NOW, 1, no_revs[0..3])) return error.BurstForbiddenScopeAccepted;
    tests_passed += 1;

    // 9. M4: Hierarchical scope_prefix widening ("guix/desktop/biogate" -> "guix") -> REJECTED
    var bad_prefix_chain = chain;
    bad_prefix_chain[3] = try signHop(&kps[2], &kps[3], c3, chain[2].digestBytes(), "guix");
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_prefix_chain[0..4], NOW, 1, no_revs[0..4])) return error.ScopePrefixWideningAccepted;
    tests_passed += 1;

    // 10. M4: Path traversal in scope_prefix ("guix/desktop/biogate/../local") -> REJECTED
    var bad_trav_chain = chain;
    bad_trav_chain[3] = try signHop(&kps[2], &kps[3], c3, chain[2].digestBytes(), "guix/desktop/biogate/../local");
    if (try verifyHybridChain(root_ed_bytes, root_pq_bytes, bad_trav_chain[0..4], NOW, 1, no_revs[0..4])) return error.ScopePrefixTraversalAccepted;
    tests_passed += 1;

    // 11. BiogateMeshState integration test (Unified two-tier revocation + scope enforcement!)
    var bstate = policy.mesh_state_init();
    if (policy.mint_root_mesh_cap(&bstate, policy.AUTH_SEP)) return error.ColdBootBypass;
    _ = policy.clear_cold_boot(&bstate);
    if (policy.mint_root_mesh_cap(&bstate, policy.AUTH_MOCK)) return error.MockAccepted;
    if (!policy.mint_root_mesh_cap(&bstate, policy.AUTH_SEP)) return error.SepMintFailed;
    bstate.now_ns = NOW;
    if (!policy.authorize_mesh_rpc(&bstate, c2, policy.RIGHT_EXEC_BAZEL | policy.RIGHT_GPU_BURST, policy.SCOPE_GUIX_BUILD, false)) return error.ValidRpcRejected;
    // Scope exceeding cap's scope_mask -> REJECTED
    if (policy.authorize_mesh_rpc(&bstate, c2, policy.RIGHT_READ_FS, policy.SCOPE_SECOND_BRAIN, false)) return error.OutOfScopeRpcAccepted;
    // Unchecked malformed burst cap carrying CRDT_SYNC -> REJECTED even directly at authorize_mesh_rpc!
    if (policy.authorize_mesh_rpc(&bstate, bad_burst_crdt_cap, policy.RIGHT_READ_FS, policy.SCOPE_PUBLIC_REPO, false)) return error.MalformedBurstRpcAccepted;
    // Tier-1 routine tombstone: does NOT bump root_fence_epoch -> honest builder c1 STILL WORKS, tombstoned c2 REJECTED!
    if (!policy.record_tombstone(&bstate)) return error.TombstoneFailed;
    if (bstate.root_fence_epoch != 1) return error.TombstoneBumpedRootFence;
    if (!policy.authorize_mesh_rpc(&bstate, c1, policy.RIGHT_CRDT_SYNC, policy.SCOPE_SECOND_BRAIN, false)) return error.HonestRpcBrokenByTombstone;
    if (policy.authorize_mesh_rpc(&bstate, c2, policy.RIGHT_EXEC_BAZEL, policy.SCOPE_GUIX_BUILD, true)) return error.TombstonedRpcAccepted;
    // Tier-2 emergency root-compromise fence: bumps root_fence_epoch -> ALL epoch-1 caps REJECTED!
    if (!policy.emergency_bump_root_fence(&bstate, 2)) return error.EmergencyFenceFailed;
    if (policy.authorize_mesh_rpc(&bstate, c1, policy.RIGHT_CRDT_SYNC, policy.SCOPE_SECOND_BRAIN, false)) return error.FencedRpcAccepted;
    tests_passed += 1;

    if (tests_passed != total_tests) return error.TestCountMismatch;

    if (self_test_only) {
        var msg_buf: [256]u8 = undefined;
        const msg = try std.fmt.bufPrint(&msg_buf, "[OK] skargard_bench ({s}): {d}/{d} self-tests PASSED (burst-mask, scope-mask, scope-prefix, 2-tier revocation verified)\n", .{
            build_mode_name,
            tests_passed,
            total_tests,
        });
        writeStdout(msg);
        return;
    }

    // ==================== EXPERIMENT 1: LIKE-FOR-LIKE WIRE-BYTE BENCHMARKS (P-CORE 4) ====================
    // N = 10,000 for core like-for-like verify (Ed25519 vs ML-DSA-65 from wire bytes & PK-cached)
    // with 64 distinct deterministic random 2,128-byte messages + warm-up!
    const N_LIKE: usize = 10_000;
    const N_SIGN: usize = 1_000;
    const N_CHAIN: usize = 1_000;
    const N_HASH: usize = 10_000;
    const WARMUP: usize = 200;
    const MSG_BANK: usize = 64;

    var prng = std.Random.DefaultPrng.init(0x5CA1_A9D0_2026_0010);
    const rand = prng.random();

    var msg_bank: [MSG_BANK][2128]u8 = undefined;
    var ed_sigs_bytes: [MSG_BANK][Ed25519.Signature.encoded_length]u8 = undefined;
    var dsa65_sigs_bytes: [MSG_BANK][MLDSA65.Signature.encoded_length]u8 = undefined;
    var dsa44_sigs_bytes: [MSG_BANK][MLDSA44.Signature.encoded_length]u8 = undefined;
    var p256_sigs: [MSG_BANK]EcdsaP256.Signature = undefined;

    for (0..MSG_BANK) |i| {
        rand.bytes(&msg_bank[i]);
        ed_sigs_bytes[i] = (try kps[0].ed.sign(&msg_bank[i], null)).toBytes();
        dsa65_sigs_bytes[i] = (try kps[0].pq.signWithContext(&msg_bank[i], null, SIG_CTX)).toBytes();
        dsa44_sigs_bytes[i] = (try mldsa44_kp.signWithContext(&msg_bank[i], null, SIG_CTX)).toBytes();
        p256_sigs[i] = try p256_kp.sign(&msg_bank[i], null);
    }

    var samples_like: [N_LIKE]u64 = undefined;
    var samples_sign: [N_SIGN]u64 = undefined;
    var samples_chain: [N_CHAIN]u64 = undefined;
    var cert_wire_buf: [HybridCertHopFull.wire_size]u8 = undefined;
    rand.bytes(&cert_wire_buf);

    // SHA-256 (5,501 B full hybrid cert)
    for (0..WARMUP) |_| {
        var d: [32]u8 = undefined;
        Sha256.hash(&cert_wire_buf, &d, .{});
        std.mem.doNotOptimizeAway(&d);
    }
    for (0..N_HASH) |i| {
        const t0 = nowNs();
        var d: [32]u8 = undefined;
        Sha256.hash(&cert_wire_buf, &d, .{});
        std.mem.doNotOptimizeAway(&d);
        samples_like[i] = nowNs() - t0;
    }
    const st_sha256 = computeStats(&samples_like);

    // BLAKE3 (5,501 B full hybrid cert)
    for (0..WARMUP) |_| {
        var d: [32]u8 = undefined;
        Blake3.hash(&cert_wire_buf, &d, .{});
        std.mem.doNotOptimizeAway(&d);
    }
    for (0..N_HASH) |i| {
        const t0 = nowNs();
        var d: [32]u8 = undefined;
        Blake3.hash(&cert_wire_buf, &d, .{});
        std.mem.doNotOptimizeAway(&d);
        samples_like[i] = nowNs() - t0;
    }
    const st_blake3 = computeStats(&samples_like);

    // Ed25519 Sign (random messages)
    for (0..WARMUP) |i| {
        const s = try kps[0].ed.sign(&msg_bank[i % MSG_BANK], null);
        std.mem.doNotOptimizeAway(&s);
    }
    for (0..N_SIGN) |i| {
        const t0 = nowNs();
        const s = try kps[0].ed.sign(&msg_bank[i % MSG_BANK], null);
        std.mem.doNotOptimizeAway(&s);
        samples_sign[i] = nowNs() - t0;
    }
    const st_ed_sign = computeStats(&samples_sign);

    // EXPERIMENT 1A: Ed25519 Verify FROM WIRE BYTES (fromBytes + verify, N=10,000, random msgs)
    for (0..WARMUP) |i| {
        const pk = try Ed25519.PublicKey.fromBytes(root_ed_bytes);
        const sig = Ed25519.Signature.fromBytes(ed_sigs_bytes[i % MSG_BANK]);
        try sig.verify(&msg_bank[i % MSG_BANK], pk);
    }
    for (0..N_LIKE) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const pk = try Ed25519.PublicKey.fromBytes(root_ed_bytes);
        const sig = Ed25519.Signature.fromBytes(ed_sigs_bytes[idx]);
        try sig.verify(&msg_bank[idx], pk);
        samples_like[i] = nowNs() - t0;
    }
    const st_ed_verify_wire = computeStats(&samples_like);

    // ECDSA P-256 Verify (random msgs)
    for (0..WARMUP) |i| {
        try p256_sigs[i % MSG_BANK].verify(&msg_bank[i % MSG_BANK], p256_kp.public_key);
    }
    for (0..N_SIGN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        try p256_sigs[idx].verify(&msg_bank[idx], p256_kp.public_key);
        samples_sign[i] = nowNs() - t0;
    }
    const st_p256_verify = computeStats(&samples_sign);

    // ML-DSA-44 Sign & Verify (wire bytes, random msgs)
    const dsa44_pk_bytes = mldsa44_kp.public_key.toBytes();
    for (0..N_SIGN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const s = try mldsa44_kp.signWithContext(&msg_bank[idx], null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s);
        samples_sign[i] = nowNs() - t0;
    }
    const st_dsa44_sign = computeStats(&samples_sign);

    for (0..N_SIGN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const pk = try MLDSA44.PublicKey.fromBytes(dsa44_pk_bytes);
        const sig = try MLDSA44.Signature.fromBytes(dsa44_sigs_bytes[idx]);
        try sig.verifyWithContext(&msg_bank[idx], pk, SIG_CTX);
        samples_sign[i] = nowNs() - t0;
    }
    const st_dsa44_verify_wire = computeStats(&samples_sign);

    // ML-DSA-65 Sign (N=1,000 across 64 distinct random messages — real rejection-sampling distribution!)
    for (0..WARMUP) |i| {
        const s = try kps[0].pq.signWithContext(&msg_bank[i % MSG_BANK], null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s);
    }
    for (0..N_SIGN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const s = try kps[0].pq.signWithContext(&msg_bank[idx], null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s);
        samples_sign[i] = nowNs() - t0;
    }
    const st_dsa65_sign = computeStats(&samples_sign);

    // EXPERIMENT 1B: ML-DSA-65 Verify FROM WIRE BYTES (fromBytes [ExpandA + H(pk)] + verifyWithContext, N=10,000)
    for (0..WARMUP) |i| {
        const idx = i % MSG_BANK;
        const pk = try MLDSA65.PublicKey.fromBytes(root_pq_bytes);
        const sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try sig.verifyWithContext(&msg_bank[idx], pk, SIG_CTX);
    }
    for (0..N_LIKE) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const pk = try MLDSA65.PublicKey.fromBytes(root_pq_bytes);
        const sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try sig.verifyWithContext(&msg_bank[idx], pk, SIG_CTX);
        samples_like[i] = nowNs() - t0;
    }
    const st_dsa65_verify_wire = computeStats(&samples_like);

    // EXPERIMENT 1C: ML-DSA-65 Verify PK-CACHED (pre-expanded MatKxL + tr, excludes ExpandA + H(pk), N=10,000)
    for (0..WARMUP) |i| {
        const idx = i % MSG_BANK;
        const sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try sig.verifyWithContext(&msg_bank[idx], kps[0].pq.public_key, SIG_CTX);
    }
    for (0..N_LIKE) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try sig.verifyWithContext(&msg_bank[idx], kps[0].pq.public_key, SIG_CTX);
        samples_like[i] = nowNs() - t0;
    }
    const st_dsa65_verify_cached = computeStats(&samples_like);

    // Hybrid (Ed25519 + ML-DSA-65) Sign, Wire Verify, and PK-Cached Verify
    for (0..N_SIGN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const s1 = try kps[0].ed.sign(&msg_bank[idx], null);
        const s2 = try kps[0].pq.signWithContext(&msg_bank[idx], null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s1);
        std.mem.doNotOptimizeAway(&s2);
        samples_sign[i] = nowNs() - t0;
    }
    const st_hyb_sign = computeStats(&samples_sign);

    for (0..N_CHAIN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const ed_pk = try Ed25519.PublicKey.fromBytes(root_ed_bytes);
        const ed_sig = Ed25519.Signature.fromBytes(ed_sigs_bytes[idx]);
        try ed_sig.verify(&msg_bank[idx], ed_pk);
        const pq_pk = try MLDSA65.PublicKey.fromBytes(root_pq_bytes);
        const pq_sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try pq_sig.verifyWithContext(&msg_bank[idx], pq_pk, SIG_CTX);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hyb_verify_wire = computeStats(&samples_chain);

    for (0..N_CHAIN) |i| {
        const idx = i % MSG_BANK;
        const t0 = nowNs();
        const ed_sig = Ed25519.Signature.fromBytes(ed_sigs_bytes[idx]);
        try ed_sig.verify(&msg_bank[idx], kps[0].ed.public_key);
        const pq_sig = try MLDSA65.Signature.fromBytes(dsa65_sigs_bytes[idx]);
        try pq_sig.verifyWithContext(&msg_bank[idx], kps[0].pq.public_key, SIG_CTX);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hyb_verify_cached = computeStats(&samples_chain);

    // X-Wing Hybrid KEM (ML-KEM-768 + X25519) encaps & decaps
    const xwing_enc_ref = try xwing_kp.public_key.encapsDeterministic(&xwing_enc_seed);
    for (0..N_SIGN) |i| {
        const t0 = nowNs();
        const e = try xwing_kp.public_key.encapsDeterministic(&xwing_enc_seed);
        std.mem.doNotOptimizeAway(&e);
        samples_sign[i] = nowNs() - t0;
    }
    const st_xwing_encaps = computeStats(&samples_sign);

    for (0..N_SIGN) |i| {
        const t0 = nowNs();
        const ss = try xwing_kp.secret_key.decaps(&xwing_enc_ref.ciphertext);
        std.mem.doNotOptimizeAway(&ss);
        samples_sign[i] = nowNs() - t0;
    }
    const st_xwing_decaps = computeStats(&samples_sign);

    // FIX m1: Batched Z3-verified Malm 5-hop policy timing (BATCH=1000 with varying now_ns so
    // compiler cannot fold constants and 24 MHz clock tick quantization is eliminated!)
    const POLICY_BATCH: usize = 1000;
    var policy_per_op_ns: [200]u64 = undefined;
    for (0..200) |s_idx| {
        const t0 = nowNs();
        var acc: u64 = 0;
        for (0..POLICY_BATCH) |b| {
            const dyn_now = NOW + @as(u64, @intCast(s_idx * POLICY_BATCH + b));
            const ok = policy.verify_chain_5(root_cap, c1, c2, c3, c4, dyn_now, 1, false, false, false, false, false);
            acc +%= @intFromBool(ok);
        }
        std.mem.doNotOptimizeAway(acc);
        const dt_ns = nowNs() - t0;
        // Store picoseconds-scaled or tenths-of-ns? Store raw batch ns and divide cleanly below
        policy_per_op_ns[s_idx] = dt_ns;
    }
    std.mem.sort(u64, &policy_per_op_ns, {}, std.sort.asc(u64));
    const malm_5hop_p50_ns: f64 = @as(f64, @floatFromInt(policy_per_op_ns[100])) / @as(f64, POLICY_BATCH);
    const malm_5hop_p95_ns: f64 = @as(f64, @floatFromInt(policy_per_op_ns[190])) / @as(f64, POLICY_BATCH);
    const malm_5hop_ops_s: f64 = if (malm_5hop_p50_ns > 0.0) 1_000_000_000.0 / malm_5hop_p50_ns else 0.0;

    // End-to-End Hybrid Chain Verification (FULL WIRE vs PK-CACHED) on P-core 4
    for (0..WARMUP) |_| {
        std.mem.doNotOptimizeAway(try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..3], NOW, 1, no_revs[0..3]));
    }
    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..1], NOW, 1, no_revs[0..1]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop1_p = computeStats(&samples_chain);

    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..3], NOW, 1, no_revs[0..3]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop3_p = computeStats(&samples_chain);

    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..5], NOW, 1, no_revs[0..5]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop5_p = computeStats(&samples_chain);

    // Real PK-cached chain verification (P-core 4 — directly measured, NOT by subtraction!)
    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..1], NOW, 1, no_revs[0..1]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop1_cached_p = computeStats(&samples_chain);

    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..3], NOW, 1, no_revs[0..3]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop3_cached_p = computeStats(&samples_chain);

    for (0..N_CHAIN) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChainCached(kps[0].ed.public_key, kps[0].pq.public_key, &peer_cache, cached_chain[0..5], NOW, 1, no_revs[0..5]);
        std.mem.doNotOptimizeAway(ok);
        samples_chain[i] = nowNs() - t0;
    }
    const st_hop5_cached_p = computeStats(&samples_chain);

    // Icestorm E-core (core 0) comparison (N=500 with warm-up)
    const pinned_e = pinCore(0);
    const N_ECORE: usize = 500;
    var samples_e: [N_ECORE]u64 = undefined;
    for (0..50) |_| {
        std.mem.doNotOptimizeAway(try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..1], NOW, 1, no_revs[0..1]));
    }
    for (0..N_ECORE) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..1], NOW, 1, no_revs[0..1]);
        std.mem.doNotOptimizeAway(ok);
        samples_e[i] = nowNs() - t0;
    }
    const st_hop1_e = computeStats(&samples_e);

    for (0..N_ECORE) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..3], NOW, 1, no_revs[0..3]);
        std.mem.doNotOptimizeAway(ok);
        samples_e[i] = nowNs() - t0;
    }
    const st_hop3_e = computeStats(&samples_e);

    for (0..N_ECORE) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(root_ed_bytes, root_pq_bytes, chain[0..5], NOW, 1, no_revs[0..5]);
        std.mem.doNotOptimizeAway(ok);
        samples_e[i] = nowNs() - t0;
    }
    const st_hop5_e = computeStats(&samples_e);

    const wire_ratio_pq_to_ed = st_dsa65_verify_wire.p50_us / st_ed_verify_wire.p50_us;
    const cached_ratio_pq_to_ed = st_dsa65_verify_cached.p50_us / st_ed_verify_wire.p50_us;

    var out_buf: [16384]u8 = undefined;
    var out_pos: usize = 0;
    const appendOut = struct {
        fn f(buf: []u8, pos: *usize, comptime fmt: []const u8, args: anytype) !void {
            const s = try std.fmt.bufPrint(buf[pos.*..], fmt, args);
            pos.* += s.len;
        }
    }.f;

    try appendOut(&out_buf, &out_pos,
        \\=== SKARGARD NATIVE M1 AIR POST-QUANTUM CAPABILITY BENCHMARK (Zig 0.17.1 {s} + Z3 Malm) ===
        \\Core Affinity: P-core4={any}, E-core0={any} | Self-Tests: {d}/{d} PASSED (incl. burst-mask, scope-mask, scope-prefix, 2-tier rev)
        \\
        \\Wire Framing Sizes (Exact comptime bytes):
        \\  MeshCertHeader                 : {d} B (incl. u32 scope_mask + 32 B hierarchical scope_prefix)
        \\  Canonical Signing Payload      : {d} B (16 B domain + 144 B header + 32 B subject KeyID; identical in full & PK-cached modes)
        \\  ML-DSA-65 PK / Sig (FIPS 204)  : {d} B / {d} B
        \\  ML-DSA-44 PK / Sig (FIPS 204)  : {d} B / {d} B
        \\  Ed25519 PK / Sig               : {d} B / {d} B
        \\  X-Wing (ML-KEM-768+X25519) EK/CT: {d} B / {d} B
        \\
    , .{
        build_mode_name,
        pinned_p,
        pinned_e,
        tests_passed,
        total_tests,
        @sizeOf(MeshCertHeader),
        HybridCertHopFull.canonical_payload_len,
        MLDSA65.PublicKey.encoded_length,
        MLDSA65.Signature.encoded_length,
        MLDSA44.PublicKey.encoded_length,
        MLDSA44.Signature.encoded_length,
        Ed25519.PublicKey.encoded_length,
        Ed25519.Signature.encoded_length,
        XWing.PublicKey.encoded_length,
        xwing_enc_ref.ciphertext.len,
    });
    try appendOut(&out_buf, &out_pos,
        \\  Hybrid Hop (full, uncached PK) : {d} B (1-hop={d} B, 3-hop={d} B, 5-hop={d} B)
        \\  Hybrid Hop (PK-cached KeyID)   : {d} B (1-hop={d} B, 3-hop={d} B, 5-hop={d} B)
        \\  Classical Ed25519-only Hop     : {d} B (1-hop={d} B, 3-hop={d} B, 5-hop={d} B)
        \\
        \\Experiment 1 — Like-for-Like Wire-Byte Verify on Firestorm P-core 4 (N={d}, warm-up={d}, 64 random 2128 B msgs):
        \\  Ed25519   Verify [FROM WIRE]   : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} ops/s)
        \\  ML-DSA-65 Verify [FROM WIRE]   : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} ops/s)  [ratio vs Ed25519 = {d:.2}x]
        \\  ML-DSA-65 Verify [PK-CACHED]   : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} ops/s)  [ratio vs Ed25519 = {d:.2}x; excludes ExpandA+H(pk)]
        \\
    , .{
        HybridCertHopFull.wire_size,
        HybridCertHopFull.wire_size,
        HybridCertHopFull.wire_size * 3,
        HybridCertHopFull.wire_size * 5,
        HybridCertHopFull.wire_size_pk_cached,
        HybridCertHopFull.wire_size_pk_cached,
        HybridCertHopFull.wire_size_pk_cached * 3,
        HybridCertHopFull.wire_size_pk_cached * 5,
        HybridCertHopFull.wire_size_classical_ed25519,
        HybridCertHopFull.wire_size_classical_ed25519,
        HybridCertHopFull.wire_size_classical_ed25519 * 3,
        HybridCertHopFull.wire_size_classical_ed25519 * 5,
        N_LIKE,
        WARMUP,
        st_ed_verify_wire.p50_us, st_ed_verify_wire.p95_us, st_ed_verify_wire.p99_us, st_ed_verify_wire.ops_per_sec,
        st_dsa65_verify_wire.p50_us, st_dsa65_verify_wire.p95_us, st_dsa65_verify_wire.p99_us, st_dsa65_verify_wire.ops_per_sec, wire_ratio_pq_to_ed,
        st_dsa65_verify_cached.p50_us, st_dsa65_verify_cached.p95_us, st_dsa65_verify_cached.p99_us, st_dsa65_verify_cached.ops_per_sec, cached_ratio_pq_to_ed,
    });
    try appendOut(&out_buf, &out_pos,
        \\Other Primitives on Firestorm P-core 4 (N={d}/{d}, 64 random msgs):
        \\  SHA-256 (5,501 B cert)         : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  BLAKE3  (5,501 B cert)         : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Ed25519 Sign                   : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ECDSA P-256 Verify (SEP/iPhone): p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ML-DSA-44 Sign / Verify [WIRE] : p50={d:.2} us / {d:.2} us
        \\  ML-DSA-65 Sign (random msgs)   : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\
    , .{
        N_SIGN,
        N_HASH,
        st_sha256.p50_us, st_sha256.p95_us, st_sha256.ops_per_sec,
        st_blake3.p50_us, st_blake3.p95_us, st_blake3.ops_per_sec,
        st_ed_sign.p50_us, st_ed_sign.p95_us, st_ed_sign.ops_per_sec,
        st_p256_verify.p50_us, st_p256_verify.p95_us, st_p256_verify.ops_per_sec,
        st_dsa44_sign.p50_us, st_dsa44_verify_wire.p50_us,
        st_dsa65_sign.p50_us, st_dsa65_sign.p95_us, st_dsa65_sign.ops_per_sec,
    });
    try appendOut(&out_buf, &out_pos,
        \\  Hybrid (Ed25519+ML-DSA-65) Sign: p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Hybrid Verify [FROM WIRE]      : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Hybrid Verify [PK-CACHED]      : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  X-Wing (ML-KEM-768+X25519) Enc : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  X-Wing (ML-KEM-768+X25519) Dec : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Z3-Malm verify_chain_5 (batch) : p50={d:.2} ns  p95={d:.2} ns  ({d:.0} ops/s) [BATCH={d}, non-const]
        \\
    , .{
        st_hyb_sign.p50_us, st_hyb_sign.p95_us, st_hyb_sign.ops_per_sec,
        st_hyb_verify_wire.p50_us, st_hyb_verify_wire.p95_us, st_hyb_verify_wire.ops_per_sec,
        st_hyb_verify_cached.p50_us, st_hyb_verify_cached.p95_us, st_hyb_verify_cached.ops_per_sec,
        st_xwing_encaps.p50_us, st_xwing_encaps.p95_us, st_xwing_encaps.ops_per_sec,
        st_xwing_decaps.p50_us, st_xwing_decaps.p95_us, st_xwing_decaps.ops_per_sec,
        malm_5hop_p50_ns, malm_5hop_p95_ns, malm_5hop_ops_s, POLICY_BATCH,
    });
    try appendOut(&out_buf, &out_pos,
        \\End-to-End Hybrid Capability Chain Verify (Canonical SHA-256 + Ed25519 + ML-DSA-65 + Scope + Z3 Malm):
        \\  1-Hop Full Wire  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  3-Hop Full Wire  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  5-Hop Full Wire  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  1-Hop PK-Cached  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  3-Hop PK-Cached  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  5-Hop PK-Cached  [P-core 4]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\
    , .{
        st_hop1_p.p50_us, st_hop1_p.p95_us, st_hop1_p.p99_us, st_hop1_p.ops_per_sec,
        st_hop3_p.p50_us, st_hop3_p.p95_us, st_hop3_p.p99_us, st_hop3_p.ops_per_sec,
        st_hop5_p.p50_us, st_hop5_p.p95_us, st_hop5_p.p99_us, st_hop5_p.ops_per_sec,
        st_hop1_cached_p.p50_us, st_hop1_cached_p.p95_us, st_hop1_cached_p.p99_us, st_hop1_cached_p.ops_per_sec,
        st_hop3_cached_p.p50_us, st_hop3_cached_p.p95_us, st_hop3_cached_p.p99_us, st_hop3_cached_p.ops_per_sec,
        st_hop5_cached_p.p50_us, st_hop5_cached_p.p95_us, st_hop5_cached_p.p99_us, st_hop5_cached_p.ops_per_sec,
    });
    try appendOut(&out_buf, &out_pos,
        \\  1-Hop Full Wire  [E-core 0]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  3-Hop Full Wire  [E-core 0]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  5-Hop Full Wire  [E-core 0]    : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\
    , .{
        st_hop1_e.p50_us, st_hop1_e.p95_us, st_hop1_e.p99_us, st_hop1_e.ops_per_sec,
        st_hop3_e.p50_us, st_hop3_e.p95_us, st_hop3_e.p99_us, st_hop3_e.ops_per_sec,
        st_hop5_e.p50_us, st_hop5_e.p95_us, st_hop5_e.p99_us, st_hop5_e.ops_per_sec,
    });
    writeStdout(out_buf[0..out_pos]);

    // Emit machine-readable JSON for skargard_sim.py
    var json_buf: [8192]u8 = undefined;
    var jpos: usize = 0;
    try appendOut(&json_buf, &jpos,
        \\{{
        \\  "build_mode": "{s}",
        \\  "self_tests_passed": {d},
        \\  "self_tests_total": {d},
        \\  "pinned_p_core": {any},
        \\  "pinned_e_core": {any},
        \\  "n_like_for_like": {d},
        \\  "wire_bytes": {{
        \\    "header_bytes": {d},
        \\    "canonical_payload_bytes": {d},
        \\    "mldsa65_pk_bytes": {d},
        \\    "mldsa65_sig_bytes": {d},
        \\    "mldsa44_pk_bytes": {d},
        \\    "mldsa44_sig_bytes": {d},
        \\    "ed25519_pk_bytes": {d},
        \\    "ed25519_sig_bytes": {d},
        \\    "xwing_ek_bytes": {d},
        \\    "xwing_ct_bytes": {d},
        \\    "cert_hop_full_bytes": {d},
        \\    "cert_hop_pk_cached_bytes": {d},
        \\    "cert_hop_classical_bytes": {d}
        \\  }},
        \\
    , .{
        build_mode_name,
        tests_passed,
        total_tests,
        pinned_p,
        pinned_e,
        N_LIKE,
        @sizeOf(MeshCertHeader),
        HybridCertHopFull.canonical_payload_len,
        MLDSA65.PublicKey.encoded_length,
        MLDSA65.Signature.encoded_length,
        MLDSA44.PublicKey.encoded_length,
        MLDSA44.Signature.encoded_length,
        Ed25519.PublicKey.encoded_length,
        Ed25519.Signature.encoded_length,
        XWing.PublicKey.encoded_length,
        xwing_enc_ref.ciphertext.len,
        HybridCertHopFull.wire_size,
        HybridCertHopFull.wire_size_pk_cached,
        HybridCertHopFull.wire_size_classical_ed25519,
    });
    try appendOut(&json_buf, &jpos,
        \\  "primitives": {{
        \\    "sha256_cert_p50_us": {d:.3},
        \\    "blake3_cert_p50_us": {d:.3},
        \\    "ed25519_sign_p50_us": {d:.3},
        \\    "ed25519_verify_wire_p50_us": {d:.3},
        \\    "ecdsa_p256_verify_p50_us": {d:.3},
        \\    "mldsa44_sign_p50_us": {d:.3},
        \\    "mldsa44_verify_wire_p50_us": {d:.3},
        \\    "mldsa65_sign_p50_us": {d:.3},
        \\    "mldsa65_verify_wire_p50_us": {d:.3},
        \\    "mldsa65_verify_cached_p50_us": {d:.3},
        \\    "mldsa65_vs_ed25519_wire_ratio": {d:.3},
        \\    "mldsa65_vs_ed25519_cached_ratio": {d:.3},
        \\    "hybrid_mldsa65_ed25519_sign_p50_us": {d:.3},
        \\    "hybrid_mldsa65_ed25519_verify_wire_p50_us": {d:.3},
        \\    "hybrid_mldsa65_ed25519_verify_cached_p50_us": {d:.3},
        \\    "xwing_encaps_p50_us": {d:.3},
        \\    "xwing_decaps_p50_us": {d:.3},
        \\    "malm_policy_5hop_p50_ns": {d:.2}
        \\  }},
        \\
    , .{
        st_sha256.p50_us,
        st_blake3.p50_us,
        st_ed_sign.p50_us,
        st_ed_verify_wire.p50_us,
        st_p256_verify.p50_us,
        st_dsa44_sign.p50_us,
        st_dsa44_verify_wire.p50_us,
        st_dsa65_sign.p50_us,
        st_dsa65_verify_wire.p50_us,
        st_dsa65_verify_cached.p50_us,
        wire_ratio_pq_to_ed,
        cached_ratio_pq_to_ed,
        st_hyb_sign.p50_us,
        st_hyb_verify_wire.p50_us,
        st_hyb_verify_cached.p50_us,
        st_xwing_encaps.p50_us,
        st_xwing_decaps.p50_us,
        malm_5hop_p50_ns,
    });
    try appendOut(&json_buf, &jpos,
        \\  "chains": {{
        \\    "hop1_full_verify_p50_us": {d:.3},
        \\    "hop3_full_verify_p50_us": {d:.3},
        \\    "hop5_full_verify_p50_us": {d:.3},
        \\    "hop1_cached_verify_p50_us": {d:.3},
        \\    "hop3_cached_verify_p50_us": {d:.3},
        \\    "hop5_cached_verify_p50_us": {d:.3},
        \\    "hop1_ecore_verify_p50_us": {d:.3},
        \\    "hop3_ecore_verify_p50_us": {d:.3},
        \\    "hop5_ecore_verify_p50_us": {d:.3}
        \\  }}
        \\}}
        \\
    , .{
        st_hop1_p.p50_us,
        st_hop3_p.p50_us,
        st_hop5_p.p50_us,
        st_hop1_cached_p.p50_us,
        st_hop3_cached_p.p50_us,
        st_hop5_cached_p.p50_us,
        st_hop1_e.p50_us,
        st_hop3_e.p50_us,
        st_hop5_e.p50_us,
    });
    writeFileAll("bench_metrics.json", json_buf[0..jpos]);
}
