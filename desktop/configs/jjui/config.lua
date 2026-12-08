-- repos (T365): the jj tab's jjui shows one repo at a time and switches in
-- place, through desktop/bin/repos (run with jj util exec, so it sees the
-- shown repo as JJ_WORKSPACE_ROOT): w picks a repo by its trunk status,
-- ] and [ go to the next and previous one, and f12 takes the switch that
-- repos show (skal's repos) left pending.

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

local function pick()
  local out, err = jj("util", "exec", "--", "repos", "ls", "--tsv")
  if not out then return fail(err) end
  local labels, dirs = {}, {}
  for _, l in ipairs(split_lines(out)) do
    local dir, label = l:match("^(.-)\t(.*)$")
    if dir then
      table.insert(labels, label)
      dirs[label] = dir
    end
  end
  local choice = choose({ options = labels, title = "Repo", ordered = true })
  if choice and dirs[choice] then go(dirs[choice]) end
end

function setup(config)
  config.action("repos.pick", pick, { key = "w", scope = "revisions", desc = "switch repo" })
  config.action("repos.next", function() go("next") end, { key = "]", scope = "revisions", desc = "next repo" })
  config.action("repos.prev", function() go("prev") end, { key = "[", scope = "revisions", desc = "previous repo" })
  config.action("repos.pending", function() go("pending") end, { key = "f12", scope = "revisions", desc = "pending repo" })
end
