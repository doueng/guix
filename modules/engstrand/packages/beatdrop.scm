;; beatdrop (T492): Apple's own per-model speaker tuning and a thermal and
;; excursion safety engine for the internal speakers, from GravityLinux.
;; beatdropd is the Rust daemon that owns the speaker PCM and the kernel's
;; Speaker Volume Unlock lease; gravity-beatdrop-extract fetches this model's
;; tuning (AID4 on the J313) from Apple's OTA CDN and compiles it into the
;; hash-verified AID4.json beatdropd loads.  Nothing here is enabled unless
;; the system's speaker stack is 'beatdrop (modules/engstrand/system/asahi.scm).
(define-module (engstrand packages beatdrop)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (engstrand asahi sound)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (gnu packages base)
  #:use-module (gnu packages python)
  #:use-module (guix build-system cargo)
  #:use-module (guix build-system copy)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages))

(define-public beatdropd
  (let ((commit "f872eb0b1ba3c6ee429a5cbe2973b90be13d049f")
        (revision "0"))
    (package
      (name "beatdropd")
      (version (git-version "0.1.0" revision commit))
      (source (origin
                (method git-fetch)
                (uri (git-reference
                      (url "https://github.com/GravityLinux/beatdropd")
                      (commit commit)))
                (file-name (git-file-name name version))
                (sha256
                 (base32 "19wzr8w38qc1817l99n9ddhvhnjm4zf372ngwx12qlr8g6shx87d"))
                ;; --max-coil-c: cap the coil limits at speakersafetyd's
                ;; (T492), stricter than Apple's 135 C hard limit.
                (patches (list (local-file (string-append %repo-dir "/modules/engstrand/packages/patches/beatdropd-max-coil-c.patch"))))))
      (build-system cargo-build-system)
      ;; Without the pipewire feature: the user-session bridge is
      ;; beatdropd-pw (desktop/build/beatdrop/pw), not the daemon's C shim.
      (arguments (list #:install-source? #f))
      (inputs (cargo-inputs 'beatdropd #:module '(engstrand packages beatdrop-crates)))
      (supported-systems '("aarch64-linux"))
      (home-page "https://github.com/GravityLinux/beatdropd")
      (synopsis "Speaker tuning and safety daemon for Apple Silicon Macs")
      (description "beatdropd sits between PipeWire and the raw ALSA speaker PCM
of an Apple Silicon Mac.  It applies the per-model macOS tuning (loudness
compensated volume, crosstalk cancellation, multiband dynamics, limiting) and
real-time thermal and excursion protection, and holds the kernel's speaker
watchdog lease so the amplifiers mute if it stops.")
      (license license:gpl2+))))

;; beatdropd-pw, the user-session PipeWire sink that feeds beatdropd
;; (desktop/build/beatdrop/pw), and beatdropd-mockd, the stand-in daemon its
;; silent test talks to.  What the build reads, so a test edit rebuilds nothing.
(define %pw-dir (string-append %repo-dir "/desktop/build/beatdrop/pw"))

(define (pw-source-file? file stat)
  (or (string=? file %pw-dir)
      (let ((rel (string-drop file (+ 1 (string-length %pw-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out")))))))

(define-public beatdropd-pw
  (package
    (name "beatdropd-pw")
    (version "0.1.0")
    (source (local-file %pw-dir "beatdropd-pw-checkout" #:recursive? #t #:select? pw-source-file?))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags
      #~(list (string-append "-Dpipewire=" #$(this-package-input "asahi-pipewire"))
              (string-append "-Dglibc=" #$(this-package-input "glibc")))
      #:phases
      #~(modify-phases %standard-phases
          ;; build.zig links Zig's own glibc stubs and names the loader itself.
          (add-after 'configure 'use-zig-libc
            (lambda _ (unsetenv "ZIG_LIBC")))
          (add-after 'configure 'warm-zig-cache
            (lambda _
              (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
              (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t))))
          (add-after 'build+install 'install-mockd
            (lambda _
              (invoke "zig" "build" "mockd" "--release=safe"
                      "--prefix" (string-append #$output "/libexec")))))))
    (inputs (list asahi-pipewire glibc))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "PipeWire sink that feeds the beatdropd speaker daemon")
    (description "beatdropd-pw is a PipeWire Audio/Sink called Built-in Speakers.
It forwards what apps play, the desktop volume and mute to beatdropd over its
audio socket and keeps PipeWire's own volume at unity, since beatdropd applies
the volume inside the speaker tuning.")
    (license license:gpl2+)))

(define-public gravity-beatdrop-extract
  (let ((commit "6e4b8776141a8b0da13a537cb8ae4147824564fa")
        (revision "0"))
    (package
      (name "gravity-beatdrop-extract")
      (version (git-version "0" revision commit))
      (source (origin
                (method git-fetch)
                (uri (git-reference
                      (url "https://github.com/GravityLinux/scripts")
                      (commit commit)))
                (file-name (git-file-name name version))
                (sha256
                 (base32 "1crg4npqb06x0958fqf36a1n3iw3x2d364h3b0qfzjwgg8sk830n"))))
      (build-system copy-build-system)
      (arguments
       (list
        #:install-plan #~'(("gravity_firmware/beatdrop.py" "libexec/beatdrop/"))
        #:phases
        #~(modify-phases %standard-phases
            (add-after 'install 'wrap
              ;; The extractor is one standard-library module; run it isolated
              ;; (-I) so no user site-packages or PYTHONPATH reach it.
              (lambda _
                (let ((bin (string-append #$output "/bin"))
                      (py (string-append #$output "/libexec/beatdrop/beatdrop.py")))
                  (mkdir-p bin)
                  (call-with-output-file (string-append bin "/gravity-beatdrop-extract")
                    (lambda (port)
                      (format port "#!~a/bin/python3 -I~%import runpy~%runpy.run_path(~s, run_name=\"__main__\")~%"
                              #$(this-package-input "python") py)))
                  (chmod (string-append bin "/gravity-beatdrop-extract") #o755)))))))
      (inputs (list python))
      (home-page "https://github.com/GravityLinux/scripts")
      (synopsis "Extract and compile Apple speaker tunings for beatdropd")
      (description "gravity-beatdrop-extract finds this Mac's speaker tuning in
an extracted firmware archive, a mounted macOS volume or Apple's public OTA
CDN (HTTP range requests of a few megabytes) and compiles it into the
AID<n>.json file beatdropd loads, checked against an embedded SHA-256.")
      (license license:gpl2+))))
