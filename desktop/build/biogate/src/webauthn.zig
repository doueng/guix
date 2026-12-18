//! Zero-dependency FIDO2 / WebAuthn P-256 assertion verifier and root-owned
//! static approval/enrollment HTML pages (for Tailscale Serve :8446 -> 127.0.0.1:8767).
//!
//! Serving the WebAuthn pages directly from root-owned biogate eliminates
//! varv-super (uid=1000) from the phone approval display & assertion TCB.
const std = @import("std");
const cap = @import("cap.zig");
const Sha256 = std.crypto.hash.sha2.Sha256;
const EcdsaP256 = std.crypto.sign.ecdsa.EcdsaP256Sha256;

pub const FLAG_UP: u8 = 0x01; // User Present
pub const FLAG_UV: u8 = 0x04; // User Verified (Face ID / Touch ID)

pub const PasskeyRecord = struct {
    cred_id_len: usize = 0,
    cred_id: [128]u8 = @splat(0),
    /// Uncompressed SEC1 P-256 public key (0x04 || X[32] || Y[32]).
    pubkey_sec1: [65]u8 = @splat(0),
    last_sign_count: u32 = 0,
    /// iCloud Passkeys often keep signCount == 0; require monotonic when > 0
    /// or always require strictly increasing when enforce_nonzero_counter is true.
    enforce_nonzero_counter: bool = false,
};

pub const AssertionInput = struct {
    rp_id: []const u8,
    expected_origin: []const u8,
    /// Raw 32-byte challenge = SHA-256(nonce || args_sha256)
    expected_challenge: [32]u8,
    authenticator_data: []const u8,
    client_data_json: []const u8,
    /// DER-encoded ECDSA P-256 signature (SEQUENCE { INTEGER r, INTEGER s }).
    signature_der: []const u8,
};

pub const VerifyResult = struct {
    new_sign_count: u32,
};

/// Base64url encode without padding (RFC 4648 §5, used by WebAuthn clientDataJSON).
pub fn base64UrlNoPadEncode(src: []const u8, dst: []u8) []const u8 {
    return std.base64.url_safe_no_pad.Encoder.encode(dst, src);
}

/// Base64url decode (tolerates optional trailing '=' padding).
pub fn base64UrlDecode(src_raw: []const u8, dst: []u8) ?[]u8 {
    const src = std.mem.trimEnd(u8, src_raw, "=");
    const size = std.base64.url_safe_no_pad.Decoder.calcSizeForSlice(src) catch return null;
    if (size > dst.len) return null;
    std.base64.url_safe_no_pad.Decoder.decode(dst[0..size], src) catch return null;
    return dst[0..size];
}

/// Extract a flat string value `"key":"value"` from a small JSON object.
pub fn extractJsonString(json: []const u8, key: []const u8) ?[]const u8 {
    var pat_buf: [64]u8 = undefined;
    const pat = std.fmt.bufPrint(&pat_buf, "\"{s}\"", .{key}) catch return null;
    const pos = std.mem.indexOf(u8, json, pat) orelse return null;
    var i = pos + pat.len;
    while (i < json.len and (json[i] == ' ' or json[i] == '\t' or json[i] == '\r' or json[i] == '\n')) : (i += 1) {}
    if (i >= json.len or json[i] != ':') return null;
    i += 1;
    while (i < json.len and (json[i] == ' ' or json[i] == '\t' or json[i] == '\r' or json[i] == '\n')) : (i += 1) {}
    if (i >= json.len or json[i] != '"') return null;
    i += 1;
    const start = i;
    while (i < json.len and json[i] != '"') : (i += 1) {
        if (json[i] == '\\') return null;
    }
    if (i >= json.len) return null;
    return json[start..i];
}

/// Serialize a root-owned PasskeyRecord as a single text line:
///   v1 <cred_id_hex> <pubkey_sec1_130hex> <last_sign_count>\n
pub fn serializePasskey(rec: *const PasskeyRecord, out: []u8) ![]const u8 {
    var cid_hex: [256]u8 = undefined;
    var pk_hex: [130]u8 = undefined;
    const c = cap.encodeHex(rec.cred_id[0..rec.cred_id_len], &cid_hex);
    const p = cap.encodeHex(&rec.pubkey_sec1, &pk_hex);
    return std.fmt.bufPrint(out, "v1 {s} {s} {d}\n", .{ c, p, rec.last_sign_count });
}

