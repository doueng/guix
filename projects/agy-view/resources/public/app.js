// agy-view mobile-first ACP frontend (vanilla ES module, zero build step)

const $ = (id) => document.getElementById(id);

const state = {
  connected: false,
  agentInfo: null,
  sessions: [],
  search: "",
  activeId: null,
  session: null,           // loaded session state
  pendingPermissions: [],  // all pending permissions across sessions
  attachments: [],         // [{mimeType, data, previewUrl}]
  es: null,
  reconnectMs: 1000,
};

// --- Utilities ---

function escapeHtml(s) {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderMarkdown(raw) {
  const text = String(raw ?? "");
  const codeBlocks = [];
  let md = text.replace(/```(\w*)\n([\s\S]*?)```/g, (_, lang, code) => {
    const idx = codeBlocks.length;
    codeBlocks.push({ lang, code });
    return `\u0000CODE${idx}\u0000`;
  });

  md = escapeHtml(md);

  // Inline code
  md = md.replace(/`([^`\n]+)`/g, "<code>$1</code>");
  // Bold & italic
  md = md.replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>");
  md = md.replace(/\*([^*\n]+)\*/g, "<em>$1</em>");
  // Links (http/https only)
  md = md.replace(/\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');

  // Paragraphs & simple lists/headings
  const lines = md.split("\n");
  const out = [];
  let inList = false;
  for (const line of lines) {
    const h = line.match(/^(#{1,3})\s+(.+)$/);
    const li = line.match(/^\s*[-*]\s+(.+)$/);
    if (h) {
      if (inList) { out.push("</ul>"); inList = false; }
      const lvl = h[1].length;
      out.push(`<h${lvl}>${h[2]}</h${lvl}>`);
    } else if (li) {
      if (!inList) { out.push("<ul>"); inList = true; }
      out.push(`<li>${li[1]}</li>`);
    } else if (line.trim() === "") {
      if (inList) { out.push("</ul>"); inList = false; }
    } else {
      if (inList) { out.push("</ul>"); inList = false; }
      out.push(`<p>${line}</p>`);
    }
  }
  if (inList) out.push("</ul>");

  let html = out.join("\n");
  html = html.replace(/\u0000CODE(\d+)\u0000/g, (_, idx) => {
    const { code } = codeBlocks[Number(idx)];
    return `<pre><button type="button" class="copy-code-btn" data-copy>Copy</button><code>${escapeHtml(code)}</code></pre>`;
  });
  return html;
}

function relativeTime(iso) {
  if (!iso) return "";
  const ms = Date.now() - Date.parse(iso);
  if (!Number.isFinite(ms)) return "";
  const s = Math.max(0, Math.floor(ms / 1000));
  if (s < 60) return `${s}s`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m}m`;
  const h = Math.floor(m / 60);
  if (h < 24) return `${h}h`;
  return `${Math.floor(h / 24)}d`;
}

function shortCwd(cwd) {
  if (!cwd) return "";
  return cwd.replace(/^\/home\/[^/]+/, "~");
}

