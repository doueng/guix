// node --test desktop/build/resume/test/pi-extension.test.ts: Pi's OSC 7577 reports
// against the protocol's examples.
import { test } from "node:test";
import assert from "node:assert/strict";
import { resumeArgv, resumeSequence } from "../../../pi/agent/extensions/rex-resume.ts";

const token = "dummy-token-replace-me";
const mac = (s: string | undefined) => s?.match(/:mac=([0-9a-f]{64})\x1b\\$/)?.[1];

test("reports match the protocol's examples", () => {
  assert.equal(mac(resumeSequence({ pid: 74877, time: 1795543200, argv: ["nvim", "-S", "/home/user/.local/state/nvim/sessions/8f2c1d.vim"] }, token)),
    "9dbb99bfb856749a87563839d7ce9062818d78cf25909db93f309e0cd3b1909b");
  assert.equal(mac(resumeSequence({ pid: 74877, time: 1795543200, clear: true }, token)),
    "c30603369f98fef581a4098be889175b0c74f0641e49f8b25f4326cb38f97c93");
  assert.equal(mac(resumeSequence({ pid: 74877, time: 1795543200, argv: ["lazygit"], cwd: "/home/user/src/project" }, token)),
    "35cb909805c380336efd3689a125acc774a9dec8422a1d21492ebec06ca758e1");
});

test("what cannot be reported is not", () => {
  assert.equal(resumeSequence({ pid: 1, time: 1, argv: ["pi", "a\nb"] }, token), undefined);
  assert.equal(resumeSequence({ pid: 1, time: 1, argv: ["pi"], cwd: "relative" }, token), undefined);
  assert.equal(resumeSequence({ pid: 1, time: 1, argv: ["-x"] }, token), undefined);
});

test("a session resumes by its file once it has one", () => {
  assert.deepEqual(resumeArgv("/s/a.jsonl", () => true), ["pi", "--session", "/s/a.jsonl"]);
  assert.deepEqual(resumeArgv("/s/a.jsonl", () => false), ["pi"]);
  assert.deepEqual(resumeArgv(undefined), ["pi"]);
});
