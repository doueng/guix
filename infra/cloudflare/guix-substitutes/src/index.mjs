// Read-only Cloudflare Worker serving Guix substitutes from R2 behind a
// secret URL path prefix (`/<SUBSTITUTE_SECRET>/<key>`).
//
// Why a secret path? `guix substitute` does not natively send HTTP Authorization
// headers, while every `.narinfo` is still cryptographically Ed25519-verified
// against `/etc/guix/acl`. Constant-time comparison on SHA-256 digests avoids
// timing/length leaks and returns 404 on any auth or path mismatch.

const HASH32 = "[0-9a-df-np-sv-z]{32}";
const NARINFO_RE = new RegExp(`^${HASH32}\\.narinfo$`);
const NAR_RE = new RegExp(`^nar/(?:(?:zstd|gzip|lzip|xz)/)?${HASH32}-[A-Za-z0-9+._?=+-]+$`);

export function isAllowedKey(key) {
  if (typeof key !== "string" || key.length === 0 || key.length > 512) {
    return false;
  }
  if (key.includes("..") || key.startsWith("/") || key.includes("\\")) {
    return false;
  }
  return key === "nix-cache-info" || NARINFO_RE.test(key) || NAR_RE.test(key);
}

export function parseSecretPath(pathname) {
  if (!pathname.startsWith("/")) return null;
  const rest = pathname.slice(1);
  const slash = rest.indexOf("/");
  if (slash <= 0) return null;
  const token = rest.slice(0, slash);
  const key = rest.slice(slash + 1);
  return { token, key };
}

async function sha256Bytes(text) {
  const buf = new TextEncoder().encode(text);
  const digest = await crypto.subtle.digest("SHA-256", buf);
  return new Uint8Array(digest);
}

export async function timingSafeEqualString(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length === 0 || b.length === 0) {
    return false;
  }
  const [ha, hb] = await Promise.all([sha256Bytes(a), sha256Bytes(b)]);
  if (typeof crypto.subtle.timingSafeEqual === "function") {
    return crypto.subtle.timingSafeEqual(ha, hb);
  }
  let diff = 0;
  for (let i = 0; i < ha.length; i++) {
    diff |= ha[i] ^ hb[i];
  }
  return diff === 0;
}

function contentTypeFor(key) {
  if (key === "nix-cache-info") return "text/x-nix-cache-info; charset=utf-8";
  if (key.endsWith(".narinfo")) return "application/x-nix-narinfo; charset=utf-8";
  return "application/octet-stream";
}

function cacheControlFor(key) {
  if (key.startsWith("nar/")) return "public, max-age=31536000, immutable";
  return "public, max-age=3600";
}

export async function handleRequest(request, env) {
  if (request.method !== "GET" && request.method !== "HEAD") {
    return new Response("Method Not Allowed\n", {
      status: 405,
      headers: { Allow: "GET, HEAD" },
    });
  }

  const secret = env?.SUBSTITUTE_SECRET;
  const bucket = env?.GUIX_SUBSTITUTES;
  if (!secret || !bucket) {
    return new Response("Service Misconfigured\n", { status: 503 });
  }

  let pathname;
  try {
    pathname = new URL(request.url).pathname;
  } catch {
    return new Response("Bad Request\n", { status: 400 });
  }

  const parsed = parseSecretPath(pathname);
  if (!parsed) {
    return new Response("Not Found\n", { status: 404 });
  }

  const authed = await timingSafeEqualString(parsed.token, secret);
  if (!authed || !isAllowedKey(parsed.key)) {
    return new Response("Not Found\n", { status: 404 });
  }

  const headers = new Headers();
  headers.set("Content-Type", contentTypeFor(parsed.key));
  headers.set("Cache-Control", cacheControlFor(parsed.key));
  headers.set("X-Robots-Tag", "noindex, nofollow");

  if (request.method === "HEAD") {
    const head = await bucket.head(parsed.key);
    if (!head) return new Response("Not Found\n", { status: 404 });
    if (head.httpEtag) headers.set("ETag", head.httpEtag);
    if (typeof head.size === "number") headers.set("Content-Length", String(head.size));
    return new Response(null, { status: 200, headers });
  }

  const obj = await bucket.get(parsed.key, {
    onlyIf: request.headers,
    range: request.headers,
  });
  if (!obj) {
    return new Response("Not Found\n", { status: 404 });
  }
  if (obj.httpEtag) headers.set("ETag", obj.httpEtag);
  if (typeof obj.size === "number" && !obj.range) {
    headers.set("Content-Length", String(obj.size));
  }
  if (obj.body == null) {
    return new Response(null, { status: 304, headers });
  }
  return new Response(obj.body, { status: 200, headers });
}

export default {
  fetch: handleRequest,
};
