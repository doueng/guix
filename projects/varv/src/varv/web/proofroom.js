// Proofroom Stage 2 — Unified Desktop + iPhone Walking Skeleton
// Blend: Variant A Editorial Proofroom Deck + B quick filter pills + C inline Living Brief (Enter)
// Zero inline scripts/styles (100% strict varv.web CSP compliant).

const FILTERS = ["all", "proof", "choice", "thread", "l3"];
const state = {
  items: [],
  projects: [],
  pulse: [],
  reentry: {},
  frozen: false,
  wasm: null,
  filter: "all",
  theme: window.innerWidth <= 760 ? "ft" : (localStorage.getItem("proofroom-theme") || "obsidian"),
  selectedId: null,
  briefOpen: false,
  diffOpen: false,
  diffCache: new Map(),
  resolvedIds: new Set(),
  undoStack: [],
  reentryFaded: false,
  lensOpenedAt: 0,
  cardFocusedAt: performance.now(),
  metrics: { ttd: [], lastTtc: null, hok: 0, decided: 0 },
  sealTarget: null,
  touchStartX: null,
};

const $ = (s) => document.querySelector(s);
const esc = (s) =>
  String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");

async function apiGet(url) {
  const res = await fetch(url, { headers: { Accept: "application/json" } });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

async function apiPost(url, body) {
  const res = await fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify(body),
  });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

function visibleItems() {
  return state.items.filter((it) => {
    if (state.filter === "proof") return it.kind === "proof";
    if (state.filter === "choice") return it.kind === "choice";
    if (state.filter === "thread") return it.kind === "thread";
    if (state.filter === "l3") return it.tier === "L3";
    return true;
  });
}

function currentItem() {
  const list = visibleItems();
  if (!list.length) return null;
  const found = list.find((i) => i.id === state.selectedId);
  if (found) return found;
  state.selectedId = list[0].id;
  return list[0];
}

function isMobile() {
  return window.innerWidth <= 760;
}

function widthClass(pct) {
  const bucket = Math.min(100, Math.max(10, Math.round(pct / 10) * 10));
  return `w-${bucket}`;
}

function sparkStr(arr) {
  const bars = "▁▂▃▄▅▆▇█";
  return (arr || [2, 4, 5, 3]).map((v) => bars[Math.min(7, Math.max(0, v - 1))]).join("");
}

function colorizeDiff(text) {
  if (!text) return '<span class="muted">(No local diff hunk for this thread.)</span>';
  return text
    .split("\n")
    .map((line) => {
      const safe = esc(line);
      if (line.startsWith("+") && !line.startsWith("+++")) return `<span class="diff-add">${safe}</span>`;
      if (line.startsWith("-") && !line.startsWith("---")) return `<span class="diff-del">${safe}</span>`;
      if (line.startsWith("@@") || line.startsWith("diff --git")) return `<span class="diff-hunk">${safe}</span>`;
      return safe;
    })
    .join("\n");
}

function showToast(msg, allowUndo = false) {
  const el = $("#undo-toast");
  el.innerHTML = allowUndo
    ? `<span>${esc(msg)}</span> <button class="pill-btn" id="toast-undo"><kbd>u</kbd> Undo</button>`
    : `<span>${esc(msg)}</span>`;
  el.classList.remove("hidden");
  const btn = $("#toast-undo");
  if (btn) btn.onclick = () => undoLast();
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 8000);
}

function recordTTD() {
  const dt = Math.max(200, Math.round(performance.now() - state.cardFocusedAt));
  state.metrics.ttd.push(dt);
  state.metrics.decided += 1;
  state.reentryFaded = true;
}

function updateMetrics() {
  const s = state.metrics.ttd;
  $("#m-ttd").textContent = s.length ? `${(s.reduce((a, b) => a + b, 0) / s.length / 1000).toFixed(1)}s` : "—";
  $("#m-ttc").textContent = state.metrics.lastTtc != null ? `${(state.metrics.lastTtc / 1000).toFixed(2)}s` : "—";
  $("#m-hok").textContent = String(state.metrics.hok);
  $("#m-decided").textContent = String(state.metrics.decided);
}

function selectByDelta(delta) {
  const list = visibleItems();
  if (!list.length) return;
  const idx = Math.max(0, list.findIndex((i) => i.id === state.selectedId));
  const next = list[(idx + delta + list.length) % list.length];
  state.selectedId = next.id;
  state.briefOpen = false;
  state.diffOpen = false;
  state.cardFocusedAt = performance.now();
  render();
}

