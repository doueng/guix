(define-module (engstrand packages kaj)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (kaj))

(define (kaj-source-dir)
  (checkout-dir "KAJ_DIR" "kaj"))

;; kaj's build.zig.zon takes virke from the path deps/virke, a gitignored
;; symlink to the virke checkout, which keep-kaj-file? drops; the build copies
;; it back in from VIRKE_DIR, else the pinned virke.
(define (virke-source-dir)
  (checkout-dir "VIRKE_DIR" "virke"))

(define (path-has-dir? file dir)
  (or (string-contains file (string-append "/" dir "/"))
      (string-suffix? (string-append "/" dir) file)))

(define (keep-virke-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out"))))

(define (keep-kaj-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out")
           (path-has-dir? file "deps"))))

(define kaj
  (package
    (name "kaj")
    (version "0.1.0")
    (source (local-file (kaj-source-dir) "kaj-src"
                        #:recursive? #t
                        #:select? keep-kaj-file?))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list zig-0.17))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (add-after 'unpack 'add-virke
            (lambda _
              (mkdir-p "deps")
              (copy-recursively #$(local-file (virke-source-dir) "virke-src"
                                              #:recursive? #t
                                              #:select? keep-virke-file?)
                                "deps/virke"
                                #:log (%make-void-port "w"))))
          (replace 'build
            (lambda _
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/kaj-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/kaj-zig-local")
              (invoke "zig" "build" "-Drelease=true" "--prefix" #$output)))
          (delete 'install))))
    (home-page "https://github.com/doueng/kaj")
    (synopsis "Zig/Malm SGTG v2 session multiplexer daemon")
    (description "MIT-licensed Zig and Malm session multiplexer daemon speaking
SGTG v2 directly to segel, with OSC 7577 verified resume, structured skal value
checkpointing, and binary phone delta-sync.")
    (license license:expat)))
