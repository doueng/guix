(local spec (require :lib.lazy))

(fn hand-off [ctx]
  (vim.system [(vim.fn.expand "~/.local/bin/keyleader") :nav ctx.direction
               "from Neovim edge"]
              {:detach true}))

;; No multiplexer backend: at Neovim's edge keyleader nav moves to the next
;; Rex pane, then the next Hyprland window.
(spec.plugin :smart-splits-nvim/smart-splits.nvim
             {:version "^3.0.0"
              :lazy false
              :opts {:move {:at_edge hand-off}}})
