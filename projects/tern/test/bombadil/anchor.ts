import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const ESC = "\x1b";
const END = "END-OF-VIEW";
const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]$^\\*+?(){}|]/g, (c) => "\\" + c) } });

const isStatus = (seg: string) => /anchor\.txt/.test(seg) && !/^\s{2}/.test(seg);

type Screen = { lines: string[]; mode: string | null; endShown: boolean; gaps: string[] };

const screen = extract((s): Screen => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const m = lines.map((l) => l.split("│").map((p) => p.match(/^ ?([A-Z-]+) /)?.[1]).find((x) => x)).find((x) => x) ?? null;
  const gaps: string[] = [];
  let endShown = false;
  for (let y = 0; y < n - 1; y++) {
    const x = lines[y].indexOf(END);
    if (x < 0) continue;
    endShown = true;
    const a = lines[y].lastIndexOf("│", x) + 1;
    const z0 = lines[y].indexOf("│", x);
    const z = z0 < 0 ? lines[y].length : z0;
    const seg = (r: number) => (lines[r] ?? "").slice(a, z);
    let top = y;
    while (top > 0 && !isStatus(seg(top - 1)) && !/^─+$/.test(seg(top - 1).trim())) top--;
    let blank = 0;
    let r = y + 1;
    while (r < n - 1 && !isStatus(seg(r))) {
      const t = seg(r).trim();
      if (t === "" || t === "~") blank++;
      r++;
    }
    if (blank > 0 && !seg(top).includes("BEGIN")) gaps.push(`row ${y} col ${a}: ${blank} blank rows under the end, first row "${seg(top).trim().slice(0, 30)}"`);
  }
  return { lines, mode: m, endShown, gaps };
});
const sc = () => screen.current;

export const endStaysAtBottom = always(now(() => sc().gaps.length > 0).implies(eventually(() => sc().gaps.length === 0).within(1, "seconds")));

export const noCrash = always(() => !sc().lines.some((l) => /panic|reached unreachable|Exception|integer overflow/.test(l)));

const NORMAL = () => sc().mode === "NORMAL";

export const resize = weighted([
  [4, actions(() => [{ Resize: { columns: [30, 140], rows: [8, 40] } }])],
]).when(NORMAL);

export const inNormal = weighted([
  [4, actions(() => [key("G")])],
  [2, actions(() => [key("k"), key("j"), key("5k"), key("gk"), key("gj"), key("gg")])],
  [2, actions(() => [key("Gkdd"), key("u")])],
  [3, actions(() => [key(":vsplit\r"), key(":split\r"), key(":close\r"), key(" e")])],
  [1, actions(() => [key(" tw")])],
]).when(NORMAL);

export const elsewhere = actions(() => [key(ESC), key(ESC + ":close\r")]).when(() => !NORMAL());
