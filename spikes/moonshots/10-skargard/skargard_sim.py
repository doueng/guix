#!/usr/bin/env python3
"""
SKARGARD (Project 10) — CapTP Latency Model [I/H] + Offline Keyhive Merkle-CRDT Mesh Model [I/H]

NOTE ON EVIDENCE CLASSIFICATION (Audit Fix C1):
  Everything computed by this Python script is a MODELLED simulation [I]/[H] (no network sockets,
  no live QUIC/CapTP stack, keyed HMAC-SHA256 authentication modelling the real Ed25519+ML-DSA-65
  signatures benchmarked in `skargard_bench.zig`). Only the imported `bench_metrics.json` crypto
  timings and the observed `ping -c 20 guix-builder.tailbf68ad.ts.net` RTT baseline (44.91 ms avg)
  are Measured [M].

Post-Audit Fixes Implemented (C1, M3, M4, M7, M8, Experiment 3):
  1. Unified two-tier revocation semantics matching `cap_mesh_core.malm`, `skargard_bench.zig`,
     and `skargard_cap.qnt`:
       - Routine per-cap/cascading revocation uses the causal tombstone set (`ancestors & revoked_ids`)
         and does NOT bump `root_fence_epoch` -> all 43 honest offline flight ops survive!
       - Emergency global root-compromise fence checks `cert.min_root_epoch >= self.root_fence_epoch`
         identically to Z3-verified `cap_mesh_core.malm` (tested in dedicated emergency fence scenario).
  2. Real keyed HMAC-SHA256 signatures on certs, tombstones, AND Merkle-CRDT ops, plus real
     `cert.issuer == parent.subject` verification (rejects forged/spoofed ops and forged certs!).
  3. NEVER stores or gossips rejected forgeries: `authorize_rpc` verifies before admitting, and
     `sync_from` validates certs/tombstones before inserting -> landing delta contains ZERO forgeries.
  4. Hierarchical resource-scope attenuation (`scope_mask` bitmask + `scope_prefix` path containment),
     matching `cap_mesh_core.malm` and `skargard_bench.zig`.
  5. Distinct, non-shadowed attack branches (escalation attacks tested against unrevoked caps +
     partitioned laptop window honestly demonstrated before tombstone sync).
  6. CapTP model parameterized by real `ping` baseline (44.91 ms +/- 1.11 ms) and compares against
     BOTH naive 4-RTT (re-sending chain) AND session-cached 4-RTT (sending chain once).
"""

from __future__ import annotations

import hashlib
import hmac
import json
import random
import statistics
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

# ---- Rights Bitmask (exact mirror of cap_mesh_core.malm) ----
RIGHT_READ_FS = 1
RIGHT_WRITE_FS = 2
RIGHT_EXEC_BAZEL = 4
RIGHT_MOUNT_REPO = 8
RIGHT_CRDT_SYNC = 16
RIGHT_DELEGATE = 32
RIGHT_GPU_BURST = 64
RIGHT_BIO_MINT = 128
RIGHT_ALL_MASK = 255
BURST_FORBIDDEN_MASK = RIGHT_CRDT_SYNC | RIGHT_BIO_MINT  # 144

# ---- Resource-Scope Bitmask (exact mirror of cap_mesh_core.malm) ----
SCOPE_PUBLIC_REPO = 1
SCOPE_GUIX_BUILD = 2
SCOPE_GPU_COMPUTE = 4
SCOPE_SECOND_BRAIN = 8
SCOPE_SOCRATIC = 16
SCOPE_VIRKE_FACTS = 32
SCOPE_LOCAL_SECRETS = 64
SCOPE_ALL_MASK = 127
BUILDER_ALLOWED_SCOPE_MASK = 63
BURST_ALLOWED_SCOPE_MASK = 7
BURST_FORBIDDEN_SCOPE_MASK = 120

TIER_PERSONAL = 0
TIER_BUILDER = 1
TIER_BURST = 2

MAX_DELEGATION_DEPTH = 5
MESH_MAX_TTL_S = 24 * 3600
BURST_MAX_TTL_S = 4 * 3600


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def scope_prefix_contains(parent_prefix: str, child_prefix: str) -> bool:
    """Exact mirror of skargard_bench.zig scopePrefixContains."""
    if ".." in parent_prefix or ".." in child_prefix:
        return False
    if parent_prefix == "":
        return True
    if len(child_prefix) < len(parent_prefix):
        return False
    if not child_prefix.startswith(parent_prefix):
        return False
    if len(child_prefix) == len(parent_prefix):
        return True
    if parent_prefix[-1] in ("/", ":"):
        return True
    return child_prefix[len(parent_prefix)] in ("/", ":")


def load_bench_metrics(path: Path) -> Dict[str, Any]:
    if not path.exists():
        raise FileNotFoundError(
            f"Missing {path}. Run skargard_bench first so crypto inputs come from real M1 runs!"
        )
    with path.open("r", encoding="utf-8") as f:
        return json.load(f)


# ==============================================================================
# MODEL 1 [I/H]: CapTP Promise Pipelining (1 RTT) vs Sequential RPC (4 RTTs)
# ==============================================================================

