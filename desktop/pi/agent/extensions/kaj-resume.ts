// Reports this session to Kaj (OSC 7577) so a restored pane resumes it; same protocol as desktop/lib/resume.clj.
import { createHash } from "node:crypto";
import { existsSync, writeFileSync } from "node:fs";
import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";

export type Report = { pid: number; time: number; argv?: string[]; cwd?: string; clear?: boolean };

const b64 = (s: string) => Buffer.from(s, "utf8").toString("base64");
const reportable = (s: string) => !/[\u0000-\u001f\u007f-\u009f]/.test(s);

export function resumeSequence(report: Report, token: string): string | undefined {
  const { pid, time, argv = [], cwd, clear } = report;
  let body: string;
  if (clear) body = `pid=${pid}:time=${time}:clear=1`;
  else {
    const [program] = argv;
    if (!program || program.startsWith("-") || (program.includes("/") && !program.startsWith("/"))) return undefined;
    if (argv.length > 64 || !argv.every(reportable)) return undefined;
    if (cwd !== undefined && !(cwd.startsWith("/") && reportable(cwd))) return undefined;
    body = `pid=${pid}:time=${time}:argv=${argv.map(b64).join(",")}` + (cwd ? `:cwd=${b64(cwd)}` : "");
  }
  const mac = createHash("sha256").update(`${body}:${token}`, "utf8").digest("hex");
  const seq = `\x1b]7577;${body}:mac=${mac}\x1b\\`;
  return Buffer.byteLength(seq) <= 2048 ? seq : undefined;
}

export function resumeArgv(sessionFile: string | undefined, exists: (f: string) => boolean = existsSync): string[] {
  return sessionFile && exists(sessionFile) ? ["pi", "--session", sessionFile] : ["pi"];
}

// Pop token from env on first load (hiding it from tools) and stash on globalThis across Pi's per-session reloads.
const g = globalThis as { kajResumeToken?: string };
g.kajResumeToken ??= process.env.OSC7577_TOKEN;
delete process.env.OSC7577_TOKEN;
const token = g.kajResumeToken;

export default function (pi: ExtensionAPI) {
  if (!token || !/^[A-Za-z0-9_-]{22,64}$/.test(token)) return;
  let last = "";
  const report = (ctx: ExtensionContext) => {
    if (ctx.mode !== "tui") return;
    const argv = resumeArgv(ctx.sessionManager.getSessionFile());
    const cwd = ctx.sessionManager.getCwd();
    const key = JSON.stringify([argv, cwd]);
    if (key === last) return;
    const seq = resumeSequence({ pid: process.pid, time: Math.floor(Date.now() / 1000), argv, cwd }, token);
    if (!seq) return;
    try {
      writeFileSync("/dev/tty", seq);
      last = key;
    } catch {}
  };
  pi.on("session_start", async (_event, ctx) => report(ctx));
  pi.on("agent_end", async (_event, ctx) => report(ctx));
}
