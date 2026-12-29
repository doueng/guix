// Proofroom Pocket: the phone's deck of what waits on you.
// It answers open questions, approves reviews, archives finished threads and
// takes a one-line capture. Reading a thread in depth is the Inbox's job; the
// dock at the bottom leads there and to the other views.
//
// Every button says what it does, and what the server refuses is shown as the
// server worded it. Approving and archiving are not undone from here.

// A link made for the tabbed app, as a notification's is, still finds it.
if (/^#(T\d+$|s\/|doc\/|(inbox|router|utkik|jj|term|docs|heavy|laptop)(\/|$))/.test(location.hash)) {
  location.replace("/ops" + location.hash);
}

const state = {
  items: [],
  reentry: {},
  wasm: null,
  filter: "all",
  theme: localStorage.getItem("proofroom-theme") || "ft",
  // Threads acted on, by id, with how each looked then. A card stays hidden
  // until the server's deck shows the thread changed or gone.
  resolved: new Map(),
  confirm: null,
};

const $ = (s) => document.querySelector(s);
const esc = (s) =>
  String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");

async function api(url, options) {
  const res = await fetch(url, options);
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

const apiGet = (url) => api(url, { headers: { Accept: "application/json" } });
const apiPost = (url, body) =>
  api(url, {
    method: "POST",
    headers: { "Content-Type": "application/json", Accept: "application/json" },
    body: JSON.stringify(body),
  });

function tierCode(t) {
  const s = String(t || "").toLowerCase();
  // A tier this page does not know is the most guarded one.
  return s === "l0" ? 0 : s === "l1" ? 1 : s === "l2" ? 2 : s === "l3" ? 3 : 4;
}

const isGuarded = (it) => tierCode(it.tier) >= 3;
const isWorking = (it) => ["working", "starting", "queued"].includes(it.status);
// An open review ask: approving it is what lands the work.
const reviewOf = (it) => (it.choice && it.choice.kind === "review" ? it.choice : null);
// An open question or action to answer.
const questionOf = (it) => (it.choice && it.choice.kind !== "review" ? it.choice : null);
const lookOf = (it) => [it.kind, it.status, it.choice && it.choice.ask_id, it.choice && it.choice.asks_version].join("|");

async function loadSafetyWasm() {
  try {
    const res = await fetch("/proofroom_safety.wasm");
    const { instance } = await WebAssembly.instantiate(await res.arrayBuffer(), {});
    state.wasm = instance.exports;
  } catch {
    state.wasm = null;
  }
}

// Whether the server's kernel would ask for a seal before this approval.
function needsSeal(item, sealed) {
  if (state.wasm) return state.wasm.may_land(tierCode(item.tier), 0, sealed, true, false) === 1;
  return isGuarded(item) && !sealed;
}

function applyTheme() {
  document.documentElement.dataset.theme = state.theme;
  localStorage.setItem("proofroom-theme", state.theme);
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute("content", state.theme === "ft" ? "#fff1e5" : "#11111b");
  $("#btn-theme").textContent = state.theme === "ft" ? "Dark" : "FT Paper";
}

function showToast(msg) {
  const el = $("#undo-toast");
  el.innerHTML = `<span>${esc(msg)}</span>`;
  el.classList.remove("hidden");
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), 6500);
}

function visibleItems() {
  return state.items.filter((it) => {
    if (state.resolved.has(it.id)) return false;
    if (state.filter === "choice") return it.kind === "choice";
    if (state.filter === "proof") return it.kind === "proof";
    if (state.filter === "l3") return isGuarded(it);
    return it.kind === "choice" || it.kind === "proof";
  });
}

async function loadState(silent = false) {
  try {
    const data = await apiGet("/api/proofroom/state?limit=24");
    if (!Array.isArray(data.items)) throw new Error("the server sent no deck");
    state.items = data.items;
    state.reentry = data.reentry || {};
    for (const [id, look] of state.resolved) {
      const it = state.items.find((i) => i.id === id);
      if (!it || lookOf(it) !== look) state.resolved.delete(id);
    }
    $("#live-dot").textContent = "live";
    $("#live-dot").className = "live-pill on";
    render();
  } catch (e) {
    // What is on screen stays, marked as no longer confirmed.
    $("#live-dot").textContent = "stale";
    $("#live-dot").className = "live-pill err";
    if (!silent) showToast(`Not synced: ${e.message}`);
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
  } catch { /* the banner is only ever shown on the server's word */ }
}