let toastTimer = null;
function showToast(msg) {
  const el = $("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add("hidden"), 2600);
}

async function api(path, opts = {}) {
  const init = { ...opts, headers: { ...(opts.headers || {}) } };
  if (opts.body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(opts.body);
  }
  const res = await fetch(path, init);
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(data.error || `HTTP ${res.status}`);
  return data;
}

// --- Client-side ACP update reducer (mirrors backend) ---

function contentText(c) {
  if (!c) return "";
  if (typeof c === "string") return c;
  if (Array.isArray(c)) return c.map(contentText).filter(Boolean).join("\n");
  if (c.type === "text") return c.text || "";
  if (c.type === "content") return contentText(c.content);
  if (c.type === "resource") return c.resource?.text || c.resource?.uri || "";
  return c.text || "";
}

function applyUpdateToSession(sess, upd) {
  if (!sess || !upd) return;
  const kind = upd.sessionUpdate;
  const appendChunk = (itemKind) => {
    const c = upd.content;
    const text = c && c.type === "text" ? (c.text || "") : (typeof c === "string" ? c : null);
    const msgId = upd.messageId || null;
    const last = sess.items[sess.items.length - 1];
    if (last && last.kind === itemKind && (last.messageId || null) === msgId && text !== null) {
      last.text = (last.text || "") + text;
    } else {
      const item = { id: `${itemKind}-${sess.items.length}`, kind: itemKind, text: text || "" };
      if (msgId) item.messageId = msgId;
      if (c && c.type === "image") item.attachments = [c];
      sess.items.push(item);
    }
  };

  if (kind === "user_message_chunk") {
    appendChunk("user");
  } else if (kind === "agent_thought_chunk") {
    appendChunk("thought");
  } else if (kind === "agent_message_chunk") {
    appendChunk("agent");
  } else if (kind === "tool_call" || kind === "tool_call_update") {
    const tcId = upd.toolCallId || `tc-${sess.items.length}`;
    const existing = sess.items.find((it) => it.kind === "tool" && it.toolCallId === tcId);
    const rawIn = upd.rawInput || upd.args;
    const output = contentText(upd.content) ||
      (typeof upd.rawOutput === "string" ? upd.rawOutput :
        upd.rawOutput ? (upd.rawOutput.output || upd.rawOutput.stdout || JSON.stringify(upd.rawOutput, null, 2)) : null);
    const title = upd.title || rawIn?.toolSummary || rawIn?.CommandLine || rawIn?.Path || upd.kind || "Tool call";
    if (existing) {
      if (upd.title) existing.title = upd.title;
      if (upd.kind) existing.toolKind = upd.kind;
      if (upd.status) existing.status = upd.status;
      if (rawIn) existing.input = rawIn;
      if (output) existing.output = output;
    } else {
      sess.items.push({
        id: `tool-${tcId}`,
        kind: "tool",
        toolCallId: tcId,
        title,
        toolKind: upd.kind || "other",
        status: upd.status || "in_progress",
        input: rawIn,
        output,
      });
    }
  } else if (kind === "plan") {
    sess.plan = upd.entries || [];
  } else if (kind === "config_option_update") {
    sess.configOptions = upd.configOptions || [];
  } else if (kind === "current_mode_update") {
    const m = upd.currentModeId || upd.modeId;
    if (sess.modes) sess.modes.currentModeId = m;
    for (const o of (sess.configOptions || [])) {
      if (o.id === "mode") o.currentValue = m;
    }
  } else if (kind === "session_info_update") {
    if (upd.title) sess.title = upd.title;
  }
}

// --- Rendering ---

function renderStatus() {
  const dot = $("conn-dot");
  dot.className = "dot " + (state.connected ? "live" : "error");
  $("agent-ver").textContent = state.agentInfo?.version ? `v${state.agentInfo.version}` : "";
}

function renderGlobalPermBanner() {
  const el = $("global-perm-banner");
  const n = state.pendingPermissions.length;
  if (n === 0) {
    el.classList.add("hidden");
    return;
  }
  el.classList.remove("hidden");
  el.textContent = `⚠ ${n} permission request${n > 1 ? "s" : ""} waiting — tap to review`;
  el.onclick = () => {
    const p = state.pendingPermissions[0];
    if (p && p.sessionId) openSession(p.sessionId);
  };
}

function renderSessionList() {
  const el = $("session-list");
  const q = state.search.trim().toLowerCase();
  const permsBySid = new Map();
  for (const p of state.pendingPermissions) {
    permsBySid.set(p.sessionId, (permsBySid.get(p.sessionId) || 0) + 1);
  }
  const filtered = state.sessions.filter((s) => {
    if (!q) return true;
    return (s.title || "").toLowerCase().includes(q) ||
      (s.cwd || "").toLowerCase().includes(q) ||
      (s.sessionId || "").toLowerCase().includes(q);
  });

  if (!filtered.length) {
    el.innerHTML = `<div class="empty-state">${state.sessions.length ? "No matching sessions" : "No sessions yet"}</div>`;
    return;
  }

  el.innerHTML = filtered.map((s) => {
    const active = s.sessionId === state.activeId ? " active" : "";
    const pCount = permsBySid.get(s.sessionId) || s.pendingPermissions || 0;
    const badges = [
      pCount > 0 ? `<span class="badge badge-perm">⚠ ${pCount}</span>` : "",
      s.running ? `<span class="badge badge-run">● live</span>` : "",
    ].join("");
    return `<button type="button" class="session-card${active}" data-sid="${escapeHtml(s.sessionId)}">
      <div class="session-card-top">
        <span class="session-card-title">${escapeHtml(s.title || "Untitled session")}</span>
        ${badges}
      </div>
      <div class="session-card-meta">
        <span class="cwd-pill mono">${escapeHtml(shortCwd(s.cwd))}</span>
        <span>${escapeHtml(relativeTime(s.updatedAt))}</span>
      </div>
    </button>`;
  }).join("");
}

function renderPlan() {
  const el = $("plan-bar");
  const plan = state.session?.plan || [];
  if (!plan.length) {
    el.classList.add("hidden");
    return;
  }
  el.classList.remove("hidden");
  el.innerHTML = plan.map((e) => {
    const st = e.status || "pending";
    const icon = st === "completed" ? "✓" : st === "in_progress" ? "▸" : "○";
    return `<div class="plan-item ${escapeHtml(st)}"><span>${icon}</span><span>${escapeHtml(e.content)}</span></div>`;
  }).join("");
}

function renderChatHeader() {
  const s = state.session;
  if (!s) {
    $("chat-title").textContent = "Select a session";
    $("chat-subtitle").textContent = "";
    $("btn-settings").disabled = true;
    $("composer").classList.add("hidden");
    return;
  }
  const meta = state.sessions.find((x) => x.sessionId === s.sessionId);
  $("chat-title").textContent = s.title || meta?.title || "Session";
  const modelOpt = (s.configOptions || []).find((o) => o.id === "model");
  const modeOpt = (s.configOptions || []).find((o) => o.id === "mode");
  const parts = [shortCwd(s.cwd)];
  if (modelOpt?.currentValue) parts.push(modelOpt.currentValue);
  if (modeOpt?.currentValue) parts.push(modeOpt.currentValue);
  $("chat-subtitle").textContent = parts.filter(Boolean).join(" · ");
  $("btn-settings").disabled = false;
  $("composer").classList.remove("hidden");
  $("btn-send").classList.toggle("hidden", !!s.running);
  $("btn-stop").classList.toggle("hidden", !s.running);
}

function renderToolItem(item) {
  const st = item.status || "in_progress";
  const icon = st === "completed" ? "✓" : st === "failed" ? "✕" : "◌";
  const inputStr = item.input
    ? (typeof item.input === "string" ? item.input : JSON.stringify(item.input, null, 2))
    : "";
  const outputStr = item.output || "";
  return `<details class="block">
    <summary>
      <span class="tool-status ${escapeHtml(st)}">${icon}</span>
      <span class="tool-title mono">${escapeHtml(item.title || "Tool call")}</span>
      <span class="muted">${escapeHtml(item.toolKind || "")}</span>
    </summary>
    <div class="block-body">
      ${inputStr ? `<div class="tool-section-label">Input</div><pre class="mono">${escapeHtml(inputStr)}</pre>` : ""}
      ${outputStr ? `<div class="tool-section-label">Output</div><pre class="mono">${escapeHtml(outputStr)}</pre>` : ""}
      ${!inputStr && !outputStr ? `<span class="muted">No details</span>` : ""}
    </div>
  </details>`;
}

function renderMessages(scrollToBottom = false) {
  const el = $("messages");
  const s = state.session;
  if (!s) {
    el.innerHTML = `<div class="empty-state">Pick a session or tap + New to start talking to agy.</div>`;
    return;
  }
  const nearBottom = scrollToBottom || (el.scrollHeight - el.scrollTop - el.clientHeight < 120);

  if (!s.items.length && !s.running) {
    el.innerHTML = `<div class="empty-state">Empty session in <span class="mono">${escapeHtml(shortCwd(s.cwd))}</span>.<br>Send a message below.</div>`;
    return;
  }

  const parts = s.items.map((it) => {
    if (it.kind === "user") {
      const imgs = (it.attachments || [])
        .filter((a) => a.type === "image" && a.data)
        .map((a) => `<img src="data:${escapeHtml(a.mimeType || "image/png")};base64,${a.data}" alt="attachment">`)
        .join("");
      return `<div class="msg msg-user">
        <div>${escapeHtml(it.text).replace(/\n/g, "<br>")}</div>
        ${imgs ? `<div class="msg-attachments">${imgs}</div>` : ""}
      </div>`;
    }
    if (it.kind === "thought") {
      const preview = (it.text || "").trim().slice(0, 72).replace(/\s+/g, " ");
      return `<details class="block block-thought">
        <summary>
          <span>💭</span>
          <span class="tool-title">Thinking${preview ? `: ${escapeHtml(preview)}…` : ""}</span>
        </summary>
        <div class="block-body">${escapeHtml(it.text)}</div>
      </details>`;
    }
    if (it.kind === "tool") {
      return renderToolItem(it);
    }
    if (it.kind === "error") {
      return `<div class="msg msg-error">${escapeHtml(it.text)}</div>`;
    }
    return `<div class="msg msg-agent md">${renderMarkdown(it.text)}</div>`;
  });

  if (s.running) {
    parts.push(`<div class="thinking-pulse">● agy is working…</div>`);
  }

  el.innerHTML = parts.join("\n");
  if (nearBottom) {
    el.scrollTop = el.scrollHeight;
  }
}

function renderPermissions() {
  const dock = $("permission-dock");
  const sid = state.activeId;
  const perms = state.pendingPermissions.filter((p) => !sid || p.sessionId === sid);
  if (!perms.length || !sid) {
    dock.classList.add("hidden");
    return;
  }
  dock.classList.remove("hidden");
  dock.innerHTML = perms.map((p) => {
    const tc = p.toolCall || {};
    const title = tc.title || tc.kind || "Permission requested";
    const detail = tc.rawInput ? JSON.stringify(tc.rawInput, null, 2) : (tc.content ? contentText(tc.content) : "");
    const opts = (p.options || []).map((o) => {
      const k = o.kind || "";
      const cls = k.startsWith("allow") ? "allow" : k.startsWith("reject") ? "reject" : "";
      return `<button type="button" class="perm-btn ${cls}" data-perm="${escapeHtml(p.id)}" data-opt="${escapeHtml(o.optionId)}">${escapeHtml(o.name || o.optionId)}</button>`;
    }).join("");
    return `<div class="perm-card">
      <div class="perm-header">⚠ ${escapeHtml(title)}</div>
      ${detail ? `<div class="perm-detail mono">${escapeHtml(detail)}</div>` : ""}
      <div class="perm-actions">
        ${opts}
        <button type="button" class="perm-btn reject" data-perm="${escapeHtml(p.id)}" data-cancel="1">Cancel</button>
      </div>
    </div>`;
  }).join("");
}

function renderSettingsSheet() {
  const el = $("config-controls");
  const opts = state.session?.configOptions || [];
  if (!opts.length) {
    el.innerHTML = `<div class="muted">No configurable ACP options reported for this session.</div>`;
    return;
  }
  el.innerHTML = opts.map((o) => {
    const choices = (o.options || []).map((c) => {
      const sel = c.value === o.currentValue ? " selected" : "";
      return `<option value="${escapeHtml(c.value)}"${sel}>${escapeHtml(c.name || c.value)}</option>`;
    }).join("");
    return `<div>
      <label class="field-label" for="cfg-${escapeHtml(o.id)}">${escapeHtml(o.name || o.id)}</label>
      <select class="field-select" id="cfg-${escapeHtml(o.id)}" data-config-id="${escapeHtml(o.id)}">${choices}</select>
    </div>`;
  }).join("");
}

function renderAttachments() {
  const el = $("attach-preview");
  if (!state.attachments.length) {
    el.classList.add("hidden");
    el.innerHTML = "";
    return;
  }
  el.classList.remove("hidden");
  el.innerHTML = state.attachments.map((a, i) => `
    <div class="attach-chip">
      <img src="${a.previewUrl}" alt="preview">
      <button type="button" data-rm-attach="${i}" aria-label="Remove">×</button>
    </div>
  `).join("");
}

// --- Actions ---

async function refreshSessions() {
  try {
    const data = await api("/api/sessions?limit=150");
    state.sessions = data.sessions || [];
    renderSessionList();
    if (state.session) renderChatHeader();
  } catch (err) {
    showToast(`Sessions: ${err.message}`);
  }
}

async function openSession(sid, reload = false) {
  state.activeId = sid;
  $("app").classList.remove("view-list");
  $("app").classList.add("view-chat");
  renderSessionList();
  $("messages").innerHTML = `<div class="empty-state">Loading session…</div>`;

  const meta = state.sessions.find((s) => s.sessionId === sid);
  const qs = new URLSearchParams();
  if (meta?.cwd) qs.set("cwd", meta.cwd);
  if (reload) qs.set("reload", "1");

  try {
    const data = await api(`/api/sessions/${encodeURIComponent(sid)}?${qs.toString()}`);
    if (state.activeId !== sid) return;
    state.session = data;
    renderChatHeader();
    renderPlan();
    renderMessages(true);
    renderPermissions();
  } catch (err) {
    $("messages").innerHTML = `<div class="msg msg-error">Failed to load session: ${escapeHtml(err.message)}</div>`;
  }
}

async function createSession(cwd) {
  try {
    const data = await api("/api/sessions", { method: "POST", body: { cwd } });
    state.session = data;
    state.activeId = data.sessionId;
    state.sessions.unshift({
      sessionId: data.sessionId,
      cwd: data.cwd,
      title: "New session",
      updatedAt: new Date().toISOString(),
      running: false,
      pendingPermissions: 0,
    });
    $("new-sheet").classList.add("hidden");
    $("app").classList.remove("view-list");
    $("app").classList.add("view-chat");
    renderSessionList();
    renderChatHeader();
    renderPlan();
    renderMessages(true);
    renderPermissions();
    $("prompt-input").focus();
  } catch (err) {
    showToast(`New session failed: ${err.message}`);
  }
}

async function sendPrompt() {
  if (!state.activeId || !state.session) return;
  const input = $("prompt-input");
  const text = input.value.trim();
  const images = state.attachments.map(({ mimeType, data }) => ({ mimeType, data }));
  if (!text && !images.length) return;

  input.value = "";
  autoGrow(input);
  state.attachments = [];
  renderAttachments();

  try {
    await api(`/api/sessions/${encodeURIComponent(state.activeId)}/prompt`, {
      method: "POST",
      body: { text, images },
    });
  } catch (err) {
    showToast(`Send failed: ${err.message}`);
    input.value = text;
    autoGrow(input);
  }
}

async function cancelTurn() {
  if (!state.activeId) return;
  try {
    await api(`/api/sessions/${encodeURIComponent(state.activeId)}/cancel`, {
      method: "POST",
      body: {},
    });
    showToast("Cancelling turn…");
  } catch (err) {
    showToast(`Cancel failed: ${err.message}`);
  }
}

async function resolvePermission(permId, optionId, cancelled) {
  try {
    await api(`/api/permissions/${encodeURIComponent(permId)}`, {
      method: "POST",
      body: cancelled ? { cancelled: true } : { optionId },
    });
  } catch (err) {
    showToast(`Permission error: ${err.message}`);
  }
}

// --- SSE Live Stream ---

function connectSSE() {
  if (state.es) {
    try { state.es.close(); } catch {}
  }
  const es = new EventSource("/api/events");
  state.es = es;

  es.addEventListener("hello", (e) => {
    const data = JSON.parse(e.data);
    state.connected = true;
    state.reconnectMs = 1000;
    state.agentInfo = data.agentInfo;
    state.pendingPermissions = data.pendingPermissions || [];
    renderStatus();
    renderGlobalPermBanner();
    renderPermissions();
    renderSessionList();
  });

  es.addEventListener("connected", (e) => {
    const data = JSON.parse(e.data);
    state.connected = true;
    state.agentInfo = data.agentInfo;
    renderStatus();
  });

  es.addEventListener("disconnected", () => {
    state.connected = false;
    renderStatus();
  });

  es.addEventListener("turn_started", (e) => {
    const ev = JSON.parse(e.data);
    const meta = state.sessions.find((s) => s.sessionId === ev.sessionId);
    if (meta) { meta.running = true; meta.updatedAt = new Date().toISOString(); }
    if (state.session && state.session.sessionId === ev.sessionId) {
      state.session.running = true;
      if (ev.item) state.session.items.push(ev.item);
      renderChatHeader();
      renderMessages(true);
    }
    renderSessionList();
  });

  es.addEventListener("session_update", (e) => {
    const ev = JSON.parse(e.data);
    if (state.session && state.session.sessionId === ev.sessionId) {
      applyUpdateToSession(state.session, ev.update);
      renderPlan();
      renderChatHeader();
      renderMessages(false);
    }
  });

  es.addEventListener("turn_finished", (e) => {
    const ev = JSON.parse(e.data);
    const meta = state.sessions.find((s) => s.sessionId === ev.sessionId);
    if (meta) meta.running = false;
    if (state.session && state.session.sessionId === ev.sessionId) {
      state.session.running = false;
      state.session.stopReason = ev.stopReason;
      renderChatHeader();
      renderMessages(false);
    }
    renderSessionList();
  });

  es.addEventListener("turn_error", (e) => {
    const ev = JSON.parse(e.data);
    const meta = state.sessions.find((s) => s.sessionId === ev.sessionId);
    if (meta) meta.running = false;
    if (state.session && state.session.sessionId === ev.sessionId) {
      state.session.running = false;
      state.session.items.push({ id: `err-${Date.now()}`, kind: "error", text: ev.error || "Turn failed" });
      renderChatHeader();
      renderMessages(true);
    }
    renderSessionList();
  });

  es.addEventListener("permission_request", (e) => {
    const ev = JSON.parse(e.data);
    if (ev.permission) {
      state.pendingPermissions = state.pendingPermissions.filter((p) => p.id !== ev.permission.id);
      state.pendingPermissions.push(ev.permission);
      renderGlobalPermBanner();
      renderPermissions();
      renderSessionList();
      if (navigator.vibrate) navigator.vibrate([80, 40, 80]);
    }
  });

  es.addEventListener("permission_resolved", (e) => {
    const ev = JSON.parse(e.data);
    state.pendingPermissions = state.pendingPermissions.filter((p) => p.id !== ev.permissionId);
    renderGlobalPermBanner();
    renderPermissions();
    renderSessionList();
  });

  es.addEventListener("session_config", (e) => {
    const ev = JSON.parse(e.data);
    if (state.session && state.session.sessionId === ev.sessionId) {
      if (ev.configOptions) state.session.configOptions = ev.configOptions;
      if (ev.modes) state.session.modes = ev.modes;
      renderChatHeader();
    }
  });

  es.onerror = () => {
    state.connected = false;
    renderStatus();
    es.close();
    setTimeout(connectSSE, state.reconnectMs);
    state.reconnectMs = Math.min(state.reconnectMs * 2, 15000);
  };
}

// --- Wiring ---

function autoGrow(ta) {
  ta.style.height = "auto";
  ta.style.height = Math.min(ta.scrollHeight, 140) + "px";
}

function bindEvents() {
  $("session-search").addEventListener("input", (e) => {
    state.search = e.target.value;
    renderSessionList();
  });

  $("btn-refresh-list").addEventListener("click", refreshSessions);

  $("session-list").addEventListener("click", (e) => {
    const card = e.target.closest("[data-sid]");
    if (card) openSession(card.dataset.sid);
  });

  $("btn-back").addEventListener("click", () => {
    $("app").classList.remove("view-chat");
    $("app").classList.add("view-list");
  });

  $("composer").addEventListener("submit", (e) => {
    e.preventDefault();
    sendPrompt();
  });

  const ta = $("prompt-input");
  ta.addEventListener("input", () => autoGrow(ta));
  ta.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && !e.shiftKey && !e.isComposing && window.innerWidth >= 820) {
      e.preventDefault();
      sendPrompt();
    }
  });

  $("btn-stop").addEventListener("click", cancelTurn);

  $("file-input").addEventListener("change", (e) => {
    for (const file of Array.from(e.target.files || [])) {
      if (!file.type.startsWith("image/")) continue;
      const reader = new FileReader();
      reader.onload = () => {
        const result = String(reader.result || "");
        const comma = result.indexOf(",");
        if (comma > 0) {
          state.attachments.push({
            mimeType: file.type,
            data: result.slice(comma + 1),
            previewUrl: result,
          });
          renderAttachments();
        }
      };
      reader.readAsDataURL(file);
    }
    e.target.value = "";
  });

  $("attach-preview").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-rm-attach]");
    if (btn) {
      state.attachments.splice(Number(btn.dataset.rmAttach), 1);
      renderAttachments();
    }
  });

  $("permission-dock").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-perm]");
    if (!btn) return;
    btn.disabled = true;
    resolvePermission(btn.dataset.perm, btn.dataset.opt, btn.dataset.cancel === "1");
  });

  $("messages").addEventListener("click", (e) => {
    const btn = e.target.closest("[data-copy]");
    if (!btn) return;
    const code = btn.parentElement.querySelector("code")?.textContent || "";
    navigator.clipboard?.writeText(code).then(() => showToast("Copied")).catch(() => {});
  });

  // Settings sheet
  $("btn-settings").addEventListener("click", () => {
    renderSettingsSheet();
    $("settings-sheet").classList.remove("hidden");
  });

  $("config-controls").addEventListener("change", async (e) => {
    const sel = e.target.closest("[data-config-id]");
    if (!sel || !state.activeId) return;
    try {
      const res = await api(`/api/sessions/${encodeURIComponent(state.activeId)}/config`, {
        method: "POST",
        body: { configId: sel.dataset.configId, value: sel.value },
      });
      if (res.configOptions) state.session.configOptions = res.configOptions;
      if (res.modes) state.session.modes = res.modes;
      renderChatHeader();
      showToast("Updated");
    } catch (err) {
      showToast(`Config failed: ${err.message}`);
    }
  });

  $("btn-reload-session").addEventListener("click", () => {
    $("settings-sheet").classList.add("hidden");
    if (state.activeId) openSession(state.activeId, true);
  });

  $("btn-fork-session").addEventListener("click", async () => {
    if (!state.activeId || !state.session) return;
    $("settings-sheet").classList.add("hidden");
    try {
      const data = await api(`/api/sessions/${encodeURIComponent(state.activeId)}/fork`, {
        method: "POST",
        body: { cwd: state.session.cwd },
      });
      await refreshSessions();
      await openSession(data.sessionId);
      showToast("Session forked");
    } catch (err) {
      showToast(`Fork failed: ${err.message}`);
    }
  });

  // New session sheet
  $("btn-new-session").addEventListener("click", () => {
    const cwds = [...new Set(state.sessions.map((s) => s.cwd).filter(Boolean))].slice(0, 6);
    $("recent-cwds").innerHTML = cwds.map((c) =>
      `<button type="button" class="chip mono" data-cwd="${escapeHtml(c)}">${escapeHtml(shortCwd(c))}</button>`
    ).join("");
    $("new-sheet").classList.remove("hidden");
  });

  $("recent-cwds").addEventListener("click", (e) => {
    const chip = e.target.closest("[data-cwd]");
    if (chip) $("new-cwd").value = chip.dataset.cwd;
  });

  $("new-session-form").addEventListener("submit", (e) => {
    e.preventDefault();
    createSession($("new-cwd").value.trim());
  });

  // Close any sheet
  document.querySelectorAll(".sheet-backdrop, .sheet-close").forEach((el) => {
    el.addEventListener("click", () => {
      el.closest(".sheet")?.classList.add("hidden");
    });
  });

  // Resync when phone Safari returns from background
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "visible") {
      if (!state.connected) connectSSE();
      refreshSessions();
      if (state.activeId) openSession(state.activeId, false);
    }
  });
}

// --- Boot ---

async function boot() {
  bindEvents();
  connectSSE();
  try {
    const st = await api("/api/status");
    state.connected = st.connected;
    state.agentInfo = st.agentInfo;
    state.pendingPermissions = st.pendingPermissions || [];
    renderStatus();
    renderGlobalPermBanner();
  } catch (err) {
    showToast(`Status: ${err.message}`);
  }
  await refreshSessions();
}

boot();
