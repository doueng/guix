-- Rex's Program Resume Protocol (OSC 7577, T234), as Rex's docs show it: each
-- :mksession under ~/.local/state/nvim/sessions, and loading one, as a
-- resumed nvim -S does, tells the Rex pane to bring Neovim back with that
-- session after a restart, which
-- desktop/configs/rex/init.lua trusts. The token leaves the environment, so
-- :terminal and other children cannot report.
local token = vim.env.OSC7577_TOKEN
vim.env.OSC7577_TOKEN = nil
vim.api.nvim_create_autocmd({ "SessionWritePost", "SessionLoadPost" }, {
  callback = function()
    if not token then return end
    local argv = { "nvim", "-S", vim.v.this_session }
    for i, arg in ipairs(argv) do argv[i] = vim.base64.encode(arg) end
    -- This process is Neovim's server; the pane runs its parent, the TUI.
    local body = ("pid=%d:time=%d:argv=%s"):format(vim.uv.os_getppid(), os.time(), table.concat(argv, ","))
    io.stderr:write("\27]7577;", body, ":mac=", vim.fn.sha256(body .. ":" .. token), "\27\\")
  end,
})
