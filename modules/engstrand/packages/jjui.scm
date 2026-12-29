(define-module (engstrand packages jjui)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (jjui))

(define (jjui-source-dir)
  (checkout-dir "JJUI_DIR" "jjui"))

(define (path-has-dir? file dir)
  (or (string-contains file (string-append "/" dir "/"))
      (string-suffix? (string-append "/" dir) file)))

(define (keep-jjui-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out")
           (path-has-dir? file "deps"))))

(define-public jjui
  (package
    (name "jjui")
    (version "0.1.0")
    (source (local-file (jjui-source-dir) "jjui-src"
                        #:recursive? #t
                        #:select? keep-jjui-file?))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list zig-0.17))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (add-after 'unpack 'add-virke #$(add-virke-phase))
          (add-after 'unpack 'add-malm #$(add-malm-phase))
          (replace 'build
            (lambda _
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/jjui-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/jjui-zig-local")
              (invoke "zig" "build" "-Drelease=true" "--prefix" #$output)))
          (delete 'install))))
    (synopsis "Zero-idle-wakeup Malm/Zig terminal user interface for Jujutsu")
    (description "Terminal user interface for Jujutsu with Z3-verified Malm core
modules, native OSC 7577 resume reporting, and blocking epoll event loop with
0 Hz idle wakeups.")
    (home-page "https://github.com/doueng/guix")
    (license license:expat)))
