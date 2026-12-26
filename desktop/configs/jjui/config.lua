local function fail(err) flash({ text = tostring(err), error = true }) end

local function trim(s)
  return s and (s:gsub("%s+$", "")) or ""
end

local function show(dir, rs)
  if not dir or dir == "" then return end
  local cur = trim(jj("--ignore-working-copy", "workspace", "root") or "")
  if dir ~= cur then
    local ok, err = change_workspace(dir)
    if not ok then return fail(err) end
  end
  if rs and rs ~= "" then
    revset.set(rs)
  else
    revset.reset()
  end
  revisions.refresh()
end

local function go(spec)
  local out, err = jj("util", "exec", "--", "repos", "to", spec)
  if not out then return fail(err) end
  show(trim(out))
end

local function list_monorepo_projects(root)
  if not root or root == "" then return nil end
  local out = jj("util", "exec", "--", "ls", "-1", root .. "/projects")
  if not out then return nil end
  local names = {}
  for _, l in ipairs(split_lines(out)) do
    local n = trim(l)
    if n ~= "" then table.insert(names, n) end
  end
  if #names == 0 then return nil end
  table.sort(names)
  return names
end

local function pick()
  local cur = trim(jj("--ignore-working-copy", "workspace", "root") or "")
  local mono_root = cur
  local subs = list_monorepo_projects(mono_root)
  if not subs and os and os.getenv then
    local home = os.getenv("HOME")
    if home and home ~= "" then
      mono_root = home .. "/guix"
      subs = list_monorepo_projects(mono_root)
    end
  end
  if subs then
    local labels, targets = {}, {}
    local function add(label, target)
      -- jjui choose(ordered=true) only numbers rows 1-9.
      if #labels >= 9 then label = "   " .. label end
      table.insert(labels, label)
      targets[label] = target
    end
    add("guix (all)", { dir = mono_root, revset = nil })
    for _, name in ipairs(subs) do
      add("projects/" .. name, { dir = mono_root, revset = 'present(@) | files("projects/' .. name .. '")' })
    end
    local choice = choose({ options = labels, title = "Project (monorepo)", ordered = true })
    if choice and targets[choice] then
      show(targets[choice].dir, targets[choice].revset)
    end
    return
  end

  local out, err = jj("util", "exec", "--", "repos", "ls", "--tsv")
  if not out then return fail(err) end
  local labels, dirs, title = {}, {}, "Repo"
  for _, l in ipairs(split_lines(out)) do
    local dir, label = l:match("^(.-)\t(.*)$")
    if dir == "" then
      title = "Repo" .. label
    elseif dir then
      -- jjui choose(ordered=true) only numbers rows 1-9.
      if #labels >= 9 then label = "   " .. label end
      table.insert(labels, label)
      dirs[label] = dir
    end
  end
  local choice = choose({ options = labels, title = title, ordered = true })
  if choice and dirs[choice] then go(dirs[choice]) end
end

local function jjws(...)
  local out, err = jj("util", "exec", "--", "skal", "-c", table.concat({ "jjws", ... }, " "))
  if not out then return nil, err end
  local verdict, why = out:gsub("%s+$", ""):match("^([^\t]*)\t?(.*)$")
  return verdict, why
end

local offers = {
  delete = { "forget and delete the folder", "skip" },
  forget = { "forget (the folder is gone)", "skip" },
  ask = { "skip", "forget, keep the folder", "forget and delete the folder" },
}
local answers = {
  ["forget and delete the folder"] = "delete",
  ["forget (the folder is gone)"] = "forget",
  ["forget, keep the folder"] = "forget",
}

local function remove_workspace()
  local id = context.change_id()
  if not id then return end
  local names, err = jj("--ignore-working-copy", "log", "--no-graph", "-r", id, "-T",
    'working_copies.filter(|w| w.name() != "default").map(|w| w.name() ++ "\\n").join("")')
  if not names then return fail(err) end
  local name = split_lines(names)[1]
  if not name or name == "" then return fail("no other workspace has its working copy here") end
  if name:find("[^%w._-]") then return fail("jjws takes plain workspace names, not " .. name) end
  local verdict, why = jjws("plan", name)
  if not verdict then return fail(why) end
  if verdict == "keep" then return fail(name .. " is kept: " .. why) end
  local title = "Remove workspace " .. name .. ((why ~= "") and (": " .. why) or "")
  local answer = answers[choose({ options = offers[verdict] or offers.ask, title = title, ordered = true }) or ""]
  if not answer then return end
  if verdict ~= "ask" then answer = "safe" end
  local removed, rwhy = jjws("rm", name, answer)
  if not removed then return fail(rwhy) end
  if removed == "no" then return fail(name .. " not removed: " .. rwhy) end
  flash({ text = name .. ": " .. removed .. ((rwhy ~= "") and (" (" .. rwhy .. ")") or "") })
  revisions.refresh()
end

local function rebase_all()
  local plan, err = jj("util", "exec", "--", "jj-rebase-all", "--dry-run")
  if not plan then return fail(err) end
  local lines = split_lines(trim(plan))
  local summary = lines[#lines]
  if summary:find("^nothing") then return flash({ text = trim(plan) }) end
  local yes = "rebase"
  if choose({ options = { yes, "cancel" }, title = summary, ordered = true }) ~= yes then return end
  local out, rerr = jj("util", "exec", "--", "jj-rebase-all")
  if not out then return fail(rerr) end
  flash({ text = trim(out) })
  revisions.refresh()
end

function setup(config)
  config.action("stacks.rebase_all", rebase_all, { key = "alt+r", scope = "revisions", desc = "rebase all onto trunk" })
  config.action("workspace.remove", remove_workspace, { key = "shift+x", scope = "revisions", desc = "remove workspace" })
  config.action("repos.pick", pick, { key = "w", scope = "revisions", desc = "switch repo" })
  config.action("repos.next", function() go("next") end, { key = "]", scope = "revisions", desc = "next repo" })
  config.action("repos.prev", function() go("prev") end, { key = "[", scope = "revisions", desc = "previous repo" })
  config.action("repos.pending", function() go("pending") end, { key = "f12", scope = "revisions", desc = "pending repo" })
end
