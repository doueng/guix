//! SKARGARD (Project 10) — Native Apple M1 Air (aarch64) Post-Quantum Capability Chain Benchmark
//!
//! Benchmarks REAL Zig 0.17.1 cryptography + Z3-verified Malm capability policy (`cap_mesh_core_malm.zig`):
//!   - FIPS 204 ML-DSA-65 (3,309 B sig, 1,952 B pk) & ML-DSA-44 (2,420 B sig, 1,312 B pk)
//!   - Classical Ed25519 (64 B sig, 32 B pk) & Hybrid (Ed25519 + ML-DSA-65)
//!   - ECDSA P-256 (Apple M1 SEP / iPhone Secure Enclave hardware attestation root)
//!   - FIPS 203 + X25519 X-Wing Hybrid KEM (`MlKem768X25519`: 1,216 B ek, 1,120 B ct)
//!   - 1-hop, 3-hop, and 5-hop end-to-end hybrid delegation chain verification
//!     (SHA-256 link + Ed25519 + ML-DSA-65 + Z3-verified Malm `verify_link` / `verify_chain_*`)
//!   - Apple M1 Firestorm P-core (core 4) vs Icestorm E-core (core 0) comparison via sched_setaffinity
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

/// 128-byte fixed binary capability header (exact same 128-byte footprint as biogate CapTokenBody).
pub const MeshCertHeader = extern struct {
    magic: [4]u8 = .{ 'S', 'K', 'G', 1 },
    depth: u8,
    max_depth: u8,
    node_tier: u8,
    flags: u8 = 0,
    rights: u32,
    reserved_u32: u32 = 0,
    cap_id: u64,
    parent_id: u64,
    sep_epoch: u64,
    issued_ns: u64,
    expiry_ns: u64,
    min_rev_epoch: u64,
    parent_cert_sha256: [32]u8,
    repo_scope_sha256: [32]u8,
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
            .issued_ns = self.issued_ns,
            .expiry_ns = self.expiry_ns,
            .depth = self.depth,
            .max_depth = self.max_depth,
            .min_rev_epoch = self.min_rev_epoch,
            .node_tier = self.node_tier,
        };
    }
};

/// Uncached wire hop: carries full subject hybrid public keys + hybrid signatures.
pub const HybridCertHopFull = struct {
    header: MeshCertHeader,
    subject_ed_pk: [Ed25519.PublicKey.encoded_length]u8,
    subject_pq_pk: [MLDSA65.PublicKey.encoded_length]u8,
    sig_ed: [Ed25519.Signature.encoded_length]u8,
    sig_pq: [MLDSA65.Signature.encoded_length]u8,

    pub const wire_size: usize =
        @sizeOf(MeshCertHeader) +
        Ed25519.PublicKey.encoded_length +
        MLDSA65.PublicKey.encoded_length +
        Ed25519.Signature.encoded_length +
        MLDSA65.Signature.encoded_length;

    pub const wire_size_pk_cached: usize =
        @sizeOf(MeshCertHeader) +
        32 + // KeyID = SHA-256(subject_ed_pk || subject_pq_pk) cached in Keyhive session
        Ed25519.Signature.encoded_length +
        MLDSA65.Signature.encoded_length;

    pub const wire_size_classical_ed25519: usize =
        @sizeOf(MeshCertHeader) +
        Ed25519.PublicKey.encoded_length +
        Ed25519.Signature.encoded_length;

    pub fn digestBytes(self: *const HybridCertHopFull) [32]u8 {
        var h = Sha256.init(.{});
        h.update(std.mem.asBytes(&self.header));
        h.update(&self.subject_ed_pk);
        h.update(&self.subject_pq_pk);
        h.update(&self.sig_ed);
        h.update(&self.sig_pq);
        var out: [32]u8 = undefined;
        h.final(&out);
        return out;
    }

    pub fn signingPayload(self: *const HybridCertHopFull, out: *[144 + 32 + 1952]u8) void {
        @memcpy(out[0..144], std.mem.asBytes(&self.header));
        @memcpy(out[144 .. 144 + 32], &self.subject_ed_pk);
        @memcpy(out[144 + 32 ..], &self.subject_pq_pk);
    }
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
    repo_scope: []const u8,
) !HybridCertHopFull {
    var scope_hash: [32]u8 = undefined;
    Sha256.hash(repo_scope, &scope_hash, .{});

    var hop = HybridCertHopFull{
        .header = .{
            .depth = cap.depth,
            .max_depth = cap.max_depth,
            .node_tier = cap.node_tier,
            .rights = cap.rights,
            .cap_id = cap.cap_id,
            .parent_id = cap.parent_id,
            .sep_epoch = cap.sep_epoch,
            .issued_ns = cap.issued_ns,
            .expiry_ns = cap.expiry_ns,
            .min_rev_epoch = cap.min_rev_epoch,
            .parent_cert_sha256 = parent_digest,
            .repo_scope_sha256 = scope_hash,
            .nonce = @splat(@as(u8, @truncate(cap.cap_id))),
        },
        .subject_ed_pk = subject.ed.public_key.toBytes(),
        .subject_pq_pk = subject.pq.public_key.toBytes(),
        .sig_ed = undefined,
        .sig_pq = undefined,
    };

    var payload: [144 + 32 + 1952]u8 = undefined;
    hop.signingPayload(&payload);

    const ed_sig = try issuer.ed.sign(&payload, null);
    const pq_sig = try issuer.pq.signWithContext(&payload, null, SIG_CTX);
    hop.sig_ed = ed_sig.toBytes();
    hop.sig_pq = pq_sig.toBytes();
    return hop;
}

