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
