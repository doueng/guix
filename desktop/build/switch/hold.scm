(use-modules (guix scripts build) (guix store) (guix ui) (ice-9 match))

(with-error-handling
  (match (command-line)
    ((_ root item)
     (with-store store
       (register-root store (list item) root)
       (unless (valid-path? store item)
         (leave (G_ "~a was collected before it got a root; run the switch again~%") item))))
    (_ (leave (G_ "usage: hold.scm ROOT ITEM~%")))))
