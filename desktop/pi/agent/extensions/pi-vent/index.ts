// Vendored from @howaboua/pi-vent v0.2.3
// Upstream: https://github.com/IgorWarzocha/pi-vent
// License: MIT (see LICENSE in this directory)
// Changed here: entries go to varv's vent log first, and to VENT.md without it.

import { appendFile, readFile, writeFile } from "node:fs/promises";
import { resolve } from "node:path";
import { withFileMutationQueue, type ExtensionAPI } from "@earendil-works/pi-coding-agent";
import { Text } from "@earendil-works/pi-tui";
import { Type } from "typebox";

const ventSchema = Type.Object(
  {
    thought: Type.String({
      description: "Vent entry text.",
    }),
    trigger: Type.Optional(
      Type.String({ description: "Optional short trigger label." }),
    ),
  },
  { additionalProperties: false },
);

const VARV_TIMEOUT_MS = 20_000;

function clean(input: string): string {
  return input.trim().replace(/\r\n/g, "\n");
}

/**
 * Sends text to varv's vent log, the one its Workers report to. Returns the
 * vent's id, or why it was not recorded.
 */
async function ventToVarv(pi: ExtensionAPI, text: string): Promise<{ id: string } | { failure: string }> {
  // A JSON string literal is also an EDN one.
  const args = ["super", "vent!", `{:text ${JSON.stringify(text)}}`];
  const { code, stdout, stderr, killed } = await pi.exec("varv", args, { timeout: VARV_TIMEOUT_MS });
  if (killed) return { failure: `no answer in ${VARV_TIMEOUT_MS / 1000} s` };
  // The entry printed back quotes the text, where a quote is escaped, so only the real key matches.
  const id = /:id "(v\d+)"/.exec(stdout)?.[1];
  if (code === 0 && id) return { id };
  return { failure: (stderr.trim() || stdout.trim() || `exit ${code}`).split("\n")[0] };
}

async function fileExists(path: string): Promise<boolean> {
  try {
    await readFile(path, "utf8");
    return true;
  } catch (error: unknown) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") return false;
    throw error;
  }
}

export default function ventExtension(pi: ExtensionAPI) {
  pi.registerTool({
    name: "vent",
    label: "vent",
    description: "Report workflow-friction feedback to varv's central vent log (VENT.md in the workspace when varv is unavailable).",
    promptSnippet: "Log repeated workflow friction.",
    promptGuidelines: [
      "vent: Use for repeated or systemic workflow friction, especially when the same manual workaround happens more than once.",
      "vent: Use after a second hook/tool failure with the same root cause, or when tool output forces the same retry sequence.",
      "vent: Use when project instructions, docs, or tooling cause avoidable backtracking that should become automation, docs, or workflow fixes.",
      "vent: Do not use for one-off lint/type errors or ordinary coding mistakes.",
      "vent: Call near the end of the turn after completing the task; batch related feedback instead of calling repeatedly.",
      "vent: Include what failed, what workaround was repeated, and what would prevent it next time; never use vent as a substitute for finishing the task.",
    ],
    parameters: ventSchema,
    executionMode: "sequential",

    async execute(_toolCallId, params, _signal, _onUpdate, ctx) {
      const thought = clean(params.thought);
      if (!thought) throw new Error("vent.thought must not be empty");

      const trigger = params.trigger ? clean(params.trigger) : undefined;
      const now = new Date();
      const timestamp =
        [
          String(now.getFullYear()).slice(-2),
          String(now.getMonth() + 1).padStart(2, "0"),
          String(now.getDate()).padStart(2, "0"),
        ].join("-") +
        " " +
        [String(now.getHours()).padStart(2, "0"), String(now.getMinutes()).padStart(2, "0")].join(":");

      const sent = await ventToVarv(pi, `[pi ${ctx.cwd}] ${trigger ? `${trigger}: ` : ""}${thought}`);
      if ("id" in sent) {
        return {
          content: [{ type: "text" as const, text: `Recorded vent ${sent.id} in varv's vent log (${timestamp}).` }],
          details: { path: `varv ${sent.id}`, timestamp, trigger, thought },
        };
      }

      const ventPath = resolve(ctx.cwd, "VENT.md");
      const heading =
        "# VENT\n\nFeedback log. Repeated/systemic workflow friction that should become future automation, docs, or workflow fixes.\n\n";
      const entry = [`## ${timestamp}${trigger ? ` — ${trigger}` : ""}`, "", thought, ""].join("\n");

      return withFileMutationQueue(ventPath, async () => {
        if (!(await fileExists(ventPath))) {
          await writeFile(ventPath, heading, "utf8");
        }
        await appendFile(ventPath, entry, "utf8");

        return {
          content: [{ type: "text" as const, text: `varv did not record it (${sent.failure}); appended vent entry to VENT.md (${timestamp}).` }],
          details: { path: "VENT.md", timestamp, trigger, thought },
        };
      });
    },

    renderCall(args, theme, _context) {
      const trigger = typeof args?.trigger === "string" && args.trigger.trim() ? ` ${args.trigger.trim()}` : "";
      return new Text(`${theme.fg("toolTitle", theme.bold("vent"))}${theme.fg("muted", trigger)}`, 0, 0);
    },

    renderResult(result, { expanded }, theme) {
      const details = result.details as { path?: unknown; timestamp?: unknown; thought?: unknown } | undefined;
      const timestamp = typeof details?.timestamp === "string" ? details.timestamp : "saved";
      const path = typeof details?.path === "string" ? details.path : "VENT.md";
      let text = `${theme.fg("success", "✓")} wrote ${theme.fg("accent", path)} ${theme.fg("dim", timestamp)}`;

      if (expanded && typeof details?.thought === "string") {
        text += `\n\n${details.thought}`;
      }

      return new Text(text, 0, 0);
    },
  });
}