function advanceAfterDecision(doneId) {
  const list = visibleItems();
  const curIdx = list.findIndex((i) => i.id === doneId);
  const next = list.find((it, idx) => idx > curIdx && !state.resolvedIds.has(it.id)) ||
               list.find((it) => !state.resolvedIds.has(it.id));
  if (next) state.selectedId = next.id;
  state.briefOpen = false;
  state.diffOpen = false;
  state.cardFocusedAt = performance.now();
}

/* ========== LIVE ACTIONS ========== */
async function loadState(silent = false) {
  try {
    const data = await apiGet("/api/proofroom/state?limit=32");
    state.items = data.items || [];
    state.projects = data.projects || [];
    state.pulse = data.pulse || [];
    state.reentry = data.reentry || {};
    state.frozen = Boolean(data.frozen);
    syncLensProjects();
    $("#live-dot").textContent = state.frozen ? "FROZEN" : "live";
    $("#live-dot").className = state.frozen ? "live-pill err" : "live-pill on";
    $("#btn-freeze").textContent = state.frozen ? "Unfreeze" : "Freeze";
    render();
  } catch (e) {
    $("#live-dot").textContent = "offline";
    $("#live-dot").className = "live-pill err";
    if (!silent) showToast(`Sync error: ${e.message}`);
  }
}

async function pollBiogate() {
  try {
    const d = await apiGet("/api/biogate/pending");
    const banner = $("#biogate-banner");
    if (d.pending && d.pending.id) {
      banner.innerHTML = `<span>🔒 Biogate pending: ${esc(d.pending.action || d.pending.summary || d.pending.id)}</span>` +
        (d.pending["approve-url"] ? `<a class="biogate-link" href="${esc(d.pending["approve-url"])}" target="_blank" rel="noopener">Approve with Face ID / Touch ID</a>` : "");
      banner.classList.remove("hidden");
    } else {
      banner.classList.add("hidden");
    }
  } catch { /* offline ok */ }
}

async function loadDiff(item) {
  if (!item) return;
  if (!state.diffCache.has(item.id)) {
    state.diffCache.set(item.id, { loading: true });
    render();
    try {
      const data = await apiGet(`/api/proofroom/diff?id=${encodeURIComponent(item.id)}`);
      state.diffCache.set(item.id, data);
    } catch (e) {
      state.diffCache.set(item.id, { diff: "", raw_trace: `Failed to load diff: ${e.message}` });
    }
  }
  render();
}

function tierCode(t) {
  const s = String(t || "L2").toLowerCase();
  return s === "l0" ? 0 : s === "l1" ? 1 : s === "l2" ? 2 : s === "l3" ? 3 : 4;
}

async function loadSafetyWasm() {
  try {
    const res = await fetch("/proofroom_safety.wasm");
    const bytes = await res.arrayBuffer();
    const { instance } = await WebAssembly.instantiate(bytes, {});
    state.wasm = instance.exports;
    const el = $("#m-wasm");
    if (el) { el.textContent = "Malm WASM ✓"; el.className = "chk ok mono"; }
  } catch {
    const el = $("#m-wasm");
    if (el) el.textContent = "Malm fallback";
  }
}

async function toggleFreeze() {
  try {
    const res = await apiPost("/api/proofroom/freeze", { frozen: !state.frozen });
    state.frozen = Boolean(res.frozen);
    showToast(state.frozen ? "Z3 Freeze active — mutations blocked" : "Unfrozen — normal operation resumed");
    loadState(true);
  } catch (e) {
    showToast(`Freeze failed: ${e.message}`);
  }
}

