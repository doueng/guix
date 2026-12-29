// Proofroom Pocket — Ultra-narrow FT Warm Broadsheet iPhone companion for varv.web `/`
// Scope: Choices, Quick Approvals/Lands, Face ID seals (:8446), 1-line silent capture, /ops drawer.
// Heavy code/diff inspection lives in the native Zig + segel sgtg2 Proofroom Studio on desktop.

const state = {
  items: [],
  reentry: {},
  frozen: false,
  wasm: null,
  filter: "all",
  theme: localStorage.getItem("proofroom-theme") || "ft",
  resolvedIds: new Set(),
  lastUndone: null,
  sealTarget: null,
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
  } catch {
    state.wasm = null;
  }
}

function applyTheme() {
  document.documentElement.dataset.theme = state.theme;
  localStorage.setItem("proofroom-theme", state.theme);
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute("content", state.theme === "ft" ? "#fff1e5" : "#11111b");
  $("#btn-theme").textContent = state.theme === "ft" ? "Dark" : "FT Paper";
}

function showToast(msg, undoId = null) {
  const el = $("#undo-toast");
  el.innerHTML = undoId
    ? `<span>${esc(msg)}</span><button id="toast-undo">Undo</button>`
    : `<span>${esc(msg)}</span>`;
  el.classList.remove("hidden");
  const btn = $("#toast-undo");
  if (btn && undoId) btn.onclick = () => undoLand(undoId);
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 6500);
}

function visibleItems() {
  return state.items.filter((it) => {
    if (state.resolvedIds.has(it.id)) return false;
    if (state.filter === "choice") return it.kind === "choice";
    if (state.filter === "proof") return it.kind === "proof";
    if (state.filter === "l3") return it.tier === "L3" || it.tier === "L4";
    return it.kind === "choice" || it.kind === "proof";
  });
}

async function loadState(silent = false) {
  try {
    const data = await apiGet("/api/proofroom/state?limit=24");
    state.items = data.items || [];
    state.reentry = data.reentry || {};
    state.frozen = Boolean(data.frozen);
    $("#live-dot").textContent = state.frozen ? "FROZEN" : "live";
    $("#live-dot").className = state.frozen ? "live-pill err" : "live-pill on";
    $("#btn-freeze").textContent = state.frozen ? "Unfreeze" : "Freeze";
    render();
  } catch (e) {
    $("#live-dot").textContent = "offline";
    $("#live-dot").className = "live-pill err";
    if (!silent) showToast(`Sync failed: ${e.message}`);
  }
}

async function pollBiogate() {
  try {
    const d = await apiGet("/api/biogate/pending");
    const banner = $("#biogate-banner");
    if (d.pending && d.pending.id) {
      const url = d.pending["approve-url"];
      banner.innerHTML =
        `<span>🔒 Face ID required: ${esc(d.pending.action || d.pending.summary || d.pending.id)}</span>` +
        (url ? `<a class="biogate-link" href="${esc(url)}" target="_blank" rel="noopener">Approve</a>` : "");
      banner.classList.remove("hidden");
    } else {
      banner.classList.add("hidden");
    }
  } catch { /* ignore when offline */ }
}

async function pickOption(item, optId, label) {
  if (!item || !item.choice) return;
  try {
    state.resolvedIds.add(item.id);
    render();
    await apiPost("/api/proofroom/choose", {
      thread: item.id,
      ask: item.choice.ask_id,
      "asks-version": item.choice.asks_version,
      option: optId,
      id: `pr-mob-${Date.now()}`,
    });
    showToast(`Picked: ${label}`);
    setTimeout(() => loadState(true), 400);
  } catch (e) {
    state.resolvedIds.delete(item.id);
    render();
    showToast(`Choice failed: ${e.message}`);
  }
}

function openSeal(item) {
  state.sealTarget = item;
  $("#seal-title").textContent = item.claim || item.title;
  $("#seal-risk").textContent = item.risk || "L3 change requires explicit owner seal.";
  $("#seal-hashes").textContent = `thread: ${item.id}\njj: ${item.jj}\ntier: ${item.tier}`;
  $("#seal-overlay").classList.remove("hidden");
}

function closeSeal() {
  state.sealTarget = null;
  $("#seal-overlay").classList.add("hidden");
}

async function landItem(item, sealed = false) {
  if (!item) return;
  const tc = tierCode(item.tier);
  if (state.wasm) {
    const v = state.wasm.may_land(tc, 0, sealed, true, state.frozen);
    if (v === 2) { showToast("Blocked: Proofroom is FROZEN"); return; }
    if (v === 3) { showToast("Blocked: Inferred work capped at L2"); return; }
    if (v === 1) { openSeal(item); return; }
  } else if (state.frozen) {
    showToast("Blocked: Proofroom is FROZEN");
    return;
  } else if ((item.tier === "L3" || item.tier === "L4") && !sealed) {
    openSeal(item);
    return;
  }

  try {
    state.resolvedIds.add(item.id);
    render();
    const payload = { thread: item.id, tier: item.tier, sealed, id: `pr-land-${Date.now()}` };
    if (item.choice && item.choice.ask_id) {
      payload.ask = item.choice.ask_id;
      if (item.choice.revision) payload.revision = item.choice.revision;
      if (item.choice.evidence_sha) payload["evidence-sha"] = item.choice.evidence_sha;
    } else if (item.rev) {
      payload.revision = item.rev;
    }
    await apiPost("/api/proofroom/land", payload);
    showToast(`Landed ${item.slug}`, item.id);
    setTimeout(() => loadState(true), 400);
  } catch (e) {
    state.resolvedIds.delete(item.id);
    render();
    showToast(`Land failed: ${e.message}`);
  }
}

