;; The gguf Python library the scripts here need, without the Qt GUI Guix's
;; python-gguf propagates (it builds PySide6 from source on aarch64):
;;   guix shell -e '(load "tools/voice/python-gguf.scm")' python python-numpy -- python3 tools/voice/gguf_prune_pack.py ...
;; The file's value is the package.
(use-modules (guix packages)
             (guix gexp)
             (gnu packages machine-learning)
             (gnu packages python-build)
             (gnu packages python-xyz)
             (gnu packages check))

(package
  (inherit python-gguf)
  (name "python-gguf-minimal")
  (arguments
   (list
    #:tests? #f
    #:phases
    #~(modify-phases %standard-phases
        (add-after 'unpack 'chdir
          (lambda _ (chdir "gguf-py")))
        ;; It imports every module and entry point, the GUI among them.
        (delete 'sanity-check))))
  (propagated-inputs (list python-numpy python-pyyaml python-tqdm))
  (native-inputs (list python-poetry-core)))
