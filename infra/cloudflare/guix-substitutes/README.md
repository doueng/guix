# Cloudflare R2 Caches & Guix Substitutes Worker

Two R2 buckets back `guix-builder` (`cax21`) at ~$0–$2/mo with $0 egress:

1. **`bazel-remote-cache`** — private S3 backend for `bazel-remote` on `guix-builder` (`/etc/bazel-cache/r2.yaml`), keeping a 3 GiB hot LRU on local NVMe.
2. **`guix-substitutes`** — signed `.narinfo` + `.nar.zst` files mirrored by `builder-prebuild` (`/var/lib/prebuild/r2.edn`), served read-only over HTTPS by this Worker behind a 256-bit secret path prefix.

## One-time Cloudflare setup

```sh
cd infra/cloudflare/guix-substitutes

# 1. Create the two R2 buckets and automatic expiration rules
wrangler r2 bucket create guix-substitutes
wrangler r2 bucket create bazel-remote-cache
wrangler r2 bucket lifecycle add guix-substitutes expire-45d --expire-days 45
wrangler r2 bucket lifecycle add bazel-remote-cache expire-30d --expire-days 30

# 2. Generate a secret path token and deploy the read-only Worker
SECRET=$(openssl rand -hex 32)
printf '%s' "$SECRET" | wrangler secret put SUBSTITUTE_SECRET
wrangler deploy
```

## Wiring credentials (never committed)

1. **Create two scoped R2 API Tokens** in Cloudflare Dashboard → R2 → Manage R2 API Tokens (Object Read & Write, scoped per bucket):
   - `bazel-remote-cache` token → on `guix-builder`, write `/etc/bazel-cache/r2.yaml` (`chmod 600`, `chown bazel-cache:bazel-cache`):
     ```yaml
     s3:
       endpoint: <ACCOUNT_ID>.r2.cloudflarestorage.com
       bucket: bazel-remote-cache
       prefix: cas/
       auth_method: access_key
       access_key_id: <BAZEL_KEY_ID>
       secret_access_key: <BAZEL_SECRET>
       bucket_lookup_type: path
       disable_ssl: false
     ```
     Then restart `herd restart bazel-cache` on `guix-builder`.
   - `guix-substitutes` token → on `guix-builder`, write `/var/lib/prebuild/r2.edn` (`chmod 600`, `chown prebuild:users`):
     ```clojure
     {:endpoint "https://<ACCOUNT_ID>.r2.cloudflarestorage.com"
      :bucket "guix-substitutes"
      :access-key-id "<GUIX_KEY_ID>"
      :secret-access-key "<GUIX_SECRET>"}
     ```
     Backfill the current store closures with:
     ```sh
     tailscale ssh root@guix-builder su -s /bin/sh prebuild -c '/var/lib/prebuild/git-shell-commands/prebuild r2-sync'
     ```
2. **Enable R2 substitutes on the laptop (`asahi-guix`):**
   Write the Worker URL + secret (single line, no trailing slash) to gitignored `local/r2-substitutes-url`:
   ```sh
   mkdir -p local
   printf 'https://guix-substitutes.<subdomain>.workers.dev/%s\n' "$SECRET" > local/r2-substitutes-url
   chmod 600 local/r2-substitutes-url
   ```
   Then run `make switch` — `asahi.scm` automatically places R2 first in `substitute-urls` (ahead of `guix-builder:8080` and upstream Guix).
3. **Reclaim `guix-builder` disk:** once `make builder` confirms R2 substitutes are live, lower `%publish-cache-ttl` in `modules/engstrand/system/builder.scm` from 3 days to `(* 2 3600)` and run `make builder ACTION=deploy`.