/// Full cryptographic + Z3-verified Malm policy chain verification for K hops (1 <= K <= 5).
fn verifyHybridChain(
    root_ed_pk: Ed25519.PublicKey,
    root_pq_pk: MLDSA65.PublicKey,
    hops: []const HybridCertHopFull,
    now_ns: u64,
    node_rev_epoch: u64,
    revoked_flags: []const bool,
) !bool {
    if (hops.len == 0 or hops.len > 5) return false;

    var cur_ed_pk = root_ed_pk;
    var cur_pq_pk = root_pq_pk;
    var expected_parent_digest: [32]u8 = @splat(0);
    var prev_cap: policy.MeshCap = undefined;

    for (hops, 0..) |*hop, i| {
        // 1. Verify parent SHA-256 chain link digest
        if (!std.mem.eql(u8, &hop.header.parent_cert_sha256, &expected_parent_digest)) return false;

        // 2. Verify classical Ed25519 signature + post-quantum FIPS 204 ML-DSA-65 signature
        var payload: [144 + 32 + 1952]u8 = undefined;
        hop.signingPayload(&payload);

        const ed_sig = Ed25519.Signature.fromBytes(hop.sig_ed);
        ed_sig.verify(&payload, cur_ed_pk) catch return false;

        const pq_sig = MLDSA65.Signature.fromBytes(hop.sig_pq) catch return false;
        pq_sig.verifyWithContext(&payload, cur_pq_pk, SIG_CTX) catch return false;

        // 3. Verify Z3-proved Malm capability policy invariants!
        const cur_cap = hop.header.toMeshCap();
        if (i == 0) {
            if (!policy.verify_root_cap(cur_cap, now_ns, node_rev_epoch, revoked_flags[0])) return false;
        } else {
            if (!policy.verify_link(prev_cap, cur_cap, now_ns, node_rev_epoch, revoked_flags[i - 1], revoked_flags[i])) return false;
        }

        // Advance issuer keys & digest to this verified hop's subject
        cur_ed_pk = Ed25519.PublicKey.fromBytes(hop.subject_ed_pk) catch return false;
        cur_pq_pk = MLDSA65.PublicKey.fromBytes(hop.subject_pq_pk) catch return false;
        expected_parent_digest = hop.digestBytes();
        prev_cap = cur_cap;
    }

    // Extra transitive check for 3-hop and 5-hop via Z3-proved verify_chain_3 / verify_chain_5
    if (hops.len == 3) {
        return policy.verify_chain_3(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            now_ns,
            node_rev_epoch,
            revoked_flags[0],
            revoked_flags[1],
            revoked_flags[2],
        );
    } else if (hops.len == 5) {
        return policy.verify_chain_5(
            hops[0].header.toMeshCap(),
            hops[1].header.toMeshCap(),
            hops[2].header.toMeshCap(),
            hops[3].header.toMeshCap(),
            hops[4].header.toMeshCap(),
            now_ns,
            node_rev_epoch,
            revoked_flags[0],
            revoked_flags[1],
            revoked_flags[2],
            revoked_flags[3],
            revoked_flags[4],
        );
    }
    return true;
}

