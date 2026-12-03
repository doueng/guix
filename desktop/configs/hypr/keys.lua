local M = {}

local function quote(s)
  return "'" .. (s:gsub("'", "'\\''")) .. "'"
end

function M.log(keys, effect, kind)
  hl.exec_cmd("~/.local/bin/keylog add " .. (kind or "action") .. " hyprland " .. quote(keys) .. " " .. quote(effect))
end

function M.bind(chord, dispatcher, keys, effect, opts)
  return hl.bind(chord, function()
    hl.dispatch(dispatcher)
    M.log(keys, effect)
  end, opts)
end

function M.leave(dispatcher, keys, effect)
  return function()
    hl.dispatch(hl.dsp.submap("reset"))
    hl.dispatch(dispatcher)
    if keys then
      M.log(keys, effect)
    end
  end
end

-- A modifier pressed on its own, such as Shift for Alt+Space t H, reaches the
-- catch-all too, since Hyprland matches its press with no mods held (T293). The
-- submap binds the modifiers to this before its catch-all, so Hyprland runs it
-- first and the catch-all then lets that press go.
local modifier_pressed = false
function M.modifier()
  modifier_pressed = true
end

-- Hyprland also runs the catch-all after a bound key in the same submap, so leave only if that key did not.
function M.cancel(submap, keys, key)
  return function()
    if modifier_pressed then
      modifier_pressed = false
    elseif hl.get_current_submap() == submap then
      hl.dispatch(hl.dsp.submap("reset"))
      M.log(keys, key and ("Cancelled with " .. key) or "Cancelled by an unbound key", "cancel")
    end
  end
end

-- The terminal multiplexer's window: Ghostty with the ghostty-rex client (T207, T236).
M.mux_class = "dev.engstrand.Rex"

local function send_to_mux(chords)
  local active = hl.get_active_window()
  if not (active and active.class == M.mux_class) then
    local terminal = hl.get_windows({ class = M.mux_class })[1]
    if not terminal then
      hl.exec_cmd("~/.local/bin/mux-terminal")
      return false
    end
    hl.dispatch(hl.dsp.focus({ window = "address:" .. terminal.address }))
  end
  -- send_shortcut would make Hyprland run the handler again on release.
  for _, k in ipairs(chords) do
    for _, state in ipairs({ "down", "up" }) do
      hl.dispatch(hl.dsp.send_key_state({ mods = k.mods, key = k.key, state = state }))
    end
  end
  return true
end

local function tap(mods, key)
  hl.dispatch(hl.dsp.send_key_state({ mods = mods, key = key, state = "down" }))
  hl.dispatch(hl.dsp.send_key_state({ mods = mods, key = key, state = "up" }))
end

-- Cmd+Space: the launcher, the focused program's commands then the global ones (T208).
function M.launcher()
  hl.dispatch(hl.dsp.exec_cmd("~/.local/bin/palette"))
end

-- Alt+Space, the local prefix. ROUTES maps a window class to "pass" (the
-- window binds Alt+Space itself), a list of chords to send instead, or a local
-- submap; leader.lua generates it from leader.edn's :apps. Other windows get
-- the launcher, so no GTK window menu ever sees the key.
function M.alt_space(routes)
  return function()
    local active = hl.get_active_window()
    local route = active and routes[active.class]
    if route == "pass" then
      tap("ALT", "space")
    elseif type(route) == "table" then
      for _, k in ipairs(route) do
        tap(k.mods, k.key)
      end
      M.log("Alt+Space", "Forwarded to " .. active.class, "forward")
    elseif type(route) == "string" then
      hl.dispatch(hl.dsp.submap(route))
      M.log("Alt+Space", "Local leader menu", "leader")
    else
      M.launcher()
    end
  end
end

-- Run CMD and leave the submap: a Rex pane window's leader key runs its action
-- in the ghostty-rex hub (windows mode, T225).
function M.leave_exec(cmd, keys, effect)
  return function()
    hl.dispatch(hl.dsp.submap("reset"))
    hl.exec_cmd(cmd)
    M.log(keys, effect)
  end
end

-- Send CHORD to the focused window and leave the submap.
function M.leave_send(chord, keys, effect)
  return function()
    hl.dispatch(hl.dsp.submap("reset"))
    tap(chord.mods, chord.key)
    M.log(keys, effect)
  end
end

-- In Chrome, send a vimium-cljs command's chord; every other window gets the chord unchanged.
local function in_chrome(own_mods, key, chrome_key, keys, effect)
  return function()
    local active = hl.get_active_window()
    if active and active.class == "google-chrome" then
      tap("CTRL SHIFT", chrome_key)
      M.log(keys, effect)
    else
      tap(own_mods, key)
    end
  end
end

-- Non-Chrome windows get Alt+E back for Emacs M-e and fish's edit_command_buffer.
M.chrome_tab_list = in_chrome("ALT", "e", "e", "Alt+E", "Chrome tab list (side panel)")
-- kanata turns Cmd+T into Ctrl+T. Elsewhere Ctrl+T stays, such as fish's transpose on Caps+T.
M.chrome_vomnibar_new_tab = in_chrome("CTRL", "t", "y", "Cmd+T", "Vomnibar, pick opens in a new tab")
-- Chrome keeps Ctrl+L for its address bar and never gives it to an extension. Elsewhere Ctrl+L stays clear-screen etc.
M.chrome_vomnibar = in_chrome("CTRL", "l", "h", "Ctrl+L", "Vomnibar, pick opens in this tab")

-- Tiny fingers: Alt+Space s l in the ghostty-rex window.
local yank_chords = { { mods = "ALT", key = "space" }, { mods = "", key = "s" }, { mods = "", key = "l" } }

function M.mux_yank()
  -- Windows mode (T225): no ghostty-rex window, so the hub opens tiny fingers.
  if not hl.get_windows({ class = M.mux_class })[1] and hl.get_windows({ class = "dev.engstrand.RexPane" })[1] then
    hl.exec_cmd("rex -C ghostty-rex do mx.hints.open")
    M.log("Cmd+Y", "Copy visible text by hint")
  elseif send_to_mux(yank_chords) then
    M.log("Cmd+Y", "Copy visible text by hint")
  end
end

return M