async function doLand(item) {
  if (!item || state.resolvedIds.has(item.id)) return;
  const tc = tierCode(item.tier);
  if (state.wasm) {
    const verdict = state.wasm.may_land(tc, 0, Boolean(item._sealed), true, state.frozen);
    if (verdict === 2) { showToast("Blocked by Malm WASM: Proofroom is FROZEN"); return; }
    if (verdict === 3) { showToast("Blocked by Malm WASM: Inferred work capped at L2"); return; }
    if (verdict === 1) { openSeal(item); return; }
  } else if (state.frozen) {
    showToast("Blocked: Proofroom is FROZEN"); return;
  } else if (item.tier === "L3" && !item._sealed) {
    openSeal(item); return;
  }
  try {
    state.resolvedIds.add(item.id);
    recordTTD();
    advanceAfterDecision(item.id);
    render();
    const payload = { thread: item.id, tier: item.tier, sealed: Boolean(item._sealed), id: `pr-land-${Date.now()}` };
    if (item.choice?.revision) {
      payload.ask = item.choice.ask_id;
      payload.revision = item.choice.revision;
      payload.evidence_sha = item.choice.evidence_sha;
    }
    await apiPost("/api/proofroom/land", payload);
    state.undoStack.push({ type: "land", id: item.id, label: `${item.project} · ${item.slug}` });
    showToast(`Landed ${item.project} · ${item.slug} (${item.jj})`, true);
    loadState(true);
  } catch (e) {
    state.resolvedIds.delete(item.id);
    showToast(`Land failed: ${e.message}`);
    render();
  }
}

async function doLandHealedBatch() {
  const targets = state.items.filter((i) => i.healed && !state.resolvedIds.has(i.id) && i.tier !== "L3");
  if (!targets.length) return;
  for (const it of targets) {
    await doLand(it);
  }
  showToast(`Batch-landed ${targets.length} healed Proof(s)`, true);
}

async function doChoose(item, optId) {
  if (!item || !item.choice) return;
  const opt = item.choice.options.find((o) => o.id === optId) || item.choice.options[0];
  try {
    state.resolvedIds.add(item.id);
    recordTTD();
    advanceAfterDecision(item.id);
    render();
    await apiPost("/api/proofroom/choose", {
      thread: item.id,
      ask: item.choice.ask_id,
      "asks-version": item.choice.asks_version,
      option: opt.id,
      id: `pr-choose-${Date.now()}`,
    });
    showToast(`Chose "${opt.label}" on ${item.project} · ${item.slug}`);
    loadState(true);
  } catch (e) {
    state.resolvedIds.delete(item.id);
    showToast(`Choice failed: ${e.message}`);
    render();
  }
}

async function doSteer(item, text) {
  if (!item || !text.trim()) return;
  try {
    await apiPost("/api/proofroom/choose", { thread: item.id, steer: text.trim(), id: `pr-steer-${Date.now()}` });
    showToast(`Steered ${item.project} · ${item.slug}`);
    loadState(true);
  } catch (e) {
    showToast(`Steer failed: ${e.message}`);
  }
}

async function doBriefPatch(item, payload) {
  if (!item) return;
  try {
    await apiPost("/api/proofroom/brief", { thread: item.id, ...payload });
    showToast(`Patched Living Brief on ${item.project} · ${item.slug}`);
    loadState(true);
  } catch (e) {
    showToast(`Brief patch failed: ${e.message}`);
  }
}

async function undoLast() {
  const last = state.undoStack.pop();
  if (!last) return;
  try {
    await apiPost("/api/proofroom/unland", { thread: last.id });
    state.resolvedIds.delete(last.id);
    state.selectedId = last.id;
    showToast(`Undid ${last.label}`);
    loadState(true);
  } catch (e) {
    showToast(`Undo failed: ${e.message}`);
  }
}

async function doOpenBay(item) {
  if (!item) return;
  try {
    const res = await apiPost("/api/proofroom/bay", { thread: item.id });
    if (res.opened) {
      showToast(`Mechanic's Bay opened in Kaj tab "${res.title}" (${res.cwd})`);
    } else if (isMobile() && res.mobile_kaj) {
      location.href = res.mobile_kaj;
    } else {
      showToast(`Bay workspace: ${res.cwd} (${res.reason || "Kaj socket unavailable"})`);
    }
  } catch (e) {
    showToast(`Bay failed: ${e.message}`);
  }
}

/* ========== GLASS LENS ========== */
function syncLensProjects() {
  const sel = $("#lens-project");
  const cur = sel.value;
  sel.innerHTML = `<option value="">[auto project]</option>` +
    state.projects.map((p) => `<option value="${esc(p)}">${esc(p)}</option>`).join("");
  if (cur) sel.value = cur;
}

function openLens() {
  if (state.wasm && state.wasm.may_capture(0, state.frozen) !== 0) {
    showToast("Blocked by Malm WASM: Proofroom is FROZEN");
    return;
  }
  state.lensOpenedAt = performance.now();
  $("#lens-status").textContent = "";
  $("#lens-overlay").classList.remove("hidden");
  $("#lens-input").focus();
}