pub fn main() !void {
    const pinned_p = pinCore(4); // Apple M1 Firestorm P-core 4

    const T0: u64 = 1_000_000_000;
    const NOW: u64 = T0 + 600_000_000_000; // T0 + 600s

    // Generate 5 real hybrid keypairs (M1 Air -> Builder -> Build-Relay -> Burst-GPU -> Sub-Task)
    var kps: [5]HybridKeyPair = undefined;
    for (0..5) |i| {
        kps[i] = try HybridKeyPair.generateSeeded(@as(u8, @intCast(0x10 + i)));
    }

    // Also generate ML-DSA-44, ECDSA P-256 (SEP/Secure Enclave), and X-Wing KEM keypairs
    const mldsa44_kp = try MLDSA44.KeyPair.generateDeterministic(@splat(0x44));
    const p256_kp = try EcdsaP256.KeyPair.generateDeterministic(@splat(0x25));
    const xwing_kp = try XWing.KeyPair.generateDeterministic(@splat(0x76));
    const xwing_enc_seed: [XWing.encaps_seed_length]u8 = @splat(0x99);

    // Derive valid 5-hop attenuated capability chain using Z3-proved Malm `derive_attenuated_cap`!
    const root_cap = policy.MeshCap{
        .cap_id = 1,
        .parent_id = 0,
        .sep_epoch = 42,
        .rights = policy.RIGHT_ALL_MASK,
        .issued_ns = T0,
        .expiry_ns = T0 + policy.MESH_MAX_TTL_NS,
        .depth = 0,
        .max_depth = 5,
        .min_rev_epoch = 1,
        .node_tier = policy.TIER_PERSONAL,
    };

    const c1 = policy.derive_attenuated_cap(
        root_cap,
        2,
        policy.RIGHT_READ_FS | policy.RIGHT_WRITE_FS | policy.RIGHT_EXEC_BAZEL | policy.RIGHT_MOUNT_REPO | policy.RIGHT_CRDT_SYNC | policy.RIGHT_DELEGATE | policy.RIGHT_GPU_BURST,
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
        T0,
        T0 + 3_600_000_000_000, // 1 h
        4,
        policy.TIER_BURST,
        NOW,
        1,
    ) orelse unreachable;

    // Sign all 5 hybrid hops cryptographically
    var chain: [5]HybridCertHopFull = undefined;
    chain[0] = try signHop(&kps[0], &kps[0], root_cap, @splat(0), "*");
    chain[1] = try signHop(&kps[0], &kps[1], c1, chain[0].digestBytes(), "guix/*");
    chain[2] = try signHop(&kps[1], &kps[2], c2, chain[1].digestBytes(), "guix/desktop/build/biogate");
    chain[3] = try signHop(&kps[2], &kps[3], c3, chain[2].digestBytes(), "guix/desktop/build/biogate:bazel");
    chain[4] = try signHop(&kps[3], &kps[4], c4, chain[3].digestBytes(), "guix/desktop/build/biogate:exec");

    const no_revs = [_]bool{ false, false, false, false, false };

    // ==================== ADVERSARIAL & BIOGATE SELF-TESTS ====================
    var tests_passed: u32 = 0;
    // 1. Valid 1-hop, 3-hop, 5-hop chains pass
    if (!try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..1], NOW, 1, no_revs[0..1])) return error.Valid1HopFailed;
    if (!try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..3], NOW, 1, no_revs[0..3])) return error.Valid3HopFailed;
    if (!try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..5], NOW, 1, no_revs[0..5])) return error.Valid5HopFailed;
    tests_passed += 3;

    // 2. Tampered ML-DSA-65 signature byte -> REJECTED
    var bad_sig_chain = chain;
    bad_sig_chain[2].sig_pq[100] ^= 0x01;
    if (try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, bad_sig_chain[0..3], NOW, 1, no_revs[0..3])) return error.TamperedPqSigAccepted;
    tests_passed += 1;

    // 3. Tampered Ed25519 signature byte -> REJECTED
    var bad_ed_chain = chain;
    bad_ed_chain[1].sig_ed[0] ^= 0x80;
    if (try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, bad_ed_chain[0..3], NOW, 1, no_revs[0..3])) return error.TamperedEdSigAccepted;
    tests_passed += 1;

    // 4. Revoked intermediate ancestor (hop 2 revoked) invalidates 5-hop chain -> REJECTED
    const rev_mid = [_]bool{ false, false, true, false, false };
    if (try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..5], NOW, 1, rev_mid[0..5])) return error.RevokedMidAccepted;
    tests_passed += 1;

    // 5. Monotonic revocation epoch fence (node_rev_epoch bumped to 2) -> REJECTED
    if (try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..3], NOW, 2, no_revs[0..3])) return error.StaleEpochAccepted;
    tests_passed += 1;

    // 6. Escalated rights signed by compromised intermediate (adding RIGHT_CRDT_SYNC on burst tier) -> REJECTED by Z3 Malm policy!
    var bad_rights_cap = c3;
    bad_rights_cap.rights = policy.RIGHT_READ_FS | policy.RIGHT_CRDT_SYNC; // forbidden on burst!
    // Note: construct a signed hop with raw header bypassing MeshCap invariant check at signing time
    var bad_rights_chain = chain;
    bad_rights_chain[3] = try signHop(&kps[2], &kps[3], policy.MeshCap{
        .cap_id = 99,
        .parent_id = c2.cap_id,
        .sep_epoch = c2.sep_epoch,
        .rights = c2.rights | policy.RIGHT_WRITE_FS, // parent c2 lacks RIGHT_WRITE_FS!
        .issued_ns = c2.issued_ns,
        .expiry_ns = c2.expiry_ns,
        .depth = 3,
        .max_depth = 4,
        .min_rev_epoch = 1,
        .node_tier = policy.TIER_BURST,
    }, chain[2].digestBytes(), "evil");
    if (try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, bad_rights_chain[0..4], NOW, 1, no_revs[0..4])) return error.EscalatedRightsAccepted;
    tests_passed += 1;

    // 7. BiogateMeshState integration test (cold-boot -> reject mock -> SEP mint -> authorize -> revoke -> reject)
    var bstate = policy.mesh_state_init();
    if (policy.mint_root_mesh_cap(&bstate, policy.AUTH_SEP)) return error.ColdBootBypass;
    _ = policy.clear_cold_boot(&bstate);
    if (policy.mint_root_mesh_cap(&bstate, policy.AUTH_MOCK)) return error.MockAccepted;
    if (!policy.mint_root_mesh_cap(&bstate, policy.AUTH_SEP)) return error.SepMintFailed;
    bstate.now_ns = NOW;
    if (!policy.authorize_mesh_rpc(&bstate, c2, policy.RIGHT_EXEC_BAZEL | policy.RIGHT_GPU_BURST, false)) return error.ValidRpcRejected;
    if (!policy.bump_revocation_epoch(&bstate, 2)) return error.RevBumpFailed;
    if (policy.authorize_mesh_rpc(&bstate, c2, policy.RIGHT_EXEC_BAZEL, false)) return error.PostRevRpcAccepted;
    tests_passed += 1;

    // ==================== PRIMITIVE & CHAIN BENCHMARKS (P-CORE 4) ====================
    const N_PRIM: usize = 200;
    const N_FAST: usize = 2000;
    var samples_prim: [N_PRIM]u64 = undefined;
    var samples_fast: [N_FAST]u64 = undefined;

    var sample_payload: [144 + 32 + 1952]u8 = undefined;
    chain[1].signingPayload(&sample_payload);
    var cert_wire_buf: [HybridCertHopFull.wire_size]u8 = @splat(0x5A);

    // SHA-256 (5,485 B full hybrid cert)
    for (0..N_FAST) |i| {
        const t0 = nowNs();
        var digest: [32]u8 = undefined;
        Sha256.hash(&cert_wire_buf, &digest, .{});
        std.mem.doNotOptimizeAway(&digest);
        samples_fast[i] = nowNs() - t0;
    }
    const st_sha256 = computeStats(&samples_fast);

    // BLAKE3 (5,485 B full hybrid cert)
    for (0..N_FAST) |i| {
        const t0 = nowNs();
        var digest: [32]u8 = undefined;
        Blake3.hash(&cert_wire_buf, &digest, .{});
        std.mem.doNotOptimizeAway(&digest);
        samples_fast[i] = nowNs() - t0;
    }
    const st_blake3 = computeStats(&samples_fast);

    // Ed25519 sign & verify
    const ed_sig_ref = try kps[0].ed.sign(&sample_payload, null);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const s = try kps[0].ed.sign(&sample_payload, null);
        std.mem.doNotOptimizeAway(&s);
        samples_prim[i] = nowNs() - t0;
    }
    const st_ed_sign = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        try ed_sig_ref.verify(&sample_payload, kps[0].ed.public_key);
        samples_prim[i] = nowNs() - t0;
    }
    const st_ed_verify = computeStats(&samples_prim);

    // ECDSA P-256 (Apple M1 SEP / iPhone Secure Enclave WebAuthn root verify)
    const p256_sig_ref = try p256_kp.sign(&sample_payload, null);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        try p256_sig_ref.verify(&sample_payload, p256_kp.public_key);
        samples_prim[i] = nowNs() - t0;
    }
    const st_p256_verify = computeStats(&samples_prim);

    // ML-DSA-44 sign & verify
    const dsa44_sig_ref = try mldsa44_kp.signWithContext(&sample_payload, null, SIG_CTX);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const s = try mldsa44_kp.signWithContext(&sample_payload, null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s);
        samples_prim[i] = nowNs() - t0;
    }
    const st_dsa44_sign = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        try dsa44_sig_ref.verifyWithContext(&sample_payload, mldsa44_kp.public_key, SIG_CTX);
        samples_prim[i] = nowNs() - t0;
    }
    const st_dsa44_verify = computeStats(&samples_prim);

    // ML-DSA-65 sign & verify (REAL NIST FIPS 204!)
    const dsa65_sig_ref = try kps[0].pq.signWithContext(&sample_payload, null, SIG_CTX);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const s = try kps[0].pq.signWithContext(&sample_payload, null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s);
        samples_prim[i] = nowNs() - t0;
    }
    const st_dsa65_sign = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        try dsa65_sig_ref.verifyWithContext(&sample_payload, kps[0].pq.public_key, SIG_CTX);
        samples_prim[i] = nowNs() - t0;
    }
    const st_dsa65_verify = computeStats(&samples_prim);

    // Hybrid (Ed25519 + ML-DSA-65) sign & verify
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const s1 = try kps[0].ed.sign(&sample_payload, null);
        const s2 = try kps[0].pq.signWithContext(&sample_payload, null, SIG_CTX);
        std.mem.doNotOptimizeAway(&s1);
        std.mem.doNotOptimizeAway(&s2);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hyb_sign = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        try ed_sig_ref.verify(&sample_payload, kps[0].ed.public_key);
        try dsa65_sig_ref.verifyWithContext(&sample_payload, kps[0].pq.public_key, SIG_CTX);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hyb_verify = computeStats(&samples_prim);

    // X-Wing Hybrid KEM (ML-KEM-768 + X25519) encaps & decaps
    const xwing_enc_ref = try xwing_kp.public_key.encapsDeterministic(&xwing_enc_seed);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const e = try xwing_kp.public_key.encapsDeterministic(&xwing_enc_seed);
        std.mem.doNotOptimizeAway(&e);
        samples_prim[i] = nowNs() - t0;
    }
    const st_xwing_encaps = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ss = try xwing_kp.secret_key.decaps(&xwing_enc_ref.ciphertext);
        std.mem.doNotOptimizeAway(&ss);
        samples_prim[i] = nowNs() - t0;
    }
    const st_xwing_decaps = computeStats(&samples_prim);

    // Pure Z3-verified Malm 5-hop policy check alone (no crypto)
    for (0..N_FAST) |i| {
        const t0 = nowNs();
        const ok = policy.verify_chain_5(root_cap, c1, c2, c3, c4, NOW, 1, false, false, false, false, false);
        std.mem.doNotOptimizeAway(ok);
        samples_fast[i] = nowNs() - t0;
    }
    const st_malm_5hop = computeStats(&samples_fast);

    // Full end-to-end 1-hop, 3-hop, 5-hop hybrid chain verification (P-core 4)
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..1], NOW, 1, no_revs[0..1]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop1_p = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..3], NOW, 1, no_revs[0..3]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop3_p = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..5], NOW, 1, no_revs[0..5]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop5_p = computeStats(&samples_prim);

    // Icestorm E-core (core 0) comparison for 1-hop, 3-hop, 5-hop
    const pinned_e = pinCore(0);
    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..1], NOW, 1, no_revs[0..1]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop1_e = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..3], NOW, 1, no_revs[0..3]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop3_e = computeStats(&samples_prim);

    for (0..N_PRIM) |i| {
        const t0 = nowNs();
        const ok = try verifyHybridChain(kps[0].ed.public_key, kps[0].pq.public_key, chain[0..5], NOW, 1, no_revs[0..5]);
        std.mem.doNotOptimizeAway(ok);
        samples_prim[i] = nowNs() - t0;
    }
    const st_hop5_e = computeStats(&samples_prim);

    // Format console report (split into <=16-arg chunks to stay under Zig's 32-arg fmt cap)
    var out_buf: [16384]u8 = undefined;
    var out_pos: usize = 0;
    const appendOut = struct {
        fn f(buf: []u8, pos: *usize, comptime fmt: []const u8, args: anytype) !void {
            const s = try std.fmt.bufPrint(buf[pos.*..], fmt, args);
            pos.* += s.len;
        }
    }.f;

    try appendOut(&out_buf, &out_pos,
        \\=== SKARGARD NATIVE M1 AIR POST-QUANTUM CAPABILITY BENCHMARK (Zig 0.17.1 + Z3 Malm) ===
        \\Core Affinity: P-core4={any}, E-core0={any} | Adversarial & Biogate Self-Tests: {d}/9 PASSED
        \\
        \\Wire Framing Sizes (Exact comptime bytes):
        \\  MeshCertHeader                 : {d} B
        \\  ML-DSA-65 PK / Sig (FIPS 204)  : {d} B / {d} B
        \\  ML-DSA-44 PK / Sig (FIPS 204)  : {d} B / {d} B
        \\  Ed25519 PK / Sig               : {d} B / {d} B
        \\  X-Wing (ML-KEM-768+X25519) EK/CT: {d} B / {d} B
        \\
    , .{
        pinned_p,
        pinned_e,
        tests_passed,
        @sizeOf(MeshCertHeader),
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
        \\  Hybrid Hop (Keyhive PK-cached) : {d} B (1-hop={d} B, 3-hop={d} B, 5-hop={d} B)
        \\  Classical Ed25519-only Hop     : {d} B (1-hop={d} B, 3-hop={d} B, 5-hop={d} B)
        \\
        \\Primitive Benchmarks on Apple M1 Firestorm P-core (N={d}/{d}, ReleaseFast):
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
        N_PRIM,
        N_FAST,
    });
    try appendOut(&out_buf, &out_pos,
        \\  SHA-256 (5,501 B cert)         : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  BLAKE3  (5,501 B cert)         : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Ed25519 Sign                   : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Ed25519 Verify                 : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ECDSA P-256 Verify (SEP/iPhone): p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\
    , .{
        st_sha256.p50_us, st_sha256.p95_us, st_sha256.ops_per_sec,
        st_blake3.p50_us, st_blake3.p95_us, st_blake3.ops_per_sec,
        st_ed_sign.p50_us, st_ed_sign.p95_us, st_ed_sign.ops_per_sec,
        st_ed_verify.p50_us, st_ed_verify.p95_us, st_ed_verify.ops_per_sec,
        st_p256_verify.p50_us, st_p256_verify.p95_us, st_p256_verify.ops_per_sec,
    });
    try appendOut(&out_buf, &out_pos,
        \\  ML-DSA-44 Sign                 : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ML-DSA-44 Verify               : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ML-DSA-65 Sign   (FIPS 204)    : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  ML-DSA-65 Verify (FIPS 204)    : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Hybrid (Ed25519+ML-DSA-65) Sign: p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\
    , .{
        st_dsa44_sign.p50_us, st_dsa44_sign.p95_us, st_dsa44_sign.ops_per_sec,
        st_dsa44_verify.p50_us, st_dsa44_verify.p95_us, st_dsa44_verify.ops_per_sec,
        st_dsa65_sign.p50_us, st_dsa65_sign.p95_us, st_dsa65_sign.ops_per_sec,
        st_dsa65_verify.p50_us, st_dsa65_verify.p95_us, st_dsa65_verify.ops_per_sec,
        st_hyb_sign.p50_us, st_hyb_sign.p95_us, st_hyb_sign.ops_per_sec,
    });
    try appendOut(&out_buf, &out_pos,
        \\  Hybrid (Ed25519+ML-DSA-65) Ver : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  X-Wing (ML-KEM-768+X25519) Enc : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  X-Wing (ML-KEM-768+X25519) Dec : p50={d:.2} us  p95={d:.2} us  ({d:.0} ops/s)
        \\  Z3-Malm verify_chain_5 (policy): p50={d:.3} us  p95={d:.3} us  ({d:.0} ops/s)
        \\
        \\End-to-End Hybrid Capability Chain Verify (SHA-256 + Ed25519 + ML-DSA-65 + Z3 Malm Policy):
        \\
    , .{
        st_hyb_verify.p50_us, st_hyb_verify.p95_us, st_hyb_verify.ops_per_sec,
        st_xwing_encaps.p50_us, st_xwing_encaps.p95_us, st_xwing_encaps.ops_per_sec,
        st_xwing_decaps.p50_us, st_xwing_decaps.p95_us, st_xwing_decaps.ops_per_sec,
        st_malm_5hop.p50_us, st_malm_5hop.p95_us, st_malm_5hop.ops_per_sec,
    });
    try appendOut(&out_buf, &out_pos,
        \\  1-Hop Chain [P-core 4]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  3-Hop Chain [P-core 4]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  5-Hop Chain [P-core 4]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  1-Hop Chain [E-core 0]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  3-Hop Chain [E-core 0]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\  5-Hop Chain [E-core 0]         : p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  ({d:.0} chains/s)
        \\
    , .{
        st_hop1_p.p50_us, st_hop1_p.p95_us, st_hop1_p.p99_us, st_hop1_p.ops_per_sec,
        st_hop3_p.p50_us, st_hop3_p.p95_us, st_hop3_p.p99_us, st_hop3_p.ops_per_sec,
        st_hop5_p.p50_us, st_hop5_p.p95_us, st_hop5_p.p99_us, st_hop5_p.ops_per_sec,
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
        \\  "self_tests_passed": {d},
        \\  "pinned_p_core": {any},
        \\  "pinned_e_core": {any},
        \\  "wire_bytes": {{
        \\    "header_bytes": {d},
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
        tests_passed,
        pinned_p,
        pinned_e,
        @sizeOf(MeshCertHeader),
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
        \\    "ed25519_verify_p50_us": {d:.3},
        \\    "ecdsa_p256_verify_p50_us": {d:.3},
        \\    "mldsa44_sign_p50_us": {d:.3},
        \\    "mldsa44_verify_p50_us": {d:.3},
        \\    "mldsa65_sign_p50_us": {d:.3},
        \\    "mldsa65_verify_p50_us": {d:.3},
        \\    "hybrid_mldsa65_ed25519_sign_p50_us": {d:.3},
        \\    "hybrid_mldsa65_ed25519_verify_p50_us": {d:.3},
        \\    "xwing_encaps_p50_us": {d:.3},
        \\    "xwing_decaps_p50_us": {d:.3},
        \\    "malm_policy_5hop_p50_us": {d:.4}
        \\  }},
        \\
    , .{
        st_sha256.p50_us,
        st_blake3.p50_us,
        st_ed_sign.p50_us,
        st_ed_verify.p50_us,
        st_p256_verify.p50_us,
        st_dsa44_sign.p50_us,
        st_dsa44_verify.p50_us,
        st_dsa65_sign.p50_us,
        st_dsa65_verify.p50_us,
        st_hyb_sign.p50_us,
        st_hyb_verify.p50_us,
        st_xwing_encaps.p50_us,
        st_xwing_decaps.p50_us,
        st_malm_5hop.p50_us,
    });
    try appendOut(&json_buf, &jpos,
        \\  "chains": {{
        \\    "hop1_full_verify_p50_us": {d:.3},
        \\    "hop3_full_verify_p50_us": {d:.3},
        \\    "hop5_full_verify_p50_us": {d:.3},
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
        st_hop1_e.p50_us,
        st_hop3_e.p50_us,
        st_hop5_e.p50_us,
    });
    writeFileAll("bench_metrics.json", json_buf[0..jpos]);
}
