-- repos (T365): the jj tab's jjui shows one repo at a time and switches in
-- place, through desktop/bin/repos (run with jj util exec, so it sees the
-- shown repo as JJ_WORKSPACE_ROOT): w picks a repo by its trunk status,
-- ] and [ go to the next and previous one, and f12 takes the switch that
-- repos show (skal's repos) left pending.
--
-- workspaces (T380): the log marks another workspace's working copy ⌂ name
-- (jj's templates.log); X on it removes that workspace through skal's jjws,
-- which keeps the default one, the one shown, a live varv Worker's, and asks
-- before deleting unsaved, undescribed work.

local function fail(err) flash({ text = tostring(err), error = true }) end

local function show(dir)
  if not dir or dir == "" then return end
  local ok, err = change_workspace(dir)
  if not ok then return fail(err) end
  revisions.refresh()
end

local function go(spec)
  local out, err = jj("util", "exec", "--", "repos", "to", spec)
  if not out then return fail(err) end
  show((out:gsub("%s+$", "")))
end

-- repos ls --tsv prints an aligned table (T380): the header (an empty DIR)
-- joins the title, whose "Repo" is as wide as choose's "N. " and padding, so
-- its columns sit over the rows'. Rows past the ninth get no number from
-- choose, so they take spaces in its place.
local function pick()
  local out, err = jj("util", "exec", "--", "repos", "ls", "--tsv")
  if not out then return fail(err) end
  local labels, dirs, title = {}, {}, "Repo"
  for _, l in ipairs(split_lines(out)) do
    local dir, label = l:match("^(.-)\t(.*)$")
    if dir == "" then
      title = "Repo" .. label
    elseif dir then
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
  -- Only an ask takes the answer: should the workspace gain unsaved work after
  -- a plain delete was offered, safe makes jjws skip it instead.
  if verdict ~= "ask" then answer = "safe" end
  local removed, rwhy = jjws("rm", name, answer)
  if not removed then return fail(rwhy) end
  if removed == "no" then return fail(name .. " not removed: " .. rwhy) end
  flash({ text = name .. ": " .. removed .. ((rwhy ~= "") and (" (" .. rwhy .. ")") or "") })
  revisions.refresh()
end

function setup(config)
  config.action("workspace.remove", remove_workspace, { key = "shift+x", scope = "revisions", desc = "remove workspace" })
  config.action("repos.pick", pick, { key = "w", scope = "revisions", desc = "switch repo" })
  config.action("repos.next", function() go("next") end, { key = "]", scope = "revisions", desc = "next repo" })
  config.action("repos.prev", function() go("prev") end, { key = "[", scope = "revisions", desc = "previous repo" })
  config.action("repos.pending", function() go("pending") end, { key = "f12", scope = "revisions", desc = "pending repo" })
end