def simulate_captp_workflow(
    metrics: Dict[str, Any],
    label: str,
    rtt_mean_ms: float,
    rtt_jitter_ms: float,
    bandwidth_mbps: float,
    trials: int = 1000,
    seed: int = 0x5CA1A9D,
) -> Dict[str, Any]:
    """
    Analytical/Monte-Carlo latency model [I/H] (no sockets or real CapTP/QUIC code).
    Uses measured [M] Zig M1 crypto timings from `bench_metrics.json`.
    Compares CapTP 1-RTT against BOTH:
      - naive_4rtt: sends cert chain on each of the 4 calls
      - session_4rtt: sends cert chain ONCE on call 1, 8-byte handle on calls 2..4 (fairer baseline!)
    """
    rng = random.Random(seed)

    hybrid_sign_ms = metrics["primitives"]["hybrid_mldsa65_ed25519_sign_p50_us"] / 1000.0
    hybrid_verify_wire_ms = metrics["primitives"]["hybrid_mldsa65_ed25519_verify_wire_p50_us"] / 1000.0
    hybrid_verify_cached_ms = metrics["primitives"]["hybrid_mldsa65_ed25519_verify_cached_p50_us"] / 1000.0
    chain_3hop_full_ms = metrics["chains"]["hop3_full_verify_p50_us"] / 1000.0
    chain_3hop_cached_ms = metrics["chains"]["hop3_cached_verify_p50_us"] / 1000.0
    hop_wire_uncached_b = metrics["wire_bytes"]["cert_hop_full_bytes"]
    hop_wire_cached_b = metrics["wire_bytes"]["cert_hop_pk_cached_bytes"]

    # Assumed [H] remote dispatch overhead (excluding actual Bazel compile work):
    local_dispatch_ms = 0.40 + 0.60 + 0.15

    naive_tx_bytes_cached = (
        (256 + hop_wire_cached_b)
        + (256 + 2 * hop_wire_cached_b)
        + (256 + 2 * hop_wire_cached_b)
        + (256 + 4096)
    )
    # Fairer session-cached 4-RTT baseline (sends 2-hop cert ONCE, then 64 B handle refs):
    session_4rtt_tx_bytes_cached = (
        (256 + 2 * hop_wire_cached_b)
        + (256 + 64)
        + (256 + 64)
        + (256 + 4096)
    )
    captp_tx_bytes_cached = 256 + 2 * hop_wire_cached_b + 4 * 64 + 4096
    captp_tx_bytes_uncached = 256 + 2 * hop_wire_uncached_b + 4 * 64 + 4096

    def serialization_ms(nbytes: int) -> float:
        return (nbytes * 8.0) / (bandwidth_mbps * 1_000_000.0) * 1000.0

    # Crypto work using measured [M] timings:
    naive_crypto_ms = hybrid_sign_ms + 6.0 * hybrid_verify_cached_ms
    session_4rtt_crypto_ms = hybrid_sign_ms + 2.0 * hybrid_verify_cached_ms
    captp_crypto_cached_ms = hybrid_sign_ms + 2.0 * hybrid_verify_cached_ms
    captp_crypto_wire_ms = hybrid_sign_ms + 2.0 * hybrid_verify_wire_ms

    naive_samples: List[float] = []
    session4_samples: List[float] = []
    captp_samples: List[float] = []

    for _ in range(trials):
        def sample_rtt() -> float:
            return max(5.0, rng.uniform(rtt_mean_ms - rtt_jitter_ms, rtt_mean_ms + rtt_jitter_ms))

        rtts_4 = sample_rtt() + sample_rtt() + sample_rtt() + sample_rtt()
        rtt_1 = sample_rtt()

        naive_samples.append(rtts_4 + naive_crypto_ms + local_dispatch_ms + serialization_ms(naive_tx_bytes_cached))
        session4_samples.append(rtts_4 + session_4rtt_crypto_ms + local_dispatch_ms + serialization_ms(session_4rtt_tx_bytes_cached))
        captp_samples.append(rtt_1 + captp_crypto_cached_ms + local_dispatch_ms + serialization_ms(captp_tx_bytes_cached))

    def stats(xs: List[float]) -> Dict[str, float]:
        s = sorted(xs)
        n = len(s)
        return {
            "min_ms": round(s[0], 3),
            "p50_ms": round(s[n // 2], 3),
            "p95_ms": round(s[int(n * 0.95)], 3),
            "p99_ms": round(s[int(n * 0.99)], 3),
            "max_ms": round(s[-1], 3),
            "mean_ms": round(statistics.mean(s), 3),
        }

    n_st = stats(naive_samples)
    s4_st = stats(session4_samples)
    c_st = stats(captp_samples)

    return {
        "evidence_tag": "I/H (modelled; crypto timings [M] from skargard_bench.zig)",
        "regime": label,
        "trials": trials,
        "naive_4rtt": n_st,
        "session_4rtt": s4_st,
        "captp_1rtt": c_st,
        "speedup_vs_naive_p50": round(n_st["p50_ms"] / c_st["p50_ms"], 2),
        "speedup_vs_session4_p50": round(s4_st["p50_ms"] / c_st["p50_ms"], 2),
        "saved_ms_vs_session4_p50": round(s4_st["p50_ms"] - c_st["p50_ms"], 3),
        "crypto_ms_captp_cached": round(captp_crypto_cached_ms, 3),
        "crypto_ms_captp_wire": round(captp_crypto_wire_ms, 3),
        "crypto_pct_of_captp_p50": round(100.0 * captp_crypto_cached_ms / c_st["p50_ms"], 2),
        "wire_bytes_naive_cached": naive_tx_bytes_cached,
        "wire_bytes_session4_cached": session_4rtt_tx_bytes_cached,
        "wire_bytes_captp_cached": captp_tx_bytes_cached,
        "wire_bytes_captp_uncached": captp_tx_bytes_uncached,
        "ref_chain_3hop_full_ms": round(chain_3hop_full_ms, 3),
        "ref_chain_3hop_cached_ms": round(chain_3hop_cached_ms, 3),
    }


# ==============================================================================
# MODEL 2 [I/H]: 10-Hour Flight Offline Partition + Keyhive Revocation + CRDT Sync
# ==============================================================================

class KeyRegistry:
    """Models per-principal signing keys (keyed HMAC-SHA256) so certs, tombstones, and ops
    undergo genuine cryptographic issuer verification (real Ed25519+ML-DSA-65 is in Zig)."""

    def __init__(self) -> None:
        self._keys: Dict[str, bytes] = {}
        self.root_principals: Set[str] = set()

    def register(self, principal: str, is_root: bool = False) -> bytes:
        key = hashlib.sha256(f"SKARGARD-PRINCIPAL-KEY-V1|{principal}".encode()).digest()
        self._keys[principal] = key
        if is_root:
            self.root_principals.add(principal)
        return key

    def sign(self, principal: str, domain: bytes, payload: bytes) -> str:
        key = self._keys[principal]
        return hmac.new(key, domain + b"\x00" + payload, hashlib.sha256).hexdigest()

    def verify(self, principal: str, domain: bytes, payload: bytes, sig_hex: str) -> bool:
        key = self._keys.get(principal)
        if key is None or not sig_hex:
            return False
        expected = hmac.new(key, domain + b"\x00" + payload, hashlib.sha256).hexdigest()
        return hmac.compare_digest(expected, sig_hex)


@dataclass(frozen=True)
class Cert:
    cap_id: int
    parent_id: int
    ancestors: Tuple[int, ...]
    issuer: str
    subject: str
    rights: int
    scope_mask: int
    issued_s: int
    expiry_s: int
    depth: int
    max_depth: int
    min_root_epoch: int
    node_tier: int
    sep_epoch: int
    scope_prefix: str
    parent_digest: str = ""
    signature: str = ""
    digest: str = ""

    def canonical_payload(self) -> bytes:
        return (
            f"{self.cap_id}|{self.parent_id}|{self.ancestors}|{self.issuer}|{self.subject}|"
            f"{self.rights}|{self.scope_mask}|{self.issued_s}|{self.expiry_s}|{self.depth}|"
            f"{self.max_depth}|{self.min_root_epoch}|{self.node_tier}|{self.sep_epoch}|"
            f"{self.scope_prefix}|{self.parent_digest}"
        ).encode()

    def sign_with(self, keys: KeyRegistry, signer: Optional[str] = None) -> "Cert":
        payload = self.canonical_payload()
        sig = keys.sign(signer or self.issuer, b"skargard-cert-v1", payload)
        dig = sha256_hex(payload + b"|" + sig.encode())
        return Cert(
            cap_id=self.cap_id,
            parent_id=self.parent_id,
            ancestors=self.ancestors,
            issuer=self.issuer,
            subject=self.subject,
            rights=self.rights,
            scope_mask=self.scope_mask,
            issued_s=self.issued_s,
            expiry_s=self.expiry_s,
            depth=self.depth,
            max_depth=self.max_depth,
            min_root_epoch=self.min_root_epoch,
            node_tier=self.node_tier,
            sep_epoch=self.sep_epoch,
            scope_prefix=self.scope_prefix,
            parent_digest=self.parent_digest,
            signature=sig,
            digest=dig,
        )


@dataclass(frozen=True)
class RevocationTombstone:
    target_cap_id: int
    revoker: str
    issued_s: int
    reason: str
    signature: str

    def payload(self) -> bytes:
        return f"REV|{self.target_cap_id}|{self.revoker}|{self.issued_s}|{self.reason}".encode()


@dataclass(frozen=True)
class MerkleOp:
    op_id: str
    parents: Tuple[str, ...]
    author: str
    cap_id: int
    domain: str
    entity_key: str
    hlc_s: int
    payload: Tuple[Tuple[str, Any], ...]
    signature: str
    op_hash: str

    def signing_bytes(self) -> bytes:
        return json.dumps(
            {
                "op_id": self.op_id,
                "parents": self.parents,
                "author": self.author,
                "cap_id": self.cap_id,
                "domain": self.domain,
                "entity_key": self.entity_key,
                "hlc_s": self.hlc_s,
                "payload": self.payload,
            },
            sort_keys=True,
        ).encode()


def make_op(
    keys: KeyRegistry,
    op_id: str,
    parents: List[str],
    author: str,
    cap_id: int,
    domain: str,
    entity_key: str,
    hlc_s: int,
    payload_dict: Dict[str, Any],
    signer_override: Optional[str] = None,
) -> MerkleOp:
    p_tuple = tuple(sorted(parents))
    items = tuple(sorted(payload_dict.items()))
    stub = MerkleOp(
        op_id=op_id,
        parents=p_tuple,
        author=author,
        cap_id=cap_id,
        domain=domain,
        entity_key=entity_key,
        hlc_s=hlc_s,
        payload=items,
        signature="",
        op_hash="",
    )
    raw = stub.signing_bytes()
    sig = keys.sign(signer_override or author, b"skargard-op-v1", raw)
    return MerkleOp(
        op_id=op_id,
        parents=p_tuple,
        author=author,
        cap_id=cap_id,
        domain=domain,
        entity_key=entity_key,
        hlc_s=hlc_s,
        payload=items,
        signature=sig,
        op_hash=sha256_hex(raw + b"|" + sig.encode()),
    )


class MeshNode:
    def __init__(self, name: str, tier: int, keys: KeyRegistry):
        self.name = name
        self.tier = tier
        self.keys = keys
        self.certs: Dict[int, Cert] = {}
        self.revoked_ids: Set[int] = set()
        self.tombstones: Dict[int, RevocationTombstone] = {}
        # Emergency root-compromise fence (ONLY bumped on total root compromise; NOT on routine burst revocation!)
        self.root_fence_epoch: int = 1
        self.ops: Dict[str, MerkleOp] = {}
        self.heads: Set[str] = set()

    def install_root(self, cert: Cert) -> None:
        ok, reason = self.verify_cert_chain(cert, cert.issued_s, enforce_time=False)
        if not ok:
            raise ValueError(f"Refusing to install invalid root cert: {reason}")
        self.certs[cert.cap_id] = cert

    def _verify_cert_struct_and_chain(
        self,
        cert: Cert,
        now_s: int,
        enforce_time: bool = True,
        enforce_revocations: bool = True,
        candidate_certs: Optional[Dict[int, Cert]] = None,
    ) -> Tuple[bool, str]:
        """Unified mirror of Z3-verified cap_mesh_core.malm + skargard_bench.zig + skargard_cap.qnt."""
        # 1. Verify cryptographic signature by claimed issuer FIRST
        if not self.keys.verify(cert.issuer, b"skargard-cert-v1", cert.canonical_payload(), cert.signature):
            return False, "INVALID_CERT_SIGNATURE"
        expected_digest = sha256_hex(cert.canonical_payload() + b"|" + cert.signature.encode())
        if cert.digest != expected_digest:
            return False, "CERT_DIGEST_MISMATCH"

        # 2. Structural bounds, rights mask, scope mask, and tier TTL caps (matches cap_mesh_core.malm verify-link!)
        if cert.node_tier > TIER_BURST or cert.max_depth > MAX_DELEGATION_DEPTH or cert.depth > cert.max_depth:
            return False, "DEPTH_OR_TIER_BOUNDS"
        if (cert.rights & RIGHT_ALL_MASK) != cert.rights:
            return False, "UNKNOWN_RIGHT_BITS"
        if cert.scope_mask == 0 or (cert.scope_mask & SCOPE_ALL_MASK) != cert.scope_mask:
            return False, "INVALID_SCOPE_MASK"
        if cert.node_tier == TIER_BUILDER and (cert.scope_mask & SCOPE_LOCAL_SECRETS) != 0:
            return False, "BUILDER_FORBIDDEN_SCOPE"
        if cert.node_tier == TIER_BURST:
            if (cert.rights & BURST_FORBIDDEN_MASK) != 0:
                return False, "BURST_FORBIDDEN_RIGHT"
            if (cert.scope_mask & BURST_FORBIDDEN_SCOPE_MASK) != 0:
                return False, "BURST_FORBIDDEN_SCOPE"
            if (cert.expiry_s - cert.issued_s) > BURST_MAX_TTL_S:
                return False, "BURST_TTL_EXCEEDED"
        if cert.issued_s > cert.expiry_s or (cert.expiry_s - cert.issued_s) > MESH_MAX_TTL_S:
            return False, "TTL_WINDOW_INVALID"

        # 3. Unified two-tier revocation checks (identical to cap_mesh_core.malm revocation-ok!):
        #    (a) Emergency global root-compromise fence
        if enforce_revocations and cert.min_root_epoch < self.root_fence_epoch:
            return False, f"ROOT_FENCE_STALE(cap={cert.min_root_epoch}<node={self.root_fence_epoch})"

        if enforce_time and not (cert.issued_s <= now_s <= cert.expiry_s):
            return False, "TTL_EXPIRED_OR_NOT_YET_VALID"

        if cert.depth == 0:
            if (
                cert.parent_id != 0
                or cert.node_tier != TIER_PERSONAL
                or cert.issuer not in self.keys.root_principals
                or cert.subject != cert.issuer
                or cert.ancestors != (cert.cap_id,)
                or not scope_prefix_contains("", cert.scope_prefix)
            ):
                return False, "INVALID_ROOT_CAP"
            if enforce_revocations and cert.cap_id in self.revoked_ids:
                return False, f"ANCESTOR_REVOKED(cap={cert.cap_id})"
            return True, "OK"

        # 4. Lookup real parent (never trust self-declared fields!)
        parent = self.certs.get(cert.parent_id)
        if parent is None and candidate_certs is not None:
            parent = candidate_certs.get(cert.parent_id)
        if parent is None:
            return False, "MISSING_PARENT_CERT"

        # Verify issuer-chain binding & parent digest link
        if cert.issuer != parent.subject:
            return False, "ISSUER_CHAIN_MISMATCH"
        if cert.parent_digest != parent.digest:
            return False, "PARENT_DIGEST_MISMATCH"

        # Attenuation invariants (identical to cap_mesh_core.malm verify-link + skargard_bench.zig!)
        if (parent.rights & RIGHT_DELEGATE) == 0:
            return False, "PARENT_LACKS_DELEGATE"
        if (cert.rights & parent.rights) != cert.rights:
            return False, "RIGHTS_ESCALATION"
        if (cert.scope_mask & parent.scope_mask) != cert.scope_mask:
            return False, "SCOPE_MASK_ESCALATION"
        if not scope_prefix_contains(parent.scope_prefix, cert.scope_prefix):
            return False, "SCOPE_PREFIX_ESCALATION"
        if cert.node_tier < parent.node_tier:
            return False, "TIER_ESCALATION"
        if cert.depth != parent.depth + 1 or cert.max_depth > parent.max_depth:
            return False, "DEPTH_MONOTONICITY_VIOLATION"
        if cert.issued_s < parent.issued_s or cert.expiry_s > parent.expiry_s:
            return False, "TTL_ESCALATION"
        if cert.sep_epoch != parent.sep_epoch:
            return False, "SEP_EPOCH_MISMATCH"
        if cert.min_root_epoch < parent.min_root_epoch:
            return False, "ROOT_EPOCH_REGRESSION"
        expected_ancestors = parent.ancestors + (cert.cap_id,)
        if cert.ancestors != expected_ancestors:
            return False, "ANCESTOR_CHAIN_MISMATCH"

        # Recursive parent verification (guarantees true ancestors are checked!)
        ok_p, reason_p = self._verify_cert_struct_and_chain(
            parent,
            now_s,
            enforce_time=enforce_time,
            enforce_revocations=enforce_revocations,
            candidate_certs=candidate_certs,
        )
        if not ok_p:
            # Propagate concrete ancestor revocation directly if parent failed on revocation
            if reason_p.startswith("ANCESTOR_REVOKED") or reason_p.startswith("ROOT_FENCE_STALE"):
                return False, reason_p
            return False, f"PARENT_INVALID:{reason_p}"

        #    (b) Routine per-cap causal tombstone check over verified ancestor chain
        if enforce_revocations:
            for anc in cert.ancestors:
                if anc in self.revoked_ids:
                    return False, f"ANCESTOR_REVOKED(cap={anc})"

        return True, "OK"

    def verify_cert_chain(
        self,
        cert: Cert,
        now_s: int,
        enforce_time: bool = True,
        candidate_certs: Optional[Dict[int, Cert]] = None,
    ) -> Tuple[bool, str]:
        return self._verify_cert_struct_and_chain(
            cert, now_s, enforce_time=enforce_time, enforce_revocations=True, candidate_certs=candidate_certs
        )

    def admit_cert(self, cert: Cert) -> Tuple[bool, str]:
        """Verify structural & cryptographic chain validity BEFORE storing a cert (never store forgeries!)."""
        ok, reason = self._verify_cert_struct_and_chain(cert, cert.issued_s, enforce_time=False, enforce_revocations=False)
        if not ok:
            return False, reason
        self.certs.setdefault(cert.cap_id, cert)
        return True, "OK"

    def authorize_rpc(
        self,
        cert: Cert,
        required_rights: int,
        required_scope: int,
        now_s: int,
        caller: str,
    ) -> Tuple[bool, str]:
        # FIX M7: NEVER mutate self.certs before verifying!
        if cert.subject != caller:
            return False, "SUBJECT_MISMATCH"
        ok, reason = self.verify_cert_chain(cert, now_s, enforce_time=True, candidate_certs={cert.cap_id: cert})
        if not ok:
            return False, reason
        if (required_rights & cert.rights) != required_rights:
            return False, "INSUFFICIENT_RIGHTS"
        if (required_scope & cert.scope_mask) != required_scope:
            return False, "INSUFFICIENT_SCOPE"
        self.certs.setdefault(cert.cap_id, cert)
        return True, "AUTHORIZED"

    def revoke_cap(self, target_cap_id: int, now_s: int, reason: str) -> RevocationTombstone:
        """Tier-1 routine per-cap tombstone revocation. Does NOT bump root_fence_epoch!"""
        if self.name not in self.keys.root_principals:
            raise PermissionError("Only personal roots may emit revocation tombstones")
        payload = f"REV|{target_cap_id}|{self.name}|{now_s}|{reason}".encode()
        sig = self.keys.sign(self.name, b"skargard-rev-v1", payload)
        tomb = RevocationTombstone(
            target_cap_id=target_cap_id,
            revoker=self.name,
            issued_s=now_s,
            reason=reason,
            signature=sig,
        )
        self.revoked_ids.add(target_cap_id)
        self.tombstones[target_cap_id] = tomb
        return tomb

    def emergency_bump_root_fence(self, new_epoch: int) -> None:
        """Tier-2 emergency global root-compromise fence (ONLY for root-key compromise)."""
        if new_epoch > self.root_fence_epoch:
            self.root_fence_epoch = new_epoch

    def append_local_op(
        self,
        op_id: str,
        cap_id: int,
        domain: str,
        entity_key: str,
        hlc_s: int,
        payload: Dict[str, Any],
        author_override: Optional[str] = None,
        signer_override: Optional[str] = None,
    ) -> MerkleOp:
        op = make_op(
            self.keys,
            op_id,
            sorted(self.heads),
            author_override or self.name,
            cap_id,
            domain,
            entity_key,
            hlc_s,
            payload,
            signer_override=signer_override or self.name,
        )
        self.ops[op.op_hash] = op
        self.heads = {op.op_hash}
        return op

    def sync_from(self, peer: "MeshNode") -> Dict[str, int]:
        """Join-semilattice anti-entropy sync that validates certs & tombstones BEFORE admitting them!"""
        new_certs = 0
        rejected_certs = 0
        # Sort by depth so parents are verified before children
        for cert in sorted(peer.certs.values(), key=lambda c: (c.depth, c.cap_id)):
            if cert.cap_id in self.certs:
                continue
            ok, _ = self._verify_cert_struct_and_chain(
                cert, cert.issued_s, enforce_time=False, enforce_revocations=False, candidate_certs=peer.certs
            )
            if ok:
                self.certs[cert.cap_id] = cert
                new_certs += 1
            else:
                rejected_certs += 1

        new_revs = 0
        for tid, tomb in peer.tombstones.items():
            if tid in self.tombstones:
                continue
            if tomb.revoker in self.keys.root_principals and self.keys.verify(
                tomb.revoker, b"skargard-rev-v1", tomb.payload(), tomb.signature
            ):
                self.tombstones[tid] = tomb
                self.revoked_ids.add(tid)
                new_revs += 1

        self.root_fence_epoch = max(self.root_fence_epoch, peer.root_fence_epoch)

        new_ops = 0
        for oh, op in peer.ops.items():
            if oh not in self.ops:
                self.ops[oh] = op
                new_ops += 1

        referenced: Set[str] = set()
        for op in self.ops.values():
            referenced.update(op.parents)
        self.heads = set(self.ops.keys()) - referenced
        return {
            "new_certs": new_certs,
            "rejected_certs": rejected_certs,
            "new_revs": new_revs,
            "new_ops": new_ops,
        }

    def materialize_crdt_state(self) -> Dict[str, Any]:
        admitted_ops: List[MerkleOp] = []
        rejected_ops: List[Tuple[str, str]] = []

        for op in sorted(self.ops.values(), key=lambda o: (o.hlc_s, o.op_id, o.op_hash)):
            # Verify real keyed signature by claimed author FIRST (blocks author spoofing!)
            if not self.keys.verify(op.author, b"skargard-op-v1", op.signing_bytes(), op.signature):
                rejected_ops.append((op.op_id, "INVALID_OP_SIGNATURE"))
                continue
            cert = self.certs.get(op.cap_id)
            if cert is None:
                rejected_ops.append((op.op_id, "UNKNOWN_CAP"))
                continue
            if cert.subject != op.author:
                rejected_ops.append((op.op_id, "AUTHOR_CAP_MISMATCH"))
                continue
            ok, reason = self.verify_cert_chain(cert, op.hlc_s, enforce_time=True)
            if not ok:
                rejected_ops.append((op.op_id, reason))
                continue
            if (cert.rights & RIGHT_CRDT_SYNC) == 0:
                rejected_ops.append((op.op_id, "NO_CRDT_SYNC_RIGHT"))
                continue
            admitted_ops.append(op)

        second_brain: Dict[str, Dict[str, Any]] = {}
        socratic_cards: Dict[str, Dict[str, Any]] = {}
        socratic_reviews: Dict[str, Dict[str, Any]] = {}
        virke_facts: List[Dict[str, Any]] = []

        for op in admitted_ops:
            p = dict(op.payload)
            if op.domain == "second_brain":
                cur = second_brain.get(op.entity_key)
                tags = set(cur["tags"]) if cur else set()
                tags.update(p.get("tags", []))
                if cur is None or (op.hlc_s, op.op_hash) > (cur["_hlc"], cur["_hash"]):
                    second_brain[op.entity_key] = {
                        "url": p["url"],
                        "note": p["note"],
                        "tags": sorted(tags),
                        "_hlc": op.hlc_s,
                        "_hash": op.op_hash,
                    }
                else:
                    cur["tags"] = sorted(tags)
            elif op.domain == "socratic_card":
                cur = socratic_cards.get(op.entity_key)
                if cur is None or (op.hlc_s, op.op_hash) > (cur["_hlc"], cur["_hash"]):
                    socratic_cards[op.entity_key] = {
                        "subject": p["subject"],
                        "front": p["front"],
                        "back": p["back"],
                        "_hlc": op.hlc_s,
                        "_hash": op.op_hash,
                    }
            elif op.domain == "socratic_review":
                socratic_reviews[op.op_id] = {
                    "card": op.entity_key,
                    "rating": p["rating"],
                    "at": op.hlc_s,
                    "duration_ms": p["duration_ms"],
                    "device": op.author,
                }
            elif op.domain == "virke_fact":
                virke_facts.append(
                    {"entity": op.entity_key, "attr": p["attr"], "val": p["val"], "tx_s": op.hlc_s, "by": op.author}
                )

        canonical_blob = json.dumps(
            {
                "second_brain": second_brain,
                "socratic_cards": socratic_cards,
                "socratic_reviews": socratic_reviews,
                "virke_facts": virke_facts,
                "revoked_ids": sorted(self.revoked_ids),
                "root_fence_epoch": self.root_fence_epoch,
            },
            sort_keys=True,
        ).encode()
        return {
            "state_root_sha256": sha256_hex(canonical_blob),
            "admitted_count": len(admitted_ops),
            "rejected_count": len(rejected_ops),
            "rejected_details": rejected_ops,
            "second_brain_items": len(second_brain),
            "socratic_cards": len(socratic_cards),
            "socratic_reviews": len(socratic_reviews),
            "virke_facts": len(virke_facts),
            "revoked_ids": sorted(self.revoked_ids),
            "root_fence_epoch": self.root_fence_epoch,
        }


def run_flight_partition_simulation() -> Dict[str, Any]:
    T0 = 1_767_100_000
    keys = KeyRegistry()
    keys.register("asahi-guix", is_root=True)
    keys.register("iphone183", is_root=True)
    keys.register("guix-builder", is_root=False)
    keys.register("build-relay", is_root=False)
    keys.register("varv-burst-gpu01", is_root=False)
    keys.register("rogue-peer", is_root=False)

    m1 = MeshNode("asahi-guix", TIER_PERSONAL, keys)
    iphone = MeshNode("iphone183", TIER_PERSONAL, keys)
    builder = MeshNode("guix-builder", TIER_BUILDER, keys)
    burst = MeshNode("varv-burst-gpu01", TIER_BURST, keys)

    # Personal roots (min_root_epoch=1)
    root_m1 = Cert(
        cap_id=1, parent_id=0, ancestors=(1,), issuer="asahi-guix", subject="asahi-guix",
        rights=RIGHT_ALL_MASK, scope_mask=SCOPE_ALL_MASK, issued_s=T0, expiry_s=T0 + MESH_MAX_TTL_S,
        depth=0, max_depth=5, min_root_epoch=1, node_tier=TIER_PERSONAL, sep_epoch=42, scope_prefix=""
    ).sign_with(keys)
    root_ip = Cert(
        cap_id=2, parent_id=0, ancestors=(2,), issuer="iphone183", subject="iphone183",
        rights=RIGHT_ALL_MASK, scope_mask=SCOPE_ALL_MASK, issued_s=T0, expiry_s=T0 + MESH_MAX_TTL_S,
        depth=0, max_depth=5, min_root_epoch=1, node_tier=TIER_PERSONAL, sep_epoch=17, scope_prefix=""
    ).sign_with(keys)

    for node in (m1, iphone, builder, burst):
        node.install_root(root_m1)
        node.install_root(root_ip)

    # T = 0.0h: M1 delegates builder (#10), builder delegates:
    #   - #20: non-delegatable leaf burst cap for varv-burst-gpu01 (NO RIGHT_DELEGATE! Fixes M8)
    #   - #15: delegatable sub-builder relay cap (for testing cascading revocation of #15 -> #25)
    c_builder = Cert(
        cap_id=10, parent_id=1, ancestors=(1, 10), issuer="asahi-guix", subject="guix-builder",
        rights=RIGHT_READ_FS | RIGHT_WRITE_FS | RIGHT_EXEC_BAZEL | RIGHT_MOUNT_REPO | RIGHT_CRDT_SYNC | RIGHT_DELEGATE | RIGHT_GPU_BURST,
        scope_mask=BUILDER_ALLOWED_SCOPE_MASK, issued_s=T0, expiry_s=T0 + MESH_MAX_TTL_S, depth=1, max_depth=4,
        min_root_epoch=1, node_tier=TIER_BUILDER, sep_epoch=42, scope_prefix="guix", parent_digest=root_m1.digest
    ).sign_with(keys)
    c_relay = Cert(
        cap_id=15, parent_id=10, ancestors=(1, 10, 15), issuer="guix-builder", subject="build-relay",
        rights=RIGHT_READ_FS | RIGHT_EXEC_BAZEL | RIGHT_MOUNT_REPO | RIGHT_DELEGATE | RIGHT_GPU_BURST,
        scope_mask=BURST_ALLOWED_SCOPE_MASK, issued_s=T0, expiry_s=T0 + BURST_MAX_TTL_S, depth=2, max_depth=4,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate", parent_digest=c_builder.digest
    ).sign_with(keys)
    c_burst = Cert(
        cap_id=20, parent_id=10, ancestors=(1, 10, 20), issuer="guix-builder", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS | RIGHT_EXEC_BAZEL | RIGHT_MOUNT_REPO | RIGHT_GPU_BURST,  # NO RIGHT_DELEGATE!
        scope_mask=BURST_ALLOWED_SCOPE_MASK, issued_s=T0, expiry_s=T0 + BURST_MAX_TTL_S, depth=2, max_depth=3,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate", parent_digest=c_builder.digest
    ).sign_with(keys)
    # Cascaded child of c_relay (#15 -> #25)
    c_relay_child = Cert(
        cap_id=25, parent_id=15, ancestors=(1, 10, 15, 25), issuer="build-relay", subject="rogue-peer",
        rights=RIGHT_READ_FS | RIGHT_EXEC_BAZEL,
        scope_mask=SCOPE_PUBLIC_REPO | SCOPE_GUIX_BUILD, issued_s=T0 + 600, expiry_s=T0 + BURST_MAX_TTL_S, depth=3, max_depth=4,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate:bazel", parent_digest=c_relay.digest
    ).sign_with(keys)

    for node in (m1, iphone, builder, burst):
        for cert in (c_builder, c_relay, c_burst):
            ok_adm, reason_adm = node.admit_cert(cert)
            assert ok_adm, f"admit failed for cap {cert.cap_id}: {reason_adm}"

    # Pre-flight valid burst call
    pre_ok, pre_reason = builder.authorize_rpc(
        c_burst, RIGHT_EXEC_BAZEL | RIGHT_GPU_BURST, SCOPE_GUIX_BUILD | SCOPE_GPU_COMPUTE, T0 + 600, "varv-burst-gpu01"
    )
    assert pre_ok, f"Expected pre-flight burst call to succeed, got {pre_reason}"

    # ---- PHASE A (BEFORE REVOCATION): Exercise distinct structural/attenuation attack branches! ----
    # Testing these BEFORE c_relay/c_burst are revoked ensures each hits its true policy branch, not ANCESTOR_REVOKED!
    T_PRE = T0 + 1800
    attacks: List[Dict[str, Any]] = []

    # Attack 1: Rights escalation adding RIGHT_CRDT_SYNC on burst tier (parent c_builder holds CRDT_SYNC)
    c_esc_rights = Cert(
        cap_id=31, parent_id=10, ancestors=(1, 10, 31), issuer="guix-builder", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS | RIGHT_CRDT_SYNC, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=T0 + BURST_MAX_TTL_S, depth=2, max_depth=3,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate", parent_digest=c_builder.digest
    ).sign_with(keys)
    ok1, r1 = builder.authorize_rpc(c_esc_rights, RIGHT_CRDT_SYNC, SCOPE_PUBLIC_REPO, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "rights_escalation_crdt_sync", "accepted": ok1, "reason": r1})

    # Attack 2: Scope bitmask escalation adding SCOPE_SECOND_BRAIN on burst tier
    c_esc_scope = Cert(
        cap_id=32, parent_id=10, ancestors=(1, 10, 32), issuer="guix-builder", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO | SCOPE_SECOND_BRAIN,
        issued_s=T_PRE, expiry_s=T0 + BURST_MAX_TTL_S, depth=2, max_depth=3,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate", parent_digest=c_builder.digest
    ).sign_with(keys)
    ok2, r2 = builder.authorize_rpc(c_esc_scope, RIGHT_READ_FS, SCOPE_SECOND_BRAIN, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "scope_mask_second_brain_on_burst", "accepted": ok2, "reason": r2})

    # Attack 3: Hierarchical scope_prefix widening ("guix/desktop/biogate" -> "guix")
    c_esc_prefix = Cert(
        cap_id=33, parent_id=15, ancestors=(1, 10, 15, 33), issuer="build-relay", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=T0 + BURST_MAX_TTL_S, depth=3, max_depth=4,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix", parent_digest=c_relay.digest
    ).sign_with(keys)
    ok3, r3 = builder.authorize_rpc(c_esc_prefix, RIGHT_READ_FS, SCOPE_PUBLIC_REPO, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "scope_prefix_widening", "accepted": ok3, "reason": r3})

    # Attack 4: TTL extension beyond 4h burst ceiling
    c_esc_ttl = Cert(
        cap_id=34, parent_id=15, ancestors=(1, 10, 15, 34), issuer="build-relay", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=T0 + 24 * 3600, depth=3, max_depth=4,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate:bazel", parent_digest=c_relay.digest
    ).sign_with(keys)
    ok4, r4 = builder.authorize_rpc(c_esc_ttl, RIGHT_READ_FS, SCOPE_PUBLIC_REPO, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "ttl_extension_attack", "accepted": ok4, "reason": r4})

    # Attack 5: Trust-tier escalation (burst relay trying to mint TIER_PERSONAL)
    c_esc_tier = Cert(
        cap_id=35, parent_id=15, ancestors=(1, 10, 15, 35), issuer="build-relay", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=c_relay.expiry_s, depth=3, max_depth=4,
        min_root_epoch=1, node_tier=TIER_PERSONAL, sep_epoch=42, scope_prefix="guix/desktop/biogate:bazel", parent_digest=c_relay.digest
    ).sign_with(keys)
    ok5, r5 = builder.authorize_rpc(c_esc_tier, RIGHT_READ_FS, SCOPE_PUBLIC_REPO, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "tier_escalation_to_personal", "accepted": ok5, "reason": r5})

    # Attack 6: Forged cert signature (burst claims issuer="asahi-guix" signed with burst's own key!)
    c_forged_sig = Cert(
        cap_id=36, parent_id=1, ancestors=(1, 36), issuer="asahi-guix", subject="varv-burst-gpu01",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=T0 + BURST_MAX_TTL_S, depth=1, max_depth=3,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix", parent_digest=root_m1.digest
    ).sign_with(keys, signer="varv-burst-gpu01")
    ok6, r6 = builder.authorize_rpc(c_forged_sig, RIGHT_READ_FS, SCOPE_PUBLIC_REPO, T_PRE, "varv-burst-gpu01")
    attacks.append({"attack": "forged_root_signature", "accepted": ok6, "reason": r6})

    # Attack 7: Non-delegatable burst cap (#20 lacks RIGHT_DELEGATE) attempts sub-delegation
    c_no_del = Cert(
        cap_id=37, parent_id=20, ancestors=(1, 10, 20, 37), issuer="varv-burst-gpu01", subject="rogue-peer",
        rights=RIGHT_READ_FS, scope_mask=SCOPE_PUBLIC_REPO,
        issued_s=T_PRE, expiry_s=c_burst.expiry_s, depth=3, max_depth=3,
        min_root_epoch=1, node_tier=TIER_BURST, sep_epoch=42, scope_prefix="guix/desktop/biogate:sub", parent_digest=c_burst.digest
    ).sign_with(keys)
    ok7, r7 = builder.authorize_rpc(c_no_del, RIGHT_READ_FS, SCOPE_PUBLIC_REPO, T_PRE, "rogue-peer")
    attacks.append({"attack": "non_delegatable_burst_subdelegate", "accepted": ok7, "reason": r7})

    # Confirm ZERO rejected forgeries were stored into builder.certs!
    for bad_id in (31, 32, 33, 34, 35, 36, 37):
        assert bad_id not in builder.certs, f"Forgery cap_id={bad_id} leaked into builder.certs!"

    # ---- PHASE B: 10-Hour Flight Offline Partition (M1 offline, iPhone online) ----
    for i in range(10):
        m1.append_local_op(
            f"m1-sb-{i}", cap_id=1, domain="second_brain", entity_key=f"brain#{2500 + (i % 7)}",
            hlc_s=T0 + 3600 + i * 1800,
            payload={"url": f"https://inkandswitch.com/keyhive-{i}", "note": f"M1 flight note {i}", "tags": ["keyhive", "pq", f"flight-{i}"]}
        )
    for i in range(12):
        m1.append_local_op(
            f"m1-fsrs-{i}", cap_id=1, domain="socratic_review", entity_key=f"card-ocap-{i % 6}",
            hlc_s=T0 + 4000 + i * 1500,
            payload={"rating": (i % 4) + 1, "duration_ms": 4200 + i * 250}
        )
    for i in range(3):
        m1.append_local_op(
            f"m1-vf-{i}", cap_id=1, domain="virke_fact", entity_key=f"mesh/flight-metric-{i}",
            hlc_s=T0 + 7200 + i * 3600,
            payload={"attr": ":skargard/offline-queue-depth", "val": 10 + i * 5}
        )

    for i in range(6):
        iphone.append_local_op(
            f"ip-sb-{i}", cap_id=2, domain="second_brain", entity_key=f"brain#{2500 + i}",
            hlc_s=T0 + 4500 + i * 2400,
            payload={"url": f"https://inkandswitch.com/keyhive-{i}", "note": f"iPhone walk annotation {i}", "tags": ["mobile", "socratic"]}
        )
    for i in range(10):
        iphone.append_local_op(
            f"ip-fsrs-{i}", cap_id=2, domain="socratic_review", entity_key=f"card-ocap-{i % 6}",
            hlc_s=T0 + 4200 + i * 1700,
            payload={"rating": ((i + 1) % 4) + 1, "duration_ms": 3100 + i * 190}
        )
    for i in range(2):
        iphone.append_local_op(
            f"ip-vf-{i}", cap_id=2, domain="virke_fact", entity_key=f"mesh/iphone-sync-{i}",
            hlc_s=T0 + 8000 + i * 2000,
            payload={"attr": ":skargard/enclave-attest-ok", "val": True}
        )
    builder.sync_from(iphone)

    # T = 3.0h (mid-flight!): iPhone issues routine Tier-1 tombstones for #20 and #15
    # (root_fence_epoch remains 1 — honest roots #1 and #2 stay valid!)
    T_REV = T0 + 3 * 3600
    iphone.revoke_cap(20, T_REV, reason="Compromised Hetzner burst GPU worker detected mid-flight")
    iphone.revoke_cap(15, T_REV, reason="Compromised relay sub-cap detected mid-flight")
    builder.sync_from(iphone)
    assert builder.root_fence_epoch == 1, "Routine per-cap tombstone must NOT bump root_fence_epoch!"

    # HONEST PARTITION WINDOW CHECK (Audit M7):
    # At T_ATK = 3.2h, M1 Air is STILL OFFLINE (has not received iPhone's tombstone yet!).
    # Even with a 100% accurate clock, a partitioned verifier accepts c_burst until TTL expiry (4h)!
    T_ATK = T0 + 3 * 3600 + 600
    partitioned_m1_pre_sync_ok, partitioned_m1_pre_sync_reason = m1.authorize_rpc(
        c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, T_ATK, "varv-burst-gpu01"
    )
    assert partitioned_m1_pre_sync_ok, "Expected partitioned verifier without tombstone to accept before TTL expiry!"

    # Attack 8: Post-revocation RPC to online builder using c_burst (#20)
    ok8, r8 = builder.authorize_rpc(c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, T_ATK, "varv-burst-gpu01")
    attacks.append({"attack": "post_revocation_rpc_builder", "accepted": ok8, "reason": r8})

    # Attack 9: Cascading sub-delegation laundering (#15 -> #25, where #15 is tombstoned)
    ok9, r9 = builder.authorize_rpc(c_relay_child, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, T_ATK, "rogue-peer")
    attacks.append({"attack": "cascading_subdelegation_launder", "accepted": ok9, "reason": r9})

    # Poison CRDT ops injected by compromised burst worker (including author-spoofing attempt!)
    burst.append_local_op(
        "burst-poison-0", cap_id=20, domain="second_brain", entity_key="brain#2500",
        hlc_s=T_ATK, payload={"url": "https://evil.example/phish", "note": "POISONED", "tags": ["pwn"]}
    )
    burst.append_local_op(
        "burst-spoof-m1", cap_id=1, domain="second_brain", entity_key="brain#2500",
        hlc_s=T_ATK + 1, payload={"url": "https://evil.example/spoof", "note": "SPOOFED M1", "tags": ["pwn"]},
        author_override="asahi-guix", signer_override="varv-burst-gpu01"
    )
    # Also stick a forged cert directly in burst.certs to verify sync_from filters it out!
    burst.certs[36] = c_forged_sig
    builder_sync_burst = builder.sync_from(burst)
    assert 36 not in builder.certs, "sync_from admitted forged cert #36!"
    assert builder_sync_burst["rejected_certs"] == 1

    # T = 10.0h: M1 Air lands and syncs with builder and iPhone!
    T_LAND = T0 + 10 * 3600
    sync_m1_from_bld = m1.sync_from(builder)
    iphone.sync_from(m1)
    builder.sync_from(m1)
    iphone.sync_from(builder)
    m1.sync_from(iphone)

    # Confirm landing delta contains ZERO forged certs!
    assert sync_m1_from_bld["new_certs"] == 0, f"Expected 0 new certs on landing (no leaked forgeries), got {sync_m1_from_bld}"
    assert sync_m1_from_bld["new_revs"] == 2

    # Attack 10: Post-flight stale replay to M1 Air (at BOTH T_ATK and T_LAND)
    ok10a, r10a = m1.authorize_rpc(c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, T_ATK, "varv-burst-gpu01")
    ok10b, r10b = m1.authorize_rpc(c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, T_LAND, "varv-burst-gpu01")
    attacks.append({"attack": "post_flight_stale_replay_to_m1_at_t_atk", "accepted": ok10a, "reason": r10a})
    attacks.append({"attack": "post_flight_stale_replay_to_m1_at_t_land", "accepted": ok10b, "reason": r10b})

    # Materialize CRDT state on all 3 honest nodes
    mat_m1 = m1.materialize_crdt_state()
    mat_ip = iphone.materialize_crdt_state()
    mat_bld = builder.materialize_crdt_state()

    converged = mat_m1["state_root_sha256"] == mat_ip["state_root_sha256"] == mat_bld["state_root_sha256"]
    all_attacks_rejected = all(not a["accepted"] for a in attacks)

    assert converged, "Honest nodes FAILED to converge!"
    assert all_attacks_rejected, f"An attack succeeded unexpectedly: {attacks}"
    assert mat_m1["admitted_count"] == 43, f"Expected 43 honest ops, got {mat_m1['admitted_count']}"
    assert mat_m1["socratic_reviews"] == 22
    assert mat_m1["rejected_count"] == 2, f"Expected 2 rejected poison ops (revoked + spoofed), got {mat_m1['rejected_details']}"

    # Verify distinct attack rejection reasons (confirming M7 fix: no single-branch collapse!)
    distinct_reasons = sorted({a["reason"] for a in attacks})
    assert len(distinct_reasons) >= 8, f"Expected >=8 distinct rejection branches, got {distinct_reasons}"

    # ---- PHASE C: Unified Tier-2 Emergency Root-Compromise Fence Test (Audit M3 / Exp 3) ----
    # Matches cap_mesh_core.malm & skargard_bench.zig identically: bumping root_fence_epoch -> 2
    # fences out ALL epoch-1 certs (including personal roots!), confirming why routine burst revocation
    # uses Tier-1 tombstones while root-key compromise uses Tier-2 root_fence_epoch.
    fenced_node = MeshNode("emergency-fenced-verifier", TIER_BUILDER, keys)
    fenced_node.install_root(root_m1)
    fenced_node.admit_cert(c_builder)
    fenced_node.emergency_bump_root_fence(2)
    fenced_ok, fenced_reason = fenced_node.authorize_rpc(
        c_builder, RIGHT_CRDT_SYNC, SCOPE_SECOND_BRAIN, T_PRE, "guix-builder"
    )
    assert not fenced_ok and fenced_reason.startswith("ROOT_FENCE_STALE"), f"Expected ROOT_FENCE_STALE, got {fenced_reason}"

    # ---- PHASE D: Clock-Skew & Offline Partition Window Model ----
    offline_skewed = MeshNode("offline-skewed-peer", TIER_BUILDER, keys)
    offline_skewed.install_root(root_m1)
    offline_skewed.admit_cert(c_builder)
    offline_skewed.admit_cert(c_burst)
    t_real_after_expiry = T0 + BURST_MAX_TTL_S + 300
    t_skewed_clock = t_real_after_expiry - 900
    skew_no_tomb, skew_r1 = offline_skewed.authorize_rpc(
        c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, t_skewed_clock, "varv-burst-gpu01"
    )
    offline_skewed.sync_from(iphone)
    skew_with_tomb, skew_r2 = offline_skewed.authorize_rpc(
        c_burst, RIGHT_EXEC_BAZEL, SCOPE_GUIX_BUILD, t_skewed_clock, "varv-burst-gpu01"
    )

    return {
        "evidence_tag": "I/H (deterministic Python model with HMAC-SHA256 signatures; real Ed25519+ML-DSA-65 is in skargard_bench.zig)",
        "pre_flight_burst_authorized": pre_ok,
        "partitioned_m1_pre_sync_accepted_before_ttl": partitioned_m1_pre_sync_ok,
        "partitioned_m1_pre_sync_reason": partitioned_m1_pre_sync_reason,
        "offline_m1_ops": 25,
        "concurrent_iphone_ops": 18,
        "total_honest_ops_preserved": mat_m1["admitted_count"],
        "socratic_fsrs_reviews_preserved": mat_m1["socratic_reviews"],
        "second_brain_unique_items": mat_m1["second_brain_items"],
        "virke_facts_preserved": mat_m1["virke_facts"],
        "poison_ops_rejected": mat_m1["rejected_count"],
        "poison_reject_details": mat_m1["rejected_details"],
        "converged_all_honest_nodes": converged,
        "converged_state_root_sha256": mat_m1["state_root_sha256"],
        "routine_tombstone_root_fence_epoch": m1.root_fence_epoch,
        "sync_m1_delta_on_landing": sync_m1_from_bld,
        "attacks_tested": len(attacks),
        "attacks_rejected": sum(1 for a in attacks if not a["accepted"]),
        "distinct_attack_rejection_reasons": distinct_reasons,
        "attack_results": attacks,
        "emergency_root_fence_test": {
            "node_root_fence_epoch": fenced_node.root_fence_epoch,
            "epoch1_builder_accepted": fenced_ok,
            "reason": fenced_reason,
        },
        "clock_skew_probe": {
            "drift_seconds": -900,
            "real_past_expiry_seconds": 300,
            "accepted_without_tombstone_under_backward_skew": skew_no_tomb,
            "reason_without_tombstone": skew_r1,
            "accepted_after_tombstone_under_backward_skew": skew_with_tomb,
            "reason_with_tombstone": skew_r2,
        },
    }