async function submitLens() {
  const text = $("#lens-input").value.trim();
  if (!text) return;
  const project = $("#lens-project").value;
  const workflow = $("#lens-workflow").value;
  $("#lens-status").textContent = "dispatching…";
  try {
    const res = await apiPost("/api/proofroom/capture", { text, project, workflow });
    const ttc = Math.round(performance.now() - state.lensOpenedAt);
    state.metrics.lastTtc = ttc;
    $("#lens-input").value = "";
    $("#lens-status").textContent = "";
    if (!document.body.classList.contains("lens-only")) {
      $("#lens-overlay").classList.add("hidden");
    }
    showToast(`→ ${res.project || "guix"} · ${res.slug || "thread"} (${(ttc / 1000).toFixed(2)}s)`);
    loadState(true);
  } catch (e) {
    $("#lens-status").textContent = e.message;
  }
}

/* ========== TOUCH ID / FACE ID WAX SEAL ========== */
function openSeal(item) {
  state.sealTarget = item;
  $("#seal-title").textContent = `${item.project} · ${item.slug}`;
  $("#seal-hashes").textContent = [
    `commit:     ${item.jj}`,
    `tier:       ${item.tier} (Guix Home / System capability)`,
    `evidence:   ${item.choice?.evidence_sha || "verified on HEAD"}`,
  ].join("\n");
  $("#seal-ring").classList.remove("sealed");
  $("#seal-label").textContent = isMobile() ? "Tap to Confirm Face ID Seal" : "Confirm Seal (Space / Enter)";
  $("#seal-overlay").classList.remove("hidden");
}

function confirmSeal() {
  const item = state.sealTarget;
  if (!item) return;
  $("#seal-ring").classList.add("sealed");
  $("#seal-label").textContent = "SEALED · Dispatching";
  setTimeout(() => {
    $("#seal-overlay").classList.add("hidden");
    item._sealed = true;
    state.sealTarget = null;
    doLand(item);
  }, 200);
}

/* ========== RENDERING ========== */
function renderHeaderBars() {
  $("#pulse-strip").innerHTML =
    `<span class="muted">PULSE:</span>` +
    state.pulse
      .map((p) => {
        const cls = p.glyph === "◆" ? "ripe" : p.glyph === "△" ? "choice" : "run";
        return `<span class="pulse-cell"><span>${esc(p.project)}</span><span class="muted">${sparkStr(p.spark)}</span><span class="p-glyph ${cls}">${p.glyph}</span></span>`;
      })
      .join("");

  const r = state.reentry || {};
  const healedLeft = state.items.filter((i) => i.healed && !state.resolvedIds.has(i.id) && i.tier !== "L3").length;
  const bar = $("#reentry-bar");
  bar.classList.toggle("faded", state.reentryFaded);
  bar.innerHTML = `
    <div>
      <strong>Deck</strong> ·
      <span class="g-badge proof">◆ ${r.ripe || 0} ripe</span>
      <span class="g-badge choice">△ ${r.choices || 0} choices</span>
      <span class="g-badge thread">◐ ${r.working || 0} working</span>
    </div>
    <div>
      ${healedLeft > 0 ? `<button class="healed-btn" id="btn-land-healed">✓ ${healedLeft} healed · Shift+L Land all</button>` : `<span class="muted mono">Passive pull · 0 chat spam</span>`}
    </div>
  `;
  const hb = $("#btn-land-healed");
  if (hb) hb.onclick = () => doLandHealedBatch();
}

