import { homedir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

export default async function sciCodemode(pi: ExtensionAPI) {
	const checkout = process.env.PI_SCI_DIR || join(homedir(), "projects/pi-sci");
	const implementation = pathToFileURL(join(checkout, "extension/index.ts"));
	const factory = (await import(implementation.href)).default;
	return factory(pi);
}
