(define-module (engstrand packages kaj)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages ghostty)
  #:use-module (engstrand packages zig)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (kaj))

(define (kaj-source-dir)
  (or (getenv "KAJ_DIR")
      (and (assoc "kaj" (read-checkouts-lock))
           (checkout-dir "KAJ_DIR" "kaj"))
      (string-append (passwd:dir (getpwuid (stat:uid (stat %repo-dir)))) "/projects/kaj")))

(define (keep-kaj-file? file _stat)
  (not (or (string-contains file "/.jj")
           (string-contains file "/.git")
           (string-contains file "/.zig-cache")
           (string-contains file "/zig-out")
           (string-contains file "/deps"))))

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
    (inputs (list libghostty-vt))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (replace 'build
            (lambda* (#:key inputs #:allow-other-keys)
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/kaj-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/kaj-zig-local")
              (invoke "zig" "build"
                      "-Doptimize=ReleaseSafe"
                      (string-append "-Dghostty-vt=" (assoc-ref inputs "libghostty-vt"))
                      "--prefix" #$output)))
          (delete 'install))))
    (home-page "https://github.com/doueng/kaj")
    (synopsis "Zig/Malm SGTG v2 session multiplexer daemon")
    (description "MIT-licensed Zig and Malm session multiplexer daemon speaking
SGTG v2 directly to segel, with OSC 7577 verified resume, structured skal value
checkpointing, and binary phone delta-sync.")
    (license license:expat)))