function renderCard(item) {
  if (!item) {
    return `<article class="proof-card"><h1 class="card-claim">Deck clear. Zero items waiting.</h1><p class="muted">Press <kbd>⌘I</kbd> or <kbd>/</kbd> to flick a new Thread.</p></article>`;
  }
  const isChoice = item.kind === "choice" && item.choice;
  const done = state.resolvedIds.has(item.id);
  const checksHtml = (item.checks || [])
    .map((c) => `<span class="chk ${c.ok ? "ok" : "fail"}">${c.ok ? "✓" : "✕"} ${esc(c.name)}</span>`)
    .join("");

  const maxCh = Math.max(1, ...(item.blast || []).map((b) => b.changes || 1));
  const blastHtml = (item.blast || []).length
    ? `<div class="blast-list">${item.blast
        .map((b) => {
          const pct = Math.round(((b.changes || 1) / maxCh) * 100);
          return `<div class="blast-row">
            <span class="blast-file">${esc(b.file)}</span>
            <span class="muted">+${b.adds}/-${b.dels}</span>
            <div class="blast-bar"><div class="blast-fill ${widthClass(pct)}"></div></div>
          </div>`;
        })
        .join("")}</div>`
    : "";

  const assumptionsHtml = (item.assumptions || []).length
    ? `<div class="assumptions-row"><span class="muted mono">ASSUMED:</span>${item.assumptions
        .map((a, i) => `<button class="assumption-chip" data-flip="${i}">${esc(a)} ↻</button>`)
        .join("")}</div>`
    : "";

  const choiceHtml = isChoice
    ? `
      <div class="choice-meta">
        Choice Contract · ${item.choice.original_words}w → ≤15w ·
        <span class="mono">${esc(item.choice.reversibility)}${item.choice.ttl_s ? ` · ttl ${item.choice.ttl_s}s` : ""}</span>
      </div>
      ${item.choice.details ? `<div class="choice-details">${esc(item.choice.details.slice(0, 480))}</div>` : ""}
      <div class="choice-options">
        ${item.choice.options
          .map(
            (o, i) => `<button class="choice-opt ${o.recommended ? "rec" : ""}" data-opt="${esc(o.id)}">
              <span><kbd>${i + 1}</kbd> ${o.recommended ? "★ " : ""}${esc(o.label)}</span>
              <span class="mono muted">${o.recommended ? "rec" : ""}</span>
            </button>`
          )
          .join("")}
      </div>
      <div class="quick-steer-row">
        <span class="muted">Silent steer:</span>
        <button class="steer-chip" data-steer="Keep scope minimal; land the smallest clean fix.">Smaller scope</button>
        <button class="steer-chip" data-steer="Hold for desk review; do not land yet.">Defer to desk</button>
      </div>
    `
    : "";

  const briefHtml = state.briefOpen
    ? `
      <section class="brief-panel">
        <label class="brief-label" for="brief-intent-box">LIVING BRIEF · EDIT INTENT OR STEER WARM SESSION</label>
        <textarea id="brief-intent-box" class="brief-textarea">${esc(item.brief?.intent || item.title)}</textarea>
        <div class="brief-actions">
          <button class="btn-secondary" id="btn-save-brief">Patch Intent</button>
          <input id="brief-steer-box" class="brief-steer-input" type="text" placeholder="Steer thread directly (Enter)..." />
        </div>
      </section>
    `
    : "";

  const diffEntry = state.diffCache.get(item.id);
  const diffHtml = state.diffOpen
    ? diffEntry?.loading
      ? `<pre class="code-view">Loading jj diff &amp; trace…</pre>`
      : `<pre class="code-view">${colorizeDiff(diffEntry?.diff)}\n\n<span class="diff-hunk">--- RAW TRACE ---</span>\n${esc(diffEntry?.raw_trace || item.final)}</pre>`
    : "";

  const kindTag = isChoice ? "choice" : item.kind === "thread" ? "thread" : "proved";
  const kindLabel = isChoice ? "△ CHOICE" : item.kind === "thread" ? "◐ WORKING" : "◆ PROOF";

  return `
    <article class="proof-card">
      <div class="card-eyebrow">
        <div class="eyebrow-left">
          <span class="tag ${kindTag}">${kindLabel}</span>
          <span class="mono">${esc(item.project)} · ${esc(item.slug)}</span>
          <span class="tag tier ${item.tier === "L3" ? "l3" : ""}">${esc(item.tier)}${item.tier === "L3" ? " 🔒" : ""}</span>
          ${item.healed ? `<span class="tag proved">HEALED</span>` : ""}
          ${done ? `<span class="tag proved">HANDLED</span>` : ""}
        </div>
        <span class="mono">${esc(item.jj)} · +${item.adds}/-${item.dels}</span>
      </div>

      <h1 class="card-claim">${esc(isChoice ? item.choice.question : item.claim)}</h1>

      ${choiceHtml}
      ${briefHtml}
      <div class="checks-ribbon">${checksHtml}</div>
      ${blastHtml}
      ${assumptionsHtml}
      <div class="risk-line ${item.tier === "L3" ? "l3" : ""}"><strong>Risk:</strong> ${esc(item.risk)}</div>

      <div class="action-bar">
        <div class="action-group">
          ${
            isChoice
              ? `<button class="btn-primary" id="btn-accept-rec"><kbd>.</kbd> Accept ★ Recommended</button>`
              : `<button class="btn-primary ${item.tier === "L3" ? "l3" : ""}" id="btn-land"><kbd>L</kbd> ${item.tier === "L3" ? "Seal & Land" : "Land Proof"}</button>`
          }
          <button class="btn-secondary ${state.briefOpen ? "active" : ""}" id="btn-brief"><kbd>Enter</kbd> Living Brief</button>
          <button class="btn-secondary" id="btn-bay"><kbd>b</kbd> Mechanic's Bay</button>
          <button class="btn-secondary ${state.diffOpen ? "active" : ""}" id="btn-diff"><kbd>x</kbd> Diff &amp; Trace</button>
        </div>
        <span class="mono muted">${esc(item.model)}</span>
      </div>
      ${diffHtml}
    </article>
  `;
}