/// Parse a root-owned PasskeyRecord and validate its P-256 public key.
pub fn parsePasskey(data: []const u8) !PasskeyRecord {
    const line = std.mem.trim(u8, data, " \t\r\n");
    var it = std.mem.tokenizeScalar(u8, line, ' ');
    const ver = it.next() orelse return error.InvalidFormat;
    if (!std.mem.eql(u8, ver, "v1")) return error.UnsupportedVersion;
    const cid_hex = it.next() orelse return error.InvalidFormat;
    const pk_hex = it.next() orelse return error.InvalidFormat;
    const cnt_s = it.next() orelse return error.InvalidFormat;

    var rec = PasskeyRecord{};
    const cid = cap.decodeHex(cid_hex, &rec.cred_id) orelse return error.BadCredId;
    if (cid.len == 0) return error.BadCredId;
    rec.cred_id_len = cid.len;

    if (pk_hex.len != 130) return error.BadPublicKey;
    const pk = cap.decodeHex(pk_hex, &rec.pubkey_sec1) orelse return error.BadPublicKey;
    if (pk.len != 65 or rec.pubkey_sec1[0] != 0x04) return error.BadPublicKey;
    _ = EcdsaP256.PublicKey.fromSec1(&rec.pubkey_sec1) catch return error.BadPublicKey;

    rec.last_sign_count = std.fmt.parseInt(u32, cnt_s, 10) catch return error.BadSignCount;
    return rec;
}

/// Verify a WebAuthn assertion against a registered root-only PasskeyRecord.
pub fn verifyAssertion(rec: *PasskeyRecord, input: AssertionInput) !VerifyResult {
    // 1. Parse authenticatorData: rpIdHash(32) || flags(1) || signCount(4) [+ extensions]
    if (input.authenticator_data.len < 37) return error.ShortAuthData;
    const rp_id_hash = input.authenticator_data[0..32];
    const flags = input.authenticator_data[32];
    const sign_count = std.mem.readInt(u32, input.authenticator_data[33..37], .big);

    var expected_rp_hash: [32]u8 = undefined;
    Sha256.hash(input.rp_id, &expected_rp_hash, .{});
    if (!std.mem.eql(u8, rp_id_hash, &expected_rp_hash)) return error.RpIdMismatch;

    // 2. Enforce physical presence AND biometric verification (UP=1, UV=1).
    if ((flags & FLAG_UP) == 0) return error.UserNotPresent;
    if ((flags & FLAG_UV) == 0) return error.UserNotVerified;

    // 3. Enforce monotonic signCount (defeats cloned authenticator replay).
    if (rec.enforce_nonzero_counter) {
        if (sign_count <= rec.last_sign_count) return error.SignCountRollback;
    } else if (sign_count != 0 or rec.last_sign_count != 0) {
        if (sign_count <= rec.last_sign_count) return error.SignCountRollback;
    }

    // 4. Verify clientDataJSON binds type="webauthn.get", exact origin, and challenge.
    if (std.mem.indexOf(u8, input.client_data_json, "\"type\":\"webauthn.get\"") == null)
        return error.BadClientDataType;

    var origin_pat_buf: [256]u8 = undefined;
    const origin_pat = std.fmt.bufPrint(&origin_pat_buf, "\"origin\":\"{s}\"", .{input.expected_origin}) catch return error.OriginTooLong;
    if (std.mem.indexOf(u8, input.client_data_json, origin_pat) == null)
        return error.OriginMismatch;

    var b64_buf: [64]u8 = undefined;
    const b64_chal = base64UrlNoPadEncode(&input.expected_challenge, &b64_buf);
    var chal_pat_buf: [128]u8 = undefined;
    const chal_pat = std.fmt.bufPrint(&chal_pat_buf, "\"challenge\":\"{s}\"", .{b64_chal}) catch return error.ChallengeTooLong;
    if (std.mem.indexOf(u8, input.client_data_json, chal_pat) == null)
        return error.ChallengeMismatch;

    // 5. Verify ECDSA-P256-SHA256 signature over authenticatorData || SHA256(clientDataJSON).
    var client_hash: [32]u8 = undefined;
    Sha256.hash(input.client_data_json, &client_hash, .{});

    const pk = EcdsaP256.PublicKey.fromSec1(&rec.pubkey_sec1) catch return error.BadPublicKey;
    const sig = EcdsaP256.Signature.fromDer(input.signature_der) catch return error.BadSignatureFormat;

    var verifier = sig.verifier(pk) catch return error.BadSignature;
    verifier.update(input.authenticator_data);
    verifier.update(&client_hash);
    verifier.verify() catch return error.InvalidSignature;

    rec.last_sign_count = sign_count;
    return .{ .new_sign_count = sign_count };
}

