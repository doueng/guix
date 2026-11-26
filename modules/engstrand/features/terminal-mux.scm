(define-module (engstrand features terminal-mux)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages ghostty)
  #:use-module (engstrand packages jjui)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages rex)
  #:export (feature-familiar-terminal-mux))

;; The terminal multiplexer: Ghostty drawing a Rex session through the bb
;; ghostty-rex client (T207, T236). The client starts the local Rex server
;; itself, with the window's environment. rexg-render is its C half, built on
;; libghostty-vt; rexg-panes draws the windows mode's pane windows itself when
;; GHOSTTY_REX_PANES=own (T232 step 4); jjui and jj run in its startup tabs.
(define (feature-familiar-terminal-mux)
  (feature-package-set
   'familiar-terminal-mux
   #:home-packages (list rex rexg-render rexg-panes jjui jujutsu)))