// Puts a question before an action that cannot be taken back.
function ask({ eyebrow, title, body, facts, yes, run }) {
  state.confirm = run;
  $("#confirm-eyebrow").textContent = eyebrow;
  $("#confirm-title").textContent = title;
  $("#confirm-body").textContent = body || "";
  $("#confirm-facts").textContent = facts || "";
  $("#confirm-facts").classList.toggle("hidden", !facts);
  $("#confirm-yes").textContent = yes;
  $("#confirm-overlay").classList.remove("hidden");
}

function closeConfirm() {
  state.confirm = null;
  $("#confirm-overlay").classList.add("hidden");
}

// Sends one action for `item`, hiding its card until the server's deck says
// what became of it, and putting it back if the server refuses.
async function send(item, url, payload, done) {
  try {
    state.resolved.set(item.id, lookOf(item));
    render();
    const res = await apiPost(url, payload);
    showToast(done(res));
    setTimeout(() => loadState(true), 400);
  } catch (e) {
    state.resolved.delete(item.id);
    render();
    showToast(`Not done: ${e.message}`);
  }
}

function pickOption(item, optId, label, confirmed = false) {
  const q = questionOf(item);
  if (!q) return;
  if (isGuarded(item) && !confirmed) {
    ask({
      eyebrow: `${item.tier} · CONFIRM`,
      title: `Answer “${q.question}” with: ${label}`,
      body: item.risk,
      facts: `thread: ${item.id}\nask: ${q.ask_id}`,
      yes: `Send “${label}”`,
      run: () => pickOption(item, optId, label, true),
    });
    return;
  }
  send(
    item,
    "/api/proofroom/choose",
    { thread: item.id, ask: q.ask_id, "asks-version": q.asks_version, option: optId, id: `pr-mob-${Date.now()}` },
    () => `Answered: ${label}`
  );
}

function approve(item, sealed = false) {
  const r = reviewOf(item);
  if (!r) return;
  if (needsSeal(item, sealed)) {
    ask({
      eyebrow: `${item.tier} · CONFIRM`,
      title: item.claim || item.title,
      body: item.risk,
      facts: `thread: ${item.id}\nrevision: ${r.revision || "none named"}\nevidence: ${r.evidence_sha || "none named"}`,
      yes: "Approve this review",
      run: () => approve(item, true),
    });
    return;
  }
  send(
    item,
    "/api/proofroom/land",
    {
      action: "approve",
      thread: item.id,
      ask: r.ask_id,
      revision: r.revision,
      "evidence-sha": r.evidence_sha,
      sealed,
      id: `pr-land-${Date.now()}`,
    },
    () => `Approved ${item.slug}`
  );
}

function archive(item, confirmed = false) {
  if (isWorking(item) && !confirmed) {
    ask({
      eyebrow: "CONFIRM",
      title: `Archive ${item.slug}?`,
      body: "Its Worker is still running and will be stopped.",
      facts: `thread: ${item.id}`,
      yes: "Archive it",
      run: () => archive(item, true),
    });
    return;
  }
  send(
    item,
    "/api/proofroom/land",
    { action: "archive", thread: item.id, id: `pr-land-${Date.now()}` },
    (res) => (res.action === "archived" ? `Archived ${item.slug}` : `Marked ${item.slug} read; the server did not archive it`)
  );
}

