import assert from "node:assert/strict";
import test from "node:test";
import { handleRequest, isAllowedKey, parseSecretPath, timingSafeEqualString } from "./src/index.mjs";

const SECRET = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
const HASH = "0123456789abcdfghijklmnpqrsvwxyz"; // 32 nix-base32 chars (no e, o, t, u)

function makeFakeBucket(entries) {
  const map = new Map(Object.entries(entries));
  return {
    async head(key) {
      const val = map.get(key);
      if (val == null) return null;
      return { size: val.length, httpEtag: `"etag-${key}"` };
    },
    async get(key) {
      const val = map.get(key);
      if (val == null) return null;
      return {
        body: val,
        size: val.length,
        httpEtag: `"etag-${key}"`,
      };
    },
  };
}

test("isAllowedKey accepts only Guix substitute paths and rejects traversal", () => {
  assert.equal(isAllowedKey("nix-cache-info"), true);
  assert.equal(isAllowedKey(`${HASH}.narinfo`), true);
  assert.equal(isAllowedKey(`nar/zstd/${HASH}-segel-0.1.0`), true);
  assert.equal(isAllowedKey(`nar/${HASH}-glibc-2.39`), true);

  for (const bad of [
    "",
    "../secret",
    "nar/zstd/../../etc/passwd",
    "arbitrary/file.txt",
    "e".repeat(32) + ".narinfo", // 'e' is not valid nix-base32
    "nar/zstd/short-pkg",
    `nar/zstd/${HASH}-pkg/nested`,
    "/nix-cache-info",
  ]) {
    assert.equal(isAllowedKey(bad), false, `should reject ${bad}`);
  }
});

test("parseSecretPath splits token and key cleanly", () => {
  assert.deepEqual(parseSecretPath(`/${SECRET}/nix-cache-info`), {
    token: SECRET,
    key: "nix-cache-info",
  });
  assert.equal(parseSecretPath("/"), null);
  assert.equal(parseSecretPath(`/${SECRET}`), null);
});

test("timingSafeEqualString matches equal secrets and rejects mismatches", async () => {
  assert.equal(await timingSafeEqualString(SECRET, SECRET), true);
  assert.equal(await timingSafeEqualString(SECRET, SECRET.slice(0, -1) + "0"), false);
  assert.equal(await timingSafeEqualString(SECRET, "short"), false);
  assert.equal(await timingSafeEqualString("", ""), false);
});

test("handleRequest enforces read-only methods, auth, key validation, and streaming reads", async () => {
  const bucket = makeFakeBucket({
    "nix-cache-info": "StoreDir: /gnu/store\nWantMassQuery: 1\nPriority: 100\n",
    [`${HASH}.narinfo`]: `StorePath: /gnu/store/${HASH}-segel-0.1.0\nURL: nar/zstd/${HASH}-segel-0.1.0\n`,
    [`nar/zstd/${HASH}-segel-0.1.0`]: "zstd-nar-bytes",
  });
  const env = { SUBSTITUTE_SECRET: SECRET, GUIX_SUBSTITUTES: bucket };

  // Write methods rejected with 405.
  const putRes = await handleRequest(
    new Request(`https://subs.example/${SECRET}/nix-cache-info`, { method: "PUT", body: "x" }),
    env,
  );
  assert.equal(putRes.status, 405);

  // Wrong secret returns 404 (not 403).
  const badAuth = await handleRequest(
    new Request("https://subs.example/wrong-secret/nix-cache-info"),
    env,
  );
  assert.equal(badAuth.status, 404);

  // Valid GET nix-cache-info.
  const infoRes = await handleRequest(
    new Request(`https://subs.example/${SECRET}/nix-cache-info`),
    env,
  );
  assert.equal(infoRes.status, 200);
  assert.match(await infoRes.text(), /StoreDir: \/gnu\/store/);
  assert.equal(infoRes.headers.get("Content-Type"), "text/x-nix-cache-info; charset=utf-8");

  // Valid HEAD .narinfo.
  const headRes = await handleRequest(
    new Request(`https://subs.example/${SECRET}/${HASH}.narinfo`, { method: "HEAD" }),
    env,
  );
  assert.equal(headRes.status, 200);
  assert.equal(headRes.headers.get("Content-Type"), "application/x-nix-narinfo; charset=utf-8");

  // Valid GET nar/zstd/... sets immutable Cache-Control.
  const narRes = await handleRequest(
    new Request(`https://subs.example/${SECRET}/nar/zstd/${HASH}-segel-0.1.0`),
    env,
  );
  assert.equal(narRes.status, 200);
  assert.equal(await narRes.text(), "zstd-nar-bytes");
  assert.match(narRes.headers.get("Cache-Control"), /immutable/);

  // Missing object returns 404.
  const missRes = await handleRequest(
    new Request(`https://subs.example/${SECRET}/${"z".repeat(32)}.narinfo`),
    env,
  );
  assert.equal(missRes.status, 404);
});
