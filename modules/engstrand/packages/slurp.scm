(define-module (engstrand packages slurp)
  #:use-module (gnu packages image)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils))

;; Cmd+Shift+I's region picker (T375). slurp outlines the window box under
;; the pointer as soon as it appears, before any click or drag, so the
;; picker opens with a box on screen. This slurp draws the pointer's selection
;; only while a button is held: no box until a drag, and a click still takes
;; the window under it.
(define-public slurp/quiet-hover
  (package/inherit slurp
    (arguments
     (substitute-keyword-arguments (package-arguments slurp)
       ((#:phases phases #~%standard-phases)
        #~(modify-phases #$phases
            (add-after 'unpack 'quiet-hover
              (lambda _
                (substitute* "render.c"
                  (("if \\(!current_selection->has_selection\\) \\{" all)
                   (string-append
                    "if (current_selection == &seat->pointer_selection &&\n"
                    "\t\t\t\tseat->button_state != WL_POINTER_BUTTON_STATE_PRESSED) {\n"
                    "\t\t\tcontinue;\n\t\t}\n\t\t" all)))))))))))
