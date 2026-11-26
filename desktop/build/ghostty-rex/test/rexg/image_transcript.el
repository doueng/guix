;;; image_transcript.el --- a bbh transcript naming a generated image -*- lexical-binding: t; -*-

;; The stand-in for emacs-bbh in rexg.verify's image check: tty Emacs with
;; the Doom bbh config (agent-shell.el, which loads bbh-image.el), showing a
;; transcript whose Worker reply names BBH_IMAGE, in the bbh tab of
;; ghostty-rex. The picture must reach the screen through Rex and rexg-render.

(dolist (pkg '("agent-shell" "acp" "shell-maker" "map" "org" "goto-chg" "evil"))
  (add-to-list 'load-path (expand-file-name pkg (getenv "BBH_ELISP_BUILD"))))
(defmacro after! (feature &rest body)
  `(with-eval-after-load ',feature ,@body))
(require 'evil)
(load (getenv "BBH_DOOM_AGENT_SHELL") nil t)
(setq inhibit-startup-screen t)
(menu-bar-mode -1)

(with-current-buffer (get-buffer-create "bbh transcript")
  (eng/bbh-transcript-mode)
  (let ((inhibit-read-only t))
    (insert "* You\nDraw a friendly babashka robot painting.\n\n"
            "* Worker W316\nGenerated one image at medium quality:\n"
            (getenv "BBH_IMAGE") "\n"
            "IMAGE-PROOF colours=" (number-to-string (display-color-cells)) "\n"))
  (goto-char (point-min))
  (switch-to-buffer (current-buffer)))