function wireCardEvents(item) {
  if (!item) return;
  const lb = $("#btn-land");
  if (lb) lb.onclick = () => doLand(item);
  const rb = $("#btn-accept-rec");
  if (rb) rb.onclick = () => doChoose(item, item.choice.recommended);
  const bb = $("#btn-brief");
  if (bb) bb.onclick = () => { state.briefOpen = !state.briefOpen; render(); };
  const bay = $("#btn-bay");
  if (bay) bay.onclick = () => doOpenBay(item);
  const db = $("#btn-diff");
  if (db) db.onclick = () => {
    state.diffOpen = !state.diffOpen;
    if (state.diffOpen) loadDiff(item);
    else render();
  };

  document.querySelectorAll("[data-opt]").forEach((el) => {
    el.onclick = () => doChoose(item, el.dataset.opt);
  });
  document.querySelectorAll("[data-flip]").forEach((el) => {
    el.onclick = () => {
      const a = item.assumptions[Number(el.dataset.flip)];
      if (a) doBriefPatch(item, { assumption: a });
    };
  });
  document.querySelectorAll("[data-steer]").forEach((el) => {
    el.onclick = () => doSteer(item, el.dataset.steer);
  });

  const sb = $("#btn-save-brief");
  if (sb) {
    sb.onclick = () => {
      const val = $("#brief-intent-box").value.trim();
      if (val) doBriefPatch(item, { intent: val });
    };
  }
  const st = $("#brief-steer-box");
  if (st) {
    st.onkeydown = (e) => {
      if (e.key === "Enter" && st.value.trim()) {
        e.preventDefault();
        doSteer(item, st.value);
        st.value = "";
      }
    };
  }
}

function renderMobilePocket() {
  const open = visibleItems().filter((i) => !state.resolvedIds.has(i.id));
  const item = open[0] || currentItem();
  const isChoice = item?.kind === "choice" && item.choice;
  $("#app").innerHTML = `
    <div class="pocket-wrap" id="pocket-card">
      <div class="pocket-head">
        <strong>PROOFROOM</strong>
        <span class="mono">${open.length ? `1 of ${open.length} · ~${open.length * 12}s` : "ALL CLEAR ✓"}</span>
      </div>
      ${
        item && !state.resolvedIds.has(item.id)
          ? `
        <div class="pocket-body">
          <div class="mono muted">${esc(item.project)} · ${esc(item.slug)} · ${esc(item.tier)}</div>
          <h1 class="pocket-question">${esc(isChoice ? item.choice.question : item.claim)}</h1>
          <div class="checks-ribbon">
            ${(item.checks || []).slice(0, 4).map((c) => `<span class="chk ${c.ok ? "ok" : "fail"}">${c.ok ? "✓" : "✕"} ${esc(c.name)}</span>`).join("")}
            <span class="mono muted">+${item.adds}/-${item.dels}</span>
          </div>
          <div class="risk-line ${item.tier === "L3" ? "l3" : ""}">${esc(item.risk)}</div>
        </div>
        <div class="pocket-thumb-zone">
          ${
            isChoice
              ? item.choice.options
                  .slice(0, 3)
                  .map((o) => `<button class="choice-opt ${o.recommended ? "rec" : ""}" data-opt="${esc(o.id)}"><span>${o.recommended ? "★ " : ""}${esc(o.label)}</span></button>`)
                  .join("")
              : `<button class="btn-primary pocket-land-btn ${item.tier === "L3" ? "l3" : ""}" id="btn-land">${item.tier === "L3" ? "Face ID Seal & Land" : "★ Land Proof"}</button>`
          }
          <div class="quick-steer-row">
            <button class="steer-chip" data-steer="Keep scope minimal.">Smaller scope</button>
            <button class="steer-chip" id="btn-bay">Bay</button>
            <button class="steer-chip" id="btn-pocket-flick">+ Flick</button>
          </div>
          <div class="pocket-swipe-bar"><span>← Defer</span><span>Accept ★ →</span></div>
        </div>
      `
          : `<div class="pocket-body"><h1 class="pocket-question">Nothing waits on you.</h1><button class="btn-secondary" id="btn-pocket-flick">+ Silent Flick</button></div>`
      }
    </div>
  `;
  wireCardEvents(item);
  const pf = $("#btn-pocket-flick");
  if (pf) pf.onclick = () => openLens();
  const card = $("#pocket-card");
  if (card && item) {
    card.ontouchstart = (e) => { state.touchStartX = e.touches[0].clientX; };
    card.ontouchend = (e) => {
      if (state.touchStartX == null) return;
      const dx = e.changedTouches[0].clientX - state.touchStartX;
      state.touchStartX = null;
      if (dx > 85) {
        if (isChoice) doChoose(item, item.choice.recommended);
        else doLand(item);
      } else if (dx < -85) {
        selectByDelta(1);
      }
    };
  }
}