/// Compute the 32-byte WebAuthn challenge bound to (nonce, args_sha256).
pub fn computeChallenge(nonce: [16]u8, args_sha256: [32]u8) [32]u8 {
    var h = Sha256.init(.{});
    h.update("biogate-webauthn-v1\x00");
    h.update(&nonce);
    h.update(&args_sha256);
    var out: [32]u8 = undefined;
    h.final(&out);
    return out;
}

/// Root-owned static HTML approval page served directly by biogate on 127.0.0.1:8767
/// (published via Tailscale Serve on https://<host>.<tailnet>.ts.net:8446).
pub const approval_page_html =
    \\<!doctype html>
    \\<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    \\<title>biogate — Approve Action</title>
    \\<style>
    \\body{margin:0;padding:20px;background:#11111b;color:#cdd6f4;font:15px/1.5 -apple-system,system-ui,sans-serif}
    \\.card{max-width:440px;margin:24px auto;padding:20px;border-radius:16px;background:rgba(30,30,46,.88);border:1px solid rgba(137,180,250,.35)}
    \\.danger{border-color:#f38ba8}.warn{border-color:#f9e2af}
    \\code{font:13px ui-monospace,Menlo,monospace;background:#181825;padding:2px 6px;border-radius:4px;word-break:break-all}
    \\button{width:100%;padding:14px;border:0;border-radius:12px;font-size:16px;font-weight:700;margin-top:12px;cursor:pointer}
    \\button:disabled{opacity:.45;cursor:default}
    \\.ok{background:#a6e3a1;color:#11111b}.no{background:#313244;color:#cdd6f4}
    \\.muted{color:#a6adc8;font-size:13px}
    \\</style></head><body>
    \\<div class="card" id="card">
    \\  <h2 id="title">Waiting for request…</h2>
    \\  <p><b>Action:</b> <code id="action">—</code></p>
    \\  <p><b>Args SHA-256:</b> <code id="hash">—</code></p>
    \\  <p><b>Summary:</b> <span id="summary">—</span></p>
    \\  <p><b>Trust phrase:</b> <code id="phrase">—</code></p>
    \\  <button class="ok" id="approve" disabled>Approve with Face ID</button>
    \\  <button class="no" id="deny" disabled>Deny</button>
    \\  <p id="status" class="muted"></p>
    \\</div>
    \\<script>
    \\const b64uToBuf = s => { const p = s.replace(/-/g,'+').replace(/_/g,'/'); return Uint8Array.from(atob(p + '='.repeat((4 - p.length % 4) % 4)), c => c.charCodeAt(0)); };
    \\const bufToB64u = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
    \\let activeId = null, busy = false;
    \\const pathParts = location.pathname.split('/').filter(Boolean);
    \\const fixedId = (pathParts[0] === 'approve' && pathParts[1]) ? pathParts[1] : null;
    \\async function poll() {
    \\  if (busy) return;
    \\  try {
    \\    const url = fixedId ? ('/api/pending/' + encodeURIComponent(fixedId)) : '/api/pending';
    \\    const r = await fetch(url, {cache: 'no-store'});
    \\    const card = document.getElementById('card');
    \\    if (!r.ok) {
    \\      if (activeId !== null) {
    \\        activeId = null;
    \\        document.getElementById('title').textContent = 'No pending request';
    \\        document.getElementById('approve').disabled = true;
    \\        document.getElementById('deny').disabled = true;
    \\        card.className = 'card';
    \\      } else {
    \\        document.getElementById('title').textContent = 'No pending request';
    \\      }
    \\      return;
    \\    }
    \\    const req = await r.json();
    \\    if (req.id === activeId) return;
    \\    activeId = req.id;
    \\    document.getElementById('title').textContent = 'Approve on M1 Air';
    \\    document.getElementById('action').textContent = req.action;
    \\    document.getElementById('hash').textContent = req.args_sha256.slice(0, 16);
    \\    document.getElementById('summary').textContent = req.summary;
    \\    document.getElementById('phrase').textContent = req.trust_phrase;
    \\    document.getElementById('status').textContent = '';
    \\    card.className = 'card' + (req.risk === 'danger' ? ' danger' : req.risk === 'warn' ? ' warn' : '');
    \\    const btn = document.getElementById('approve');
    \\    const deny = document.getElementById('deny');
    \\    btn.disabled = false;
    \\    deny.disabled = false;
    \\    btn.onclick = async () => {
    \\      busy = true; btn.disabled = true; deny.disabled = true;
    \\      try {
    \\        const opts = { challenge: b64uToBuf(req.challenge_b64u), rpId: req.rp_id, userVerification: 'required', timeout: 60000 };
    \\        if (req.cred_id_b64u) opts.allowCredentials = [{ type: 'public-key', id: b64uToBuf(req.cred_id_b64u) }];
    \\        const cred = await navigator.credentials.get({ publicKey: opts });
    \\        const res = await fetch('/api/assert/' + encodeURIComponent(req.id), {
    \\          method: 'POST',
    \\          headers: {'Content-Type': 'application/json'},
    \\          body: JSON.stringify({
    \\            authenticatorData: bufToB64u(cred.response.authenticatorData),
    \\            clientDataJSON: bufToB64u(cred.response.clientDataJSON),
    \\            signature: bufToB64u(cred.response.signature)
    \\          })
    \\        });
    \\        document.getElementById('status').textContent = res.ok ? 'Approved!' : ('Rejected: ' + await res.text());
    \\      } catch (e) { document.getElementById('status').textContent = 'Error: ' + e; }
    \\      busy = false;
    \\    };
    \\    deny.onclick = async () => {
    \\      busy = true; btn.disabled = true; deny.disabled = true;
    \\      await fetch('/api/deny/' + encodeURIComponent(req.id), {method: 'POST'});
    \\      document.getElementById('status').textContent = 'Denied.';
    \\      busy = false;
    \\    };
    \\  } catch (_) {}
    \\}
    \\poll();
    \\setInterval(poll, 1000);
    \\</script></body></html>
;

/// Root-gated one-time Passkey enrollment page served at GET /enroll/<token>.
pub const enroll_page_html =
    \\<!doctype html>
    \\<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    \\<title>biogate — Enroll iPhone Passkey</title>
    \\<style>
    \\body{margin:0;padding:20px;background:#11111b;color:#cdd6f4;font:15px/1.5 -apple-system,system-ui,sans-serif}
    \\.card{max-width:440px;margin:24px auto;padding:20px;border-radius:16px;background:rgba(30,30,46,.88);border:1px solid rgba(137,180,250,.45)}
    \\code{font:13px ui-monospace,Menlo,monospace;background:#181825;padding:2px 6px;border-radius:4px;word-break:break-all}
    \\button{width:100%;padding:14px;border:0;border-radius:12px;font-size:16px;font-weight:700;margin-top:14px;cursor:pointer;background:#89b4fa;color:#11111b}
    \\button:disabled{opacity:.45}
    \\</style></head><body>
    \\<div class="card">
    \\  <h2>Enroll iPhone Face ID Passkey</h2>
    \\  <p>Binds a P-256 passkey for <code id="rp">—</code> to root-owned <code>biogate</code> on your M1 Air.</p>
    \\  <button id="go" disabled>Create Passkey with Face ID</button>
    \\  <p id="status"></p>
    \\</div>
    \\<script>
    \\const b64uToBuf = s => { const p = s.replace(/-/g,'+').replace(/_/g,'/'); return Uint8Array.from(atob(p + '='.repeat((4 - p.length % 4) % 4)), c => c.charCodeAt(0)); };
    \\const bufToB64u = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
    \\(async () => {
    \\  const tok = location.pathname.split('/').pop();
    \\  const st = document.getElementById('status');
    \\  const r = await fetch('/api/enroll-info/' + encodeURIComponent(tok), {cache: 'no-store'});
    \\  if (!r.ok) { st.textContent = 'Invalid or expired enrollment token.'; return; }
    \\  const info = await r.json();
    \\  document.getElementById('rp').textContent = info.rp_id;
    \\  const btn = document.getElementById('go');
    \\  btn.disabled = false;
    \\  btn.onclick = async () => {
    \\    btn.disabled = true;
    \\    try {
    \\      const cred = await navigator.credentials.create({
    \\        publicKey: {
    \\          challenge: b64uToBuf(info.challenge_b64u),
    \\          rp: { id: info.rp_id, name: 'biogate — M1 Air' },
    \\          user: { id: new Uint8Array([1,0,0,0,1,0,0,0]), name: 'engstrand@asahi-guix', displayName: 'engstrand' },
    \\          pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
    \\          authenticatorSelection: { userVerification: 'required', residentKey: 'required' },
    \\          timeout: 60000
    \\        }
    \\      });
    \\      const spki = new Uint8Array(cred.response.getPublicKey());
    \\      const sec1 = spki.slice(spki.length - 65);
    \\      if (sec1.length !== 65 || sec1[0] !== 4) throw new Error('Expected P-256 uncompressed SEC1 key');
    \\      const res = await fetch('/api/enroll/' + encodeURIComponent(tok), {
    \\        method: 'POST',
    \\        headers: {'Content-Type': 'application/json'},
    \\        body: JSON.stringify({ credId: bufToB64u(cred.rawId), pubkeySec1: bufToB64u(sec1) })
    \\      });
    \\      st.textContent = res.ok ? 'Passkey enrolled! You can bookmark / on this port for Face ID approvals.' : ('Enroll failed: ' + await res.text());
    \\    } catch (e) { st.textContent = 'Error: ' + e; btn.disabled = false; }
    \\  };
    \\})();
    \\</script></body></html>
;

// ---- Unit Tests ----

test "WebAuthn P-256 assertion verification and tamper/rollback rejection" {
    const t = std.testing;
    const seed: [EcdsaP256.KeyPair.seed_length]u8 = @splat(0x37);
    const kp = try EcdsaP256.KeyPair.generateDeterministic(seed);
    var rec = PasskeyRecord{
        .pubkey_sec1 = kp.public_key.toUncompressedSec1(),
        .last_sign_count = 10,
        .enforce_nonzero_counter = true,
    };

    const rp_id = "asahi-guix.tail.ts.net";
    const origin = "https://asahi-guix.tail.ts.net:8444";
    const nonce: [16]u8 = @splat(0xAA);
    const args_h: [32]u8 = @splat(0xBB);
    const chal = computeChallenge(nonce, args_h);

    var b64_buf: [64]u8 = undefined;
    const b64_chal = base64UrlNoPadEncode(&chal, &b64_buf);
    var client_buf: [256]u8 = undefined;
    const client_json = try std.fmt.bufPrint(&client_buf, "{{\"type\":\"webauthn.get\",\"challenge\":\"{s}\",\"origin\":\"{s}\"}}", .{ b64_chal, origin });

    // Helper to build a signed authenticatorData + DER sig.
    const makeAuth = struct {
        fn build(
            keypair: EcdsaP256.KeyPair,
            rp: []const u8,
            flags: u8,
            count: u32,
            cjson: []const u8,
            auth_out: *[37]u8,
            der_out: *[EcdsaP256.Signature.der_encoded_length_max]u8,
        ) ![]const u8 {
            var rph: [32]u8 = undefined;
            Sha256.hash(rp, &rph, .{});
            @memcpy(auth_out[0..32], &rph);
            auth_out[32] = flags;
            std.mem.writeInt(u32, auth_out[33..37], count, .big);

            var ch: [32]u8 = undefined;
            Sha256.hash(cjson, &ch, .{});
            var signer = try keypair.signer(null);
            signer.update(auth_out);
            signer.update(&ch);
            const sig = try signer.finalize();
            return sig.toDer(der_out);
        }
    }.build;

    var auth_data: [37]u8 = undefined;
    var der_buf: [EcdsaP256.Signature.der_encoded_length_max]u8 = undefined;

    // Valid assertion with UP|UV and signCount=11
    const der = try makeAuth(kp, rp_id, FLAG_UP | FLAG_UV, 11, client_json, &auth_data, &der_buf);
    const ok_res = try verifyAssertion(&rec, .{
        .rp_id = rp_id,
        .expected_origin = origin,
        .expected_challenge = chal,
        .authenticator_data = &auth_data,
        .client_data_json = client_json,
        .signature_der = der,
    });
    try t.expectEqual(@as(u32, 11), ok_res.new_sign_count);
    try t.expectEqual(@as(u32, 11), rec.last_sign_count);

    // Replay / signCount rollback (11 <= 11) must fail
    try t.expectError(error.SignCountRollback, verifyAssertion(&rec, .{
        .rp_id = rp_id,
        .expected_origin = origin,
        .expected_challenge = chal,
        .authenticator_data = &auth_data,
        .client_data_json = client_json,
        .signature_der = der,
    }));

    // Missing UV flag must fail
    const der_nouv = try makeAuth(kp, rp_id, FLAG_UP, 12, client_json, &auth_data, &der_buf);
    try t.expectError(error.UserNotVerified, verifyAssertion(&rec, .{
        .rp_id = rp_id,
        .expected_origin = origin,
        .expected_challenge = chal,
        .authenticator_data = &auth_data,
        .client_data_json = client_json,
        .signature_der = der_nouv,
    }));

    // Wrong rpIdHash must fail
    const der_badrp = try makeAuth(kp, "evil.ts.net", FLAG_UP | FLAG_UV, 12, client_json, &auth_data, &der_buf);
    try t.expectError(error.RpIdMismatch, verifyAssertion(&rec, .{
        .rp_id = rp_id,
        .expected_origin = origin,
        .expected_challenge = chal,
        .authenticator_data = &auth_data,
        .client_data_json = client_json,
        .signature_der = der_badrp,
    }));

    // Challenge mismatch must fail
    const der_12 = try makeAuth(kp, rp_id, FLAG_UP | FLAG_UV, 12, client_json, &auth_data, &der_buf);
    try t.expectError(error.ChallengeMismatch, verifyAssertion(&rec, .{
        .rp_id = rp_id,
        .expected_origin = origin,
        .expected_challenge = @splat(0x00),
        .authenticator_data = &auth_data,
        .client_data_json = client_json,
        .signature_der = der_12,
    }));

    // Passkey serialization roundtrip + JSON/base64url helpers
    rec.cred_id_len = 4;
    rec.cred_id[0..4].* = .{ 0xde, 0xad, 0xbe, 0xef };
    var ser_buf: [512]u8 = undefined;
    const ser = try serializePasskey(&rec, &ser_buf);
    const parsed = try parsePasskey(ser);
    try t.expectEqual(@as(usize, 4), parsed.cred_id_len);
    try t.expectEqualSlices(u8, rec.cred_id[0..4], parsed.cred_id[0..4]);
    try t.expectEqualSlices(u8, &rec.pubkey_sec1, &parsed.pubkey_sec1);
    try t.expectEqual(rec.last_sign_count, parsed.last_sign_count);

    var dec_buf: [64]u8 = undefined;
    const dec = base64UrlDecode(b64_chal, &dec_buf).?;
    try t.expectEqualSlices(u8, &chal, dec);
    try t.expectEqualStrings("hello_world", extractJsonString("{\"a\":\"hello_world\",\"b\":\"x\"}", "a").?);
}
