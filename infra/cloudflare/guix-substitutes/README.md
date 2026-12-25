# Cloudflare R2 Caches & Guix Substitutes Worker

Two R2 buckets back `guix-builder` (`cax21`) at ~$0–$2/mo with $0 egress:

1. **`bazel-remote-cache`** — private S3 backend for `bazel-remote` on `guix-builder` (`/etc/bazel-cache/r2.yaml`), keeping a 3 GiB hot LRU on local NVMe.
2. **`guix-substitutes`** — signed `.narinfo` + `.nar.zst` files mirrored by `builder-prebuild` (`/var/lib/prebuild/r2.edn`), served read-only over HTTPS by this Worker behind a 256-bit secret path prefix.

## One-time Cloudflare setup

`cf` comes from Guix Home (`modules/engstrand/packages/cloudflare-cf.scm`), so
nothing here needs `npm install`. Run from the repository root:

```sh
# 1. Log in, then create the two R2 buckets and automatic expiration rules
#    (maxAge is in seconds: 45d = 3888000, 30d = 2592000)
cf auth login
cf r2 buckets create --name guix-substitutes
cf r2 buckets create --name bazel-remote-cache
cf r2 buckets lifecycle replace guix-substitutes --rules '[{"id":"expire-45d","enabled":true,"conditions":{"prefix":""},"deleteObjectsTransition":{"condition":{"type":"Age","maxAge":3888000}}}]'
cf r2 buckets lifecycle replace bazel-remote-cache --rules '[{"id":"expire-30d","enabled":true,"conditions":{"prefix":""},"deleteObjectsTransition":{"condition":{"type":"Age","maxAge":2592000}}}]'

# 2. Deploy the read-only Worker, then set a secret path token
#    (openssl is not in PATH on Guix; use node)
infra/cloudflare/guix-substitutes/deploy.bb
#    The secret never appears in argv (visible in /proc/<pid>/cmdline), so it
#    goes through a 0600 temp file and stdin. This also writes the laptop URL
#    file used in step 2 of "Wiring credentials"; replace <subdomain>.
(
  umask 077
  tmp=$(mktemp)
  trap 'rm -f "$tmp"' EXIT
  node -e 'process.stdout.write(require("crypto").randomBytes(32).toString("hex"))' > "$tmp"
  cf workers secrets update SUBSTITUTE_SECRET --worker guix-substitutes --type secret_text < "$tmp"
  mkdir -p local
  printf 'https://guix-substitutes.<subdomain>.workers.dev/%s\n' "$(cat "$tmp")" > local/r2-substitutes-url
)
```

Every command above except `cf auth login` takes `--dry-run`. `deploy.bb` holds
the Worker's name, compatibility date and R2 binding. It runs
`cf deploy --prebuilt` on `src/index.mjs`, because a plain `cf deploy` needs
wrangler or Vite in `node_modules`. A later deploy keeps the secret.

## Wiring credentials (never committed)

1. **Create two scoped R2 API Tokens** in Cloudflare Dashboard → R2 → Manage R2 API Tokens (Object Read & Write, scoped per bucket):
   - `bazel-remote-cache` token → on `guix-builder`, write `/etc/bazel-cache/r2.yaml` (`chmod 600`, `chown bazel-cache:bazel-cache`):
     ```yaml
     s3_proxy:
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
   The step 1 snippet already wrote the Worker URL + secret (single line, no trailing slash) to gitignored `local/r2-substitutes-url` (mode 600).
   Then run `make switch` — `asahi.scm` automatically places R2 first in `substitute-urls` (ahead of `guix-builder:8080` and upstream Guix).
3. **Reclaim `guix-builder` disk:** once `make builder` confirms R2 substitutes are live, lower `%publish-cache-ttl` in `modules/engstrand/system/builder.scm` from 3 days to `(* 2 3600)` and run `make builder ACTION=deploy`.
