-- rexdrive: run one terminal test scenario inside Rex's Lua engine.
--   rex do rexdrive.lua --args @scenario.json
-- The scenario is {name, cmd, cwd, size={cols,rows}, steps=[...], keep}; each
-- step is a list such as {"key","ctrl+c"}. It makes its own session, runs
-- the steps, returns {ok, steps, snaps, ms, failed}, and destroys the session.
-- Every wait is a Rex event or a 10 ms in-process poll of Rex's own screen,
-- never a fixed sleep. See README.md for the step list.
local T = 'com.superlogical.terminal'
local A = rex.args
local size = A.size or { 100, 30 }
-- cmd: the program, run directly unless shell is 'default' (through the
-- login shell, as rex new does). No cmd: the account's login shell, as a tab
-- that names none (the phone app's, rex new's) starts.
local opts = { size = { columns = size[1], rows = size[2] } }
if A.cmd then opts.command = A.cmd end
if A.cmd and A.shell ~= 'default' then opts.shell = 'none' end
if not A.close_on_exit then opts.exit = { on_completion = false } end
if A.cwd then opts.cwd = A.cwd end
local created, err = rex.call('session.create', {
  label = 'rexdrive-' .. (A.name or 'scenario'),
  initial_windows = { { window_label = A.name or 'scenario',
                        layout = { block = { flavor = T .. '.shell', options = opts } } } },
})
if err then error('session.create: ' .. err, 0) end
local sid = created.session_id
local b = created.initial_windows[1].block_ids[1]
-- Block methods and events need this connection attached to the session.
local _, aerr = rex.call('session.attach', { session_id = sid })
if aerr then error('session.attach: ' .. aerr, 0) end

local function call(method, args)
  return rex.call('block.method', { session_id = sid, block_id = b, method = method, args = args or {} })
end

-- Keys: named as in rex send-key (ctrl+c, alt+space, shift+enter, up), sent
-- as key events so Rex's own encoder turns them into bytes, as for the app.
local named = {
  enter = 'enter', ['return'] = 'enter', tab = 'tab', escape = 'escape', esc = 'escape',
  backspace = 'backspace', space = 'space', delete = 'delete', home = 'home', ['end'] = 'end',
  up = 'arrow_up', down = 'arrow_down', left = 'arrow_left', right = 'arrow_right',
  pageup = 'page_up', pagedown = 'page_down', page_up = 'page_up', page_down = 'page_down',
}
local punct = { ['-'] = 'minus', ['='] = 'equal', ['['] = 'bracket_left', [']'] = 'bracket_right',
  [';'] = 'semicolon', ["'"] = 'quote', [','] = 'comma', ['.'] = 'period', ['/'] = 'slash',
  ['\\'] = 'backslash', ['`'] = 'backquote' }
