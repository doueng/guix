// Rex's Program Resume Protocol (OSC 7577): tell the Rex pane Pi runs in how
// to bring this conversation back after the Rex server or the machine
// restarts, as `pi --session FILE` in the session's directory, and `pi` there
// until the session has a file. desktop/configs/rex/init.lua trusts both;
// desktop/lib/resume.clj is the same encoder for bb launchers (T234).
// https://www.superlogical.com/rex/docs/build/program-resume
import { createHash } from "node:crypto";
import { existsSync, writeFileSync } from "node:fs";
import type { ExtensionAPI, ExtensionContext } from "@earendil-works/pi-coding-agent";

export type Report = { pid: number; time: number; argv?: string[]; cwd?: string; clear?: boolean };

const b64 = (s: string) => Buffer.from(s, "utf8").toString("base64");
const reportable = (s: string) => !/[\u0000-\u001f\u007f-\u009f]/.test(s);

/** The whole OSC 7577 sequence of REPORT signed with TOKEN, or undefined when it cannot be reported. */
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

/** The command that resumes the session in CTX: its file once it has one, else a new Pi. */
export function resumeArgv(sessionFile: string | undefined, exists: (f: string) => boolean = existsSync): string[] {
  return sessionFile && exists(sessionFile) ? ["pi", "--session", sessionFile] : ["pi"];
}

// Taken from the environment at the first load, so Pi's tools never see it: a
// command a tool runs could otherwise register what Rex runs after a restart.
// Kept on globalThis, since Pi loads extensions again for a new session.
const g = globalThis as { rexResumeToken?: string };
g.rexResumeToken ??= process.env.OSC7577_TOKEN;
delete process.env.OSC7577_TOKEN;
const token = g.rexResumeToken;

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
  // Again at each turn's end: a new session's file appears with its first message.
  pi.on("session_start", async (_event, ctx) => report(ctx));
  pi.on("agent_end", async (_event, ctx) => report(ctx));
}