function renderDesktopDeck() {
  const list = visibleItems();
  const item = currentItem();
  const rows = list
    .map((it) => {
      const sel = item && it.id === item.id ? "selected" : "";
      const done = state.resolvedIds.has(it.id) ? "done" : "";
      const g = it.kind === "choice" ? "△" : it.kind === "thread" ? "◐" : "◆";
      return `
        <div class="deck-row ${sel} ${done}" data-id="${esc(it.id)}">
          <div class="deck-row-top">
            <span class="deck-slug"><span class="g-badge ${it.kind}">${g}</span>${esc(it.project)} · ${esc(it.slug)}</span>
            <span class="mono muted">${it.tier === "L3" ? "🔒 " : ""}${esc(it.jj.slice(0, 4))}</span>
          </div>
          <div class="deck-meta mono">
            <span>${done ? "✓ handled" : it.kind}</span>
            <span>+${it.adds}/-${it.dels}</span>
          </div>
        </div>
      `;
    })
    .join("");

  $("#app").innerHTML = `
    <div class="deck-layout">
      <aside class="deck-rail">
        <div class="rail-section">DECK (${list.filter((i) => !state.resolvedIds.has(i.id)).length} OPEN)</div>
        ${rows || `<div class="muted rail-empty">No items match filter.</div>`}
      </aside>
      <section class="deck-stage">${renderCard(item)}</section>
    </div>
  `;
  document.querySelectorAll(".deck-row").forEach((el) => {
    el.onclick = () => {
      state.selectedId = el.dataset.id;
      state.briefOpen = false;
      state.diffOpen = false;
      state.cardFocusedAt = performance.now();
      render();
    };
  });
  wireCardEvents(item);
}

function render() {
  document.documentElement.dataset.theme = state.theme;
  $("#btn-theme").textContent = state.theme === "obsidian" ? "FT Paper" : "Obsidian";
  document.querySelectorAll(".fpill").forEach((b) => b.classList.toggle("active", b.dataset.filter === state.filter));
  renderHeaderBars();
  if (isMobile()) renderMobilePocket();
  else renderDesktopDeck();
  updateMetrics();
}

/* ========== LIVE SSE & EVENTS ========== */
function connectSSE() {
  try {
    const es = new EventSource("/api/super/stream");
    es.onopen = () => { $("#live-dot").textContent = "live"; $("#live-dot").className = "live-pill on"; };
    es.onmessage = () => { loadState(true); pollBiogate(); };
    es.onerror = () => { $("#live-dot").textContent = "reconnecting"; $("#live-dot").className = "live-pill"; };
  } catch { /* fallback polling */ }
}

document.addEventListener("pointerdown", (e) => {
  if (!isMobile() && e.pointerType === "mouse") {
    state.metrics.hok += 1;
    $("#m-hok").textContent = String(state.metrics.hok);
  }
});