async function undoLand(id) {
  try {
    await apiPost("/api/proofroom/unland", { thread: id });
    state.resolvedIds.delete(id);
    showToast("Restored to deck");
    loadState(true);
  } catch (e) {
    showToast(`Undo failed: ${e.message}`);
  }
}

function renderCard(it) {
  const isChoice = it.kind === "choice" && it.choice;
  const isL3 = it.tier === "L3" || it.tier === "L4";
  const checks = (it.checks || [])
    .map((c) => `<span class="${c.ok ? "chk-ok" : "chk-fail"}">${c.ok ? "✓" : "✗"} ${esc(c.name)}</span>`)
    .join("");
  const badge = isChoice
    ? `<span class="badge choice">△ Choice</span>`
    : `<span class="badge proof">◆ Ready</span>`;
  const l3Tag = isL3 ? `<span class="badge l3">L3 🔒</span>` : "";

  let bodyHtml = "";
  if (isChoice) {
    const opts = (it.choice.options || [])
      .map(
        (o, idx) =>
          `<button class="opt-btn ${o.recommended ? "rec" : ""}" data-act="pick" data-id="${esc(it.id)}" data-opt="${esc(o.id)}" data-label="${esc(o.label)}">
            <span>${idx + 1}. ${esc(o.label)}</span>
            <span>${o.recommended ? "★" : ""}</span>
          </button>`
      )
      .join("");
    bodyHtml = `<div class="choice-opts">${opts}</div>`;
  } else {
    bodyHtml = `
      <div class="card-actions">
        <button class="${isL3 ? "btn-danger" : "btn-primary"}" data-act="land" data-id="${esc(it.id)}">
          ${isL3 ? "Seal & Land (L3)" : "Approve & Land"}
        </button>
      </div>`;
  }

  return `
    <article class="p-card ${isChoice ? "choice" : ""} ${isL3 ? "l3" : ""}">
      <div class="eyebrow">
        <span>${esc(it.project)} · ${esc(it.slug)}</span>
        <span>${l3Tag} ${badge}</span>
      </div>
      <h2 class="p-claim">${esc(isChoice ? it.choice.question : it.claim)}</h2>
      <div class="p-checks">
        ${checks}
        <span>+${Number(it.adds || 0)}/-${Number(it.dels || 0)}</span>
        <span>${esc(it.jj)}</span>
      </div>
      ${it.risk ? `<p class="p-risk">${esc(it.risk)}</p>` : ""}
      ${bodyHtml}
    </article>`;
}

function render() {
  const list = visibleItems();
  const r = state.reentry || {};
  $("#summary-strip").innerHTML =
    `<span>△ ${Number(r.choices || 0)} choices · ◆ ${Number(r.ripe || 0)} ready · ◐ ${Number(r.working || 0)} working</span>` +
    `<span class="mono">${state.wasm ? "Z3 ✓" : ""}</span>`;

  document.querySelectorAll(".fpill").forEach((b) => {
    b.classList.toggle("active", b.dataset.filter === state.filter);
  });

  const deck = $("#deck");
  if (!list.length) {
    deck.innerHTML = `<div class="empty-state serif">All clear. Enjoy your day — heavy review waits on your desktop Studio.</div>`;
    return;
  }
  deck.innerHTML = list.map(renderCard).join("");
}

function wireEvents() {
  $("#filter-pills").addEventListener("click", (e) => {
    const btn = e.target.closest(".fpill");
    if (!btn) return;
    state.filter = btn.dataset.filter;
    render();
  });

  $("#deck").addEventListener("click", (e) => {
    const btn = e.target.closest("button[data-act]");
    if (!btn) return;
    const item = state.items.find((i) => i.id === btn.dataset.id);
    if (!item) return;
    if (btn.dataset.act === "pick") pickOption(item, btn.dataset.opt, btn.dataset.label);
    if (btn.dataset.act === "land") landItem(item, false);
  });

  $("#capture-bar").addEventListener("submit", async (e) => {
    e.preventDefault();
    const input = $("#capture-input");
    const text = input.value.trim();
    if (!text) return;
    input.disabled = true;
    try {
      await apiPost("/api/proofroom/capture", { text, co_design: false });
      input.value = "";
      showToast("Dispatched silently");
      setTimeout(() => loadState(true), 400);
    } catch (err) {
      showToast(`Capture failed: ${err.message}`);
    } finally {
      input.disabled = false;
    }
  });

  $("#btn-freeze").onclick = async () => {
    try {
      const res = await apiPost("/api/proofroom/freeze", { frozen: !state.frozen });
      state.frozen = Boolean(res.frozen);
      showToast(state.frozen ? "Frozen" : "Unfrozen");
      loadState(true);
    } catch (e) {
      showToast(`Freeze failed: ${e.message}`);
    }
  };

  $("#btn-theme").onclick = () => {
    state.theme = state.theme === "ft" ? "obsidian" : "ft";
    applyTheme();
  };

  $("#btn-ops").onclick = () => $("#ops-overlay").classList.remove("hidden");
  $("#ops-close").onclick = () => $("#ops-overlay").classList.add("hidden");
  $("#ops-overlay").addEventListener("click", (e) => {
    if (e.target.id === "ops-overlay") $("#ops-overlay").classList.add("hidden");
  });

  $("#seal-confirm").onclick = () => {
    const t = state.sealTarget;
    closeSeal();
    if (t) landItem(t, true);
  };
  $("#seal-cancel").onclick = closeSeal;
}

applyTheme();
wireEvents();
loadSafetyWasm();
loadState();
pollBiogate();
setInterval(() => {
  loadState(true);
  pollBiogate();
}, 10000);
