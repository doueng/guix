;; Everything moonshine-mini runs or checks with. No pip, no venv.
;;   guix shell -m manifest.scm -- python3 ...
(use-modules (guix gexp)
             (guix packages)
             (guix utils)
             (gnu packages machine-learning))

;; Guix's onnxruntime has no aarch64 substitute, and its Python tests need
;; PyTorch, which would then be compiled too: hours on this laptop. Without
;; the tests only ONNX Runtime itself is built, once. python-onnx-asr is left
;; out for the same reason (its closure holds PyTorch as well).
(define onnxruntime-without-pytorch
  (package
    (inherit onnxruntime)
    (arguments
     (substitute-keyword-arguments (package-arguments onnxruntime)
       ((#:tests? _ #t) #f)
       ;; On aarch64 the import aborts where /sys is missing, as it is in the
       ;; build sandbox. check.sh imports it on the machine that will run it.
       ((#:phases phases)
        #~(modify-phases #$phases
            (delete 'python-sanity-check)))))
    (native-inputs
     (modify-inputs (package-native-inputs onnxruntime)
       (delete "python-pytorch" "python-einops" "python-parameterized"
               "python-psutil" "python-pytest" "python-sentencepiece")))))

(concatenate-manifests
 (list
  (packages->manifest
   (list onnxruntime-without-pytorch
         (list onnxruntime-without-pytorch "python")))
  (specifications->manifest
   '("python"
     "python-numpy"
     ;; Checks only: builds the small graphs the runtime is tested on.
     "onnx"
     "python-hypothesis"
     "ruff"))))
