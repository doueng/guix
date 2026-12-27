(use-modules (guix packages)
             (guix gexp)
             (guix git-download)
             (guix build-system zig)
             ((guix licenses) #:prefix license:)
             (gnu packages linux)
             (gnu packages freedesktop)
             (gnu packages xdisorg))

(define %source-dir (dirname (current-filename)))

(define %snabb-dir (or (getenv "SNABB_DIR") (string-append (dirname %source-dir) "/snabb")))
(define zig-0.17 (primitive-load (string-append %snabb-dir "/zig.scm")))
(define zig-cache
  (let ((f (string-append %snabb-dir "/zig-cache.scm")))
    (and (file-exists? f) (primitive-load f))))

(define %virke-dir
  (let ((linked (string-append %source-dir "/deps/virke")))
    (cond ((file-exists? linked) (canonicalize-path linked))
          ((getenv "VIRKE_DIR") => canonicalize-path)
          ((file-exists? (string-append (dirname %source-dir) "/virke"))
           (canonicalize-path (string-append (dirname %source-dir) "/virke")))
          (else #f))))

(define (virke-file? file _stat)
  (or (string=? file %virke-dir)
      (let ((top (car (string-split (string-drop file (+ 1 (string-length %virke-dir))) #\/))))
        (not (member top '(".git" ".jj" ".zig-cache" "zig-out"))))))

(define virke-src
  (and %virke-dir
       (local-file %virke-dir "virke-checkout" #:recursive? #t #:select? virke-file?)))

(define (source-file? file stat)
  (or (string=? file %source-dir)
      (let ((rel (string-drop file (+ 1 (string-length %source-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "build.zig.zon" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out" "zig-pkg")))))))

(package
  (name "eko")
  (version "0.1.0")
  (source (local-file %source-dir "eko-checkout" #:recursive? #t #:select? source-file?))
  (build-system zig-build-system)
  (arguments
   (list
    #:zig zig-0.17
    #:zig-build-target "aarch64-linux-musl"
    #:zig-release-type "fast"
    #:install-source? #f
    #:zig-build-flags
    #~(list "-Dcpu=apple_m1"
            (string-append "-Dpw-record=" #$(file-append pipewire "/bin/pw-record"))
            (string-append "-Dwtype=" #$(file-append wtype "/bin/wtype"))
            (string-append "-Dwl-copy=" #$(file-append wl-clipboard "/bin/wl-copy"))
            (string-append "-Dwl-paste=" #$(file-append wl-clipboard "/bin/wl-paste")))
    #:tests? #f
    #:phases
    #~(modify-phases %standard-phases
        (add-after 'configure 'use-zig-musl
          (lambda _ (unsetenv "ZIG_LIBC")))
        #$@(if virke-src
               #~((add-after 'unpack-dependencies 'add-local-virke
                    (lambda _
                      (unless (file-exists? "deps/virke")
                        (mkdir-p "deps")
                        (copy-recursively #$virke-src "deps/virke"
                                          #:log (%make-void-port "w"))))))
               #~())
        #$@(if zig-cache
               #~((add-after 'configure 'warm-zig-cache
                    (lambda _
                      (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
                      (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t)))))
               #~()))))
  (inputs (list pipewire wtype wl-clipboard))
  (supported-systems '("aarch64-linux"))
  (home-page "file:///home/engstrand/projects/eko")
  (synopsis "Push-to-talk dictation for the Apple M1 under Asahi Linux")
  (description "eko records while a key is held, transcribes with NVIDIA's
Parakeet (a Q8_0 GGUF, mapped from disk) on the M1's NEON cores, and types
the text into the focused window.  Nothing stays resident between
dictations.")
  (license #f))
