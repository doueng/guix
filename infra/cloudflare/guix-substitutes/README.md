# Cloudflare R2 Caches & Guix Substitutes Worker

Two R2 buckets back `guix-builder` (`cax31`):

1. **`bazel-remote-cache`** — S3 backend for `bazel-remote` (`/etc/bazel-cache/r2.yaml`, 24 GiB local NVMe cache in `modules/engstrand/system/bazel-cache.scm`).
2. **`guix-substitutes`** — signed `.narinfo` + `.nar.zst` files mirrored by `builder-prebuild` (`/var/lib/prebuild/r2.edn`), served read-only over HTTPS by `src/index.mjs` behind a `SUBSTITUTE_SECRET` path prefix.

## Deploy & test

`deploy.bb` uploads `src/index.mjs` directly via the Cloudflare Workers v4 REST API (needs `CLOUDFLARE_API_TOKEN` / `~/.config/cloudflare/api-token` and `CLOUDFLARE_ACCOUNT_ID` / `~/.config/cloudflare/account-id`):

```sh
node --test infra/cloudflare/guix-substitutes/test.mjs
snabb infra/cloudflare/guix-substitutes/deploy.bb --dry-run
snabb infra/cloudflare/guix-substitutes/deploy.bb
```

## Credentials (never committed)

- `guix-builder`: scoped R2 API tokens in `/etc/bazel-cache/r2.yaml` (`bazel-cache:bazel-cache`, `0600`, then `herd restart bazel-cache`) and `/var/lib/prebuild/r2.edn` (`prebuild:users`, `0600`; backfill via `builder-prebuild r2-sync`).
- Laptop (`asahi-guix`): single-line Worker URL + secret (`https://guix-substitutes.<subdomain>.workers.dev/<secret>`) in gitignored `local/r2-substitutes-url` (`0600`); wired into `substitute-urls` via `modules/engstrand/system/builder-keys.scm` -> `asahi.scm`.