local function key_event(spec)
  local parts = {}
  for p in spec:gmatch('[^+]+') do parts[#parts + 1] = p end
  local k = table.remove(parts)
  local mods = {}
  for _, m in ipairs(parts) do mods[m] = true end
  local order = {}
  for _, m in ipairs({ 'shift', 'ctrl', 'alt', 'super' }) do if mods[m] then order[#order + 1] = m end end
  local code, text, cp
  if named[k] then
    code = named[k]
    cp = ({ enter = 13, tab = 9, escape = 27, backspace = 127, space = 32 })[code] or 0
    text = (code == 'space' and not mods.ctrl and not mods.alt) and ' ' or ''
  elseif k:match('^f%d+$') then code, cp, text = k, 0, ''
  elseif #k == 1 and k:match('%a') then
    code, cp = 'key_' .. k:lower(), string.byte(k:lower())
    text = (mods.ctrl or mods.alt or mods.super) and '' or (mods.shift and k:upper() or k)
  elseif #k == 1 and k:match('%d') then
    code, cp = 'digit_' .. k, string.byte(k)
    text = (mods.ctrl or mods.alt) and '' or k
  elseif punct[k] then
    code, cp = punct[k], string.byte(k)
    text = (mods.ctrl or mods.alt) and '' or k
  else error('unknown key: ' .. spec, 0) end
  return { key = code, mods = table.concat(order, '+'), consumed_mods = '', text = text,
           unshifted_codepoint = cp, composing = false, action = 'press' }
end

local function send_key(spec)
  local _, e = rex.call('block.event', { session_id = sid, block_id = b,
    event = { type = 'key', payload = key_event(spec) } })
  if e then error('key ' .. spec .. ': ' .. e, 0) end
end

local function screen_text()
  local r, e = call('format', { trim = true })
  if not r then error('format: ' .. e, 0) end
  return r.content
end

-- The visible screen: the last ROWS lines of screen and scrollback, plus the
-- cursor as {row, col} (1-based) from the vt format's cursor report.
local function visible()
  local r = call('format', { format = 'vt', extra_cursor = true })
  local row, col = 1, 1
  if r then
    local rr, cc = r.content:match('\27%[(%d+);(%d+)H$')
    if rr then row, col = tonumber(rr), tonumber(cc) end
  end
  local txt = call('format', {}).content
  local lines = {}
  for l in (txt .. '\n'):gmatch('([^\n]*)\n') do lines[#lines + 1] = l end
  while #lines > 0 and lines[#lines] == '' and #lines > size[2] do table.remove(lines) end
  local first = math.max(1, #lines - size[2] + 1)
  local out = {}
  for i = first, #lines do out[#out + 1] = (lines[i]:gsub('%s+$', '')) end
  while #out < size[2] do out[#out + 1] = '' end
  return out, row, col
end

local function snap_text()
  local lines, row, col = visible()
  return table.concat(lines, '\n') .. '\n-- cursor ' .. row .. ',' .. col .. '\n'
end

local function poll(timeout, f)
  local deadline = os.time() + timeout
  local last
  repeat
    local ok, v = f()
    if ok then return true, v end
    last = v
    rex.sleep(0.01)
  until os.time() > deadline
  return false, last
end

local function fg_name()
  local p = call('process', {})
  local f = p and p.foreground
  if not f then return nil, p end
  -- argv0 names skal (whose binary is snabb); a login shell's starts with -.
  local n = (f.argv0 and f.argv0:match('[^/]+$') or f.name):gsub('^%-', '')
  return n, p
end

local function wait_fg(name, timeout)
  -- Wake on Rex's process_changed event, but recheck at least every 50 ms:
  -- the change can land between a check and the wait that would hear it.
  local deadline = os.time() + timeout
  repeat
    if fg_name() == name then return true, name end
    rex.wait('terminal.process_changed', { block_id = b }, 0.05)
  until os.time() > deadline
  return false, 'foreground is ' .. tostring(fg_name())
end

local steps, snaps, failed = {}, {}, nil
local timeout = A.timeout or 10

-- Lua here has no millisecond clock (os.clock is CPU time), so read the
-- wall clock from date: a quarter millisecond a call.
local function hr() return tonumber(rex.exec({ 'date', '+%s%3N' }).stdout) end
local base = hr()

for i, s in ipairs(A.steps or {}) do
  local op, a1, a2 = s[1], s[2], s[3]
  local t1 = hr()
  local ok, detail = true, nil
  local pc, perr = pcall(function()
    if op == 'type' then
      local _, e = call('write', { data = a1 }); if e then error(e, 0) end
    elseif op == 'key' then send_key(a1)
    elseif op == 'keys' then for _, k in ipairs(a1) do send_key(k) end
    elseif op == 'screen' or op == 'screen-re' then
      ok, detail = poll(a2 or timeout, function()
        local t = screen_text()
        local hit
        if op == 'screen' then hit = t:find(a1, 1, true) else hit = t:find(a1) end
        return hit ~= nil, t
      end)
    elseif op == 'visible' then
      ok, detail = poll(a2 or timeout, function()
        local t = table.concat((visible()), '\n')
        return t:find(a1, 1, true) ~= nil, t
      end)
    elseif op == 'no-screen' then
      local t = screen_text()
      ok = t:find(a1, 1, true) == nil
      if not ok then detail = t end
    elseif op == 'fg' then ok, detail = wait_fg(a1, a2 or timeout)
    elseif op == 'raw' then
      ok, detail = poll(a2 or timeout, function()
        local m = call('input_mode', {})
        return m and m.canonical == false, m and rex.json.encode(m)
      end)
    elseif op == 'exit' then
      local p = call('process', {})
      local code = p and p.last_exit and p.last_exit.exit_code
      if code == nil then
        local ev = rex.wait('terminal.child_exited', { block_id = b }, a2 or timeout)
        code = ev and ev.exit_code
      end
      ok = code == a1
      detail = 'exit ' .. tostring(code)
    elseif op == 'settle' then
      -- Until the screen and cursor stay the same for A1 ms (default 50).
      local quiet, last, since = (a1 or 50) / 1000, nil, hr()
      ok, detail = poll(a2 or timeout, function()
        local s = snap_text()
        if s ~= last then last, since = s, hr() return false, s end
        return hr() - since >= quiet * 1000, s
      end)
    elseif op == 'snap' then snaps[a1] = snap_text()
    elseif op == 'closed' then
      -- Until the block is gone, as when its program ends a tab.
      local deadline = os.time() + (a1 or timeout)
      ok = false
      repeat
        local _, e = call('size', {})
        if e then ok = true break end
        rex.wait('block_closed', { block_id = b }, 0.05)
      until os.time() > deadline
      detail = ok and nil or 'block still open'
    elseif op == 'file' then
      -- Until file A1 holds exactly A2, as after an editor's :w.
      ok, detail = poll(s[4] or timeout, function()
        local f = io.open(a1, 'rb')
        local t = f and f:read('*a')
        if f then f:close() end
        return t == a2, tostring(t)
      end)
    elseif op == 'expect' then
      -- A golden screen as a wait: until the screen and cursor equal A2, and
      -- still do 30 ms later, so a late redraw (noise) fails. Without A2 (no
      -- golden yet) the screen is recorded once it settles.
      if a2 == nil then
        local quiet, last, since = 0.08, nil, hr()
        poll(timeout, function()
          local s = snap_text()
          if s ~= last then last, since = s, hr() return false end
          return hr() - since >= quiet * 1000
        end)
        snaps[a1] = snap_text()
      else
        ok, detail = poll(s[4] or timeout, function() local t = snap_text() return t == a2, t end)
        if ok then rex.sleep(0.03); local t = snap_text(); ok = t == a2; detail = t end
        snaps[a1] = ok and a2 or detail
        if not ok then detail = 'screen differs from golden ' .. a1 end
      end
    elseif op == 'resize' then
      local _, e = call('resize', { columns = a1, rows = a2 }); if e then error(e, 0) end
      size = { a1, a2 }
    else error('unknown step: ' .. tostring(op), 0) end
  end)
  if not pc then ok, detail = false, perr end
  local rec = { i = i, step = s, ok = ok, ms = hr() - t1 }
  if not ok then rec.detail = detail; pcall(function() rec.screen = snap_text() end) end
  steps[#steps + 1] = rec
  if not ok then failed = i; break end
end

local result = { name = A.name, ok = failed == nil, failed = failed, steps = steps, snaps = snaps,
                 ms = hr() - base, session = sid, block = b }
if not A.keep then pcall(rex.call, 'session.destroy', { session_id = sid }) end
return result
