(define-module (engstrand packages beatdrop)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (engstrand asahi sound)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (gnu packages base)
  #:use-module (gnu packages python)
  #:use-module (guix build-system cargo)
  #:use-module (guix build-system copy)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages))

(define-public beatdropd
  (let ((commit (pin 'beatdropd 'commit))
        (revision "0"))
    (package
      (name "beatdropd")
      (version (git-version (pin 'beatdropd 'version) revision commit))
      (source (origin
                (method git-fetch)
                (uri (git-reference
                      (url "https://github.com/GravityLinux/beatdropd")
                      (commit commit)))
                (file-name (git-file-name name version))
                (sha256
                 (base32 (pin 'beatdropd 'hash)))
                (patches (list (package-asset "modules/engstrand/packages/patches/beatdropd-max-coil-c.patch")))))
      (build-system cargo-build-system)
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

(define-public beatdropd-pw
  (package
    (name "beatdropd-pw")
    (version "0.1.0")
    (source (repo-zig-source "desktop/build/beatdrop/pw" "beatdropd-pw-checkout"))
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
      #~(modify-phases #$(zig-warm-cache-phases)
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
  (let ((commit (pin 'gravity-beatdrop-extract 'commit))
        (revision "0"))
    (package
      (name "gravity-beatdrop-extract")
      (version (git-version (pin 'gravity-beatdrop-extract 'version) revision commit))
      (source (origin
                (method git-fetch)
                (uri (git-reference
                      (url "https://github.com/GravityLinux/scripts")
                      (commit commit)))
                (file-name (git-file-name name version))
                (sha256
                 (base32 (pin 'gravity-beatdrop-extract 'hash)))))
      (build-system copy-build-system)
      (arguments
       (list
        #:install-plan #~'(("gravity_firmware/beatdrop.py" "libexec/beatdrop/"))
        #:phases
        #~(modify-phases %standard-phases
            (add-after 'install 'wrap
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