document.addEventListener("keydown", (e) => {
  const inInput = ["INPUT", "TEXTAREA", "SELECT"].includes(document.activeElement?.tagName);

  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "i") {
    e.preventDefault();
    openLens();
    return;
  }

  if (e.key === "Escape") {
    if (!$("#lens-overlay").classList.contains("hidden") && !document.body.classList.contains("lens-only")) {
      $("#lens-overlay").classList.add("hidden"); return;
    }
    if (!$("#seal-overlay").classList.contains("hidden")) { $("#seal-overlay").classList.add("hidden"); state.sealTarget = null; return; }
    if (!$("#ops-overlay").classList.contains("hidden")) { $("#ops-overlay").classList.add("hidden"); return; }
    if (!$("#help-overlay").classList.contains("hidden")) { $("#help-overlay").classList.add("hidden"); return; }
  }

  if (!$("#seal-overlay").classList.contains("hidden")) {
    if (e.key === " " || e.key === "Enter") { e.preventDefault(); confirmSeal(); }
    return;
  }

  if (!$("#lens-overlay").classList.contains("hidden")) {
    if (e.key === "Enter" && document.activeElement === $("#lens-input")) { e.preventDefault(); submitLens(); }
    return;
  }

  if (inInput) return;

  const item = currentItem();
  if (e.key === "j" || e.key === "ArrowDown") { e.preventDefault(); selectByDelta(1); }
  else if (e.key === "k" || e.key === "ArrowUp") { e.preventDefault(); selectByDelta(-1); }
  else if (e.key === "Enter" && item) { e.preventDefault(); state.briefOpen = !state.briefOpen; render(); }
  else if (e.key === "L" && e.shiftKey) { e.preventDefault(); doLandHealedBatch(); }
  else if (e.key === "l" || e.key === "L") {
    e.preventDefault();
    if (item?.kind === "choice" && item.choice) doChoose(item, item.choice.recommended);
    else if (item) doLand(item);
  }
  else if (e.key === "u") { e.preventDefault(); undoLast(); }
  else if (e.key === ".") {
    e.preventDefault();
    if (item?.choice) doChoose(item, item.choice.recommended);
    else if (item) doLand(item);
  }
  else if (["1", "2", "3", "4"].includes(e.key) && item?.choice) {
    const opt = item.choice.options[Number(e.key) - 1];
    if (opt) { e.preventDefault(); doChoose(item, opt.id); }
  }
  else if (e.key === "b") { e.preventDefault(); doOpenBay(item); }
  else if (e.key === "x") {
    e.preventDefault();
    state.diffOpen = !state.diffOpen;
    if (state.diffOpen) loadDiff(item); else render();
  }
  else if (e.key === "f") {
    e.preventDefault();
    state.filter = FILTERS[(FILTERS.indexOf(state.filter) + 1) % FILTERS.length];
    render();
  }
  else if (e.key === "/") { e.preventDefault(); openLens(); }
  else if (e.key === "p") { e.preventDefault(); $("#pulse-strip").classList.toggle("hidden"); }
  else if (e.key === "t") {
    e.preventDefault();
    state.theme = state.theme === "obsidian" ? "ft" : "obsidian";
    localStorage.setItem("proofroom-theme", state.theme);
    render();
  }
  else if (e.key === "F" && e.shiftKey) { e.preventDefault(); toggleFreeze(); }
  else if (e.key === "O") { e.preventDefault(); $("#ops-overlay").classList.toggle("hidden"); }
  else if (e.key === "r") { e.preventDefault(); loadSafetyWasm();
loadState(); }
  else if (e.key === "?") { e.preventDefault(); $("#help-overlay").classList.toggle("hidden"); }
});

document.querySelectorAll(".fpill").forEach((b) => {
  b.onclick = () => { state.filter = b.dataset.filter; render(); };
});
$("#btn-lens").onclick = () => openLens();
$("#btn-freeze").onclick = () => toggleFreeze();
$("#btn-pulse").onclick = () => $("#pulse-strip").classList.toggle("hidden");
$("#btn-ops").onclick = () => $("#ops-overlay").classList.remove("hidden");
$("#btn-theme").onclick = () => {
  state.theme = state.theme === "obsidian" ? "ft" : "obsidian";
  localStorage.setItem("proofroom-theme", state.theme);
  render();
};
$("#btn-refresh").onclick = () => loadSafetyWasm();
loadState();
$("#seal-ring").onclick = () => confirmSeal();
$("#ops-close").onclick = () => $("#ops-overlay").classList.add("hidden");
$("#help-close").onclick = () => $("#help-overlay").classList.add("hidden");

if (new URLSearchParams(location.search).get("mode") === "lens") {
  document.body.classList.add("lens-only");
  openLens();
}

loadSafetyWasm();
loadState();
pollBiogate();
connectSSE();
setInterval(pollBiogate, 15000);
