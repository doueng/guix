(use-modules (guix gexp)
             (guix packages)
             (guix utils)
             (gnu packages machine-learning))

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
     "onnx"
     "python-hypothesis"
     "ruff"))))