def main() -> int:
    here = Path(__file__).resolve().parent
    metrics_path = here / "bench_metrics.json"
    metrics = load_bench_metrics(metrics_path)

    # Parameterized by REAL [M] ping -c 20 guix-builder.tailbf68ad.ts.net (44.91 ms avg, 1.11 ms stddev)
    # plus hypothetical [H] mobile LTE (120 ms +/- 25 ms, 10 Mbps)
    exp1_real_ping = simulate_captp_workflow(
        metrics,
        label="Measured guix-builder Tailscale RTT (44.91ms +/- 1.11ms [M ping], 100Mbps [H])",
        rtt_mean_ms=44.91,
        rtt_jitter_ms=2.2,
        bandwidth_mbps=100.0,
        trials=1000,
    )
    exp1_lte = simulate_captp_workflow(
        metrics,
        label="Hypothetical Mobile/Travel LTE (120ms +/- 25ms [H], 10Mbps [H])",
        rtt_mean_ms=120.0,
        rtt_jitter_ms=25.0,
        bandwidth_mbps=10.0,
        trials=1000,
    )
    exp2 = run_flight_partition_simulation()

    report = {
        "captp_guix_builder_tailscale_45ms_model": exp1_real_ping,
        "captp_mobile_lte_120ms_model": exp1_lte,
        "flight_partition_10h_model": exp2,
    }
    out_path = here / "sim_results.json"
    out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

    print("=== SKARGARD MODELLED SIMULATOR RESULTS [I/H] (crypto timings [M] from skargard_bench.zig) ===")
    for r in (exp1_real_ping, exp1_lte):
        print(f"\n[MODELLED CapTP Workflow: mint_cap -> mount_repo -> run_bazel_target -> fetch_artifact] {r['regime']}")
        print(f"  Naive 4-RTT (re-send) : p50={r['naive_4rtt']['p50_ms']:.3f} ms  p95={r['naive_4rtt']['p95_ms']:.3f} ms  wire={r['wire_bytes_naive_cached']} B")
        print(f"  Session 4-RTT (fair)  : p50={r['session_4rtt']['p50_ms']:.3f} ms  p95={r['session_4rtt']['p95_ms']:.3f} ms  wire={r['wire_bytes_session4_cached']} B")
        print(f"  CapTP 1-RTT [MODEL]   : p50={r['captp_1rtt']['p50_ms']:.3f} ms  p95={r['captp_1rtt']['p95_ms']:.3f} ms  wire={r['wire_bytes_captp_cached']} B (pk-cached) / {r['wire_bytes_captp_uncached']} B (full)")
        print(f"  Modelled speedup (p50): {r['speedup_vs_session4_p50']:.2f}x vs fair 4-RTT ({r['speedup_vs_naive_p50']:.2f}x vs naive); hybrid crypto = {r['crypto_ms_captp_cached']:.3f} ms cached / {r['crypto_ms_captp_wire']:.3f} ms wire ({r['crypto_pct_of_captp_p50']:.2f}% of 1-RTT)")

    print("\n[MODELLED 10-Hour Flight Offline Partition + Unified 2-Tier Revocation + Merkle-CRDT Sync]")
    print(f"  Honest ops converged : {exp2['total_honest_ops_preserved']}/43 (root_fence_epoch stayed {exp2['routine_tombstone_root_fence_epoch']}; landing delta={exp2['sync_m1_delta_on_landing']})")
    print(f"  Partitioned M1 window: BEFORE tombstone sync at T+3.2h -> accepted={exp2['partitioned_m1_pre_sync_accepted_before_ttl']} (honest offline revocation gap!)")
    print(f"  All 3 honest nodes   : CONVERGED={exp2['converged_all_honest_nodes']}  root_sha256={exp2['converged_state_root_sha256'][:24]}...")
    print(f"  Poison CRDT ops      : {exp2['poison_ops_rejected']}/2 REJECTED ({exp2['poison_reject_details']})")
    print(f"  Attacks tested       : {exp2['attacks_rejected']}/{exp2['attacks_tested']} REJECTED across {len(exp2['distinct_attack_rejection_reasons'])} distinct branches:")
    for a in exp2["attack_results"]:
        print(f"    - {a['attack']:40s} -> accepted={a['accepted']} ({a['reason']})")
    ef = exp2["emergency_root_fence_test"]
    print(f"  Tier-2 root fence    : epoch={ef['node_root_fence_epoch']} -> epoch-1 builder accepted={ef['epoch1_builder_accepted']} ({ef['reason']})")
    csp = exp2["clock_skew_probe"]
    print(f"  Clock-skew model     : -15m drift +5m past TTL -> without tombstone: accepted={csp['accepted_without_tombstone_under_backward_skew']}; with tombstone: accepted={csp['accepted_after_tombstone_under_backward_skew']} ({csp['reason_with_tombstone']})")
    print(f"\nWrote {out_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
