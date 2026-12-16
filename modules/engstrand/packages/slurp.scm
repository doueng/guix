(define-module (engstrand packages slurp)
  #:use-module (gnu packages image)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils))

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