function renderCard(it) {
  const q = it.kind === "choice" ? questionOf(it) : null;
  const r = reviewOf(it);
  const guarded = isGuarded(it);
  const badge = q
    ? `<span class="badge choice">△ Choice</span>`
    : r
      ? `<span class="badge proof">◆ Review</span>`
      : `<span class="badge proof">◆ Done</span>`;
  const tierTag = guarded ? `<span class="badge l3">${esc(it.tier)} 🔒</span>` : "";

  let bodyHtml;
  if (q) {
    const opts = (q.options || [])
      .map(
        (o, idx) =>
          `<button class="opt-btn ${o.recommended ? "rec" : ""}" data-act="pick" data-id="${esc(it.id)}" data-opt="${esc(o.id)}" data-label="${esc(o.label)}">
            <span>${idx + 1}. ${esc(o.label)}</span>
            <span>${o.recommended ? "★" : ""}</span>
          </button>`
      )
      .join("");
    bodyHtml = `<div class="choice-opts">${opts}</div>`;
  } else if (r) {
    bodyHtml = `
      <div class="card-actions">
        <button class="${guarded ? "btn-danger" : "btn-primary"}" data-act="approve" data-id="${esc(it.id)}">
          Approve review${r.revision ? ` @${esc(String(r.revision).slice(0, 8))}` : ""}
        </button>
      </div>`;
  } else {
    bodyHtml = `
      <div class="card-actions">
        <button class="btn-ghost" data-act="archive" data-id="${esc(it.id)}">Archive</button>
      </div>`;
  }

  return `
    <article class="p-card ${q ? "choice" : ""} ${guarded ? "l3" : ""}">
      <div class="eyebrow">
        <span>${esc(it.project)} · ${esc(it.slug)}</span>
        <span>${tierTag} ${badge}</span>
      </div>
      <h2 class="p-claim">${esc(q ? q.question : it.claim)}</h2>
      <div class="p-checks">
        <span>+${Number(it.adds || 0)}/-${Number(it.dels || 0)}</span>
        <span>${esc(it.jj)}</span>
        <span>${esc(it.status)}</span>
      </div>
      ${it.risk ? `<p class="p-risk">${esc(it.risk)}</p>` : ""}
      ${bodyHtml}
    </article>`;
}

function render() {
  const list = visibleItems();
  const r = state.reentry || {};
  $("#summary-strip").innerHTML =
    `<span>△ ${Number(r.choices || 0)} choices · ◆ ${Number(r.ripe || 0)} ready · ◐ ${Number(r.working || 0)} working</span>`;

  document.querySelectorAll(".fpill").forEach((b) => {
    b.classList.toggle("active", b.dataset.filter === state.filter);
  });

  $("#deck").innerHTML = list.length
    ? list.map(renderCard).join("")
    : `<div class="empty-state serif">Nothing waits on you here.</div>`;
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
    if (btn.dataset.act === "approve") approve(item);
    if (btn.dataset.act === "archive") archive(item);
  });

  $("#capture-bar").addEventListener("submit", async (e) => {
    e.preventDefault();
    const input = $("#capture-input");
    const text = input.value.trim();
    if (!text) return;
    input.disabled = true;
    try {
      const res = await apiPost("/api/proofroom/capture", { text, co_design: false });
      input.value = "";
      showToast(res.warning ? `Thread ${res.thread} created, but: ${res.warning}` : `Started ${res.thread || "a thread"}`);
      setTimeout(() => loadState(true), 400);
    } catch (err) {
      showToast(`Not captured: ${err.message}`);
    } finally {
      input.disabled = false;
    }
  });

  $("#btn-theme").onclick = () => {
    state.theme = state.theme === "ft" ? "obsidian" : "ft";
    applyTheme();
  };

  const more = $("#more-sheet");
  const setMore = (open) => {
    more.classList.toggle("hidden", !open);
    $("#btn-more").setAttribute("aria-expanded", String(open));
  };
  $("#btn-more").onclick = () => setMore(more.classList.contains("hidden"));
  more.addEventListener("click", (e) => {
    if (e.target === more) setMore(false);
  });

  $("#confirm-yes").onclick = () => {
    const run = state.confirm;
    closeConfirm();
    if (run) run();
  };
  $("#confirm-no").onclick = closeConfirm;
  $("#confirm-overlay").addEventListener("click", (e) => {
    if (e.target.id === "confirm-overlay") closeConfirm();
  });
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
