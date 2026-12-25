// Declarative Cloudflare Worker + R2 binding for private Guix substitutes.
// Strictly read-only (GET/HEAD) with a constant-time secret path prefix:
//   https://<worker-or-custom-domain>/<SUBSTITUTE_SECRET>/<key>
// Setup steps (never commit credentials or SUBSTITUTE_SECRET): see README.md.
import { bindings, defineConfig } from "cf/config";

export default defineConfig({
	worker: {
		name: "guix-substitutes",
		compatibilityDate: "2026-12-01",
		entrypoint: "src/index.mjs",
		workersDev: true,
		env: {
			GUIX_SUBSTITUTES: bindings.r2({ name: "guix-substitutes" }),
		},
	},
});
