(define-module (engstrand packages bazel)
  #:use-module (engstrand packages pins)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages elf)
  #:use-module (gnu packages gcc)
  #:use-module (gnu packages java)
  #:use-module (guix build-system copy)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:)
  #:export (bazel bazel-remote))

(define-public bazel
  (package
    (name "bazel")
    (version (pin 'bazel 'version))
    (source
     (origin
       (method url-fetch)
       (uri (string-append "https://github.com/bazelbuild/bazel/releases/download/"
                           version "/bazel_nojdk-" version "-linux-arm64"))
       (sha256 (base32 (pin 'bazel 'hash)))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list patchelf unzip zip))
    (inputs (list bash-minimal glibc `(,gcc "lib") `(,openjdk "jdk")))
    (arguments
     (list
      #:modules '((guix build copy-build-system)
                  (guix build utils)
                  (ice-9 popen)
                  (ice-9 textual-ports)
                  (rnrs bytevectors)
                  (rnrs io ports))
      #:install-plan #~'()
      #:validate-runpath? #f
      #:phases
      #~(modify-phases %standard-phases
          (replace 'unpack
            (lambda* (#:key source #:allow-other-keys)
              (copy-file source "bazel-nojdk")))
          (delete 'strip)
          (replace 'install
            (lambda* (#:key inputs #:allow-other-keys)
              (let* ((ld #$(file-append glibc "/lib/ld-linux-aarch64.so.1"))
                     (rpath (string-append #$(file-append glibc "/lib") ":"
                                           #$gcc:lib "/lib"))
                     (patchelf-bin #$(file-append patchelf "/bin/patchelf"))
                     (unzip-bin #$(file-append unzip "/bin/unzip"))
                     (zip-bin #$(file-append zip "/bin/zip"))
                     (jdk #$openjdk:jdk)
                     (libexec (string-append #$output "/libexec/bazel"))
                     (real (string-append libexec "/bazel-real"))
                     (bin (string-append #$output "/bin"))
                     (wrapper (string-append bin "/bazel"))
                     ;; 1980-01-01, the earliest time a ZIP entry can hold.
                     (zip-epoch 315532800)
                     ;; Bazel appends a ZIP payload immediately after the ELF64 section
                     ;; header table (e_shoff + e_shentsize * e_shnum).
                     (elf-end
                      (call-with-input-file "bazel-nojdk"
                        (lambda (port)
                          (let ((hdr (get-bytevector-n port 64)))
                            (let ((shoff (bytevector-u64-ref hdr 40 (endianness little)))
                                  (shentsize (bytevector-u16-ref hdr 58 (endianness little)))
                                  (shnum (bytevector-u16-ref hdr 60 (endianness little))))
                              (+ shoff (* shentsize shnum)))))
                        #:binary #t)))
                ;; 1. Extract the ELF client stub and patch its interpreter only
                ;; (--set-rpath on the client ELF segfaults on 16 KiB M1 pages).
                (call-with-input-file "bazel-nojdk"
                  (lambda (in)
                    (call-with-output-file "client.elf"
                      (lambda (out)
                        (put-bytevector out (get-bytevector-n in elf-end)))
                      #:binary #t))
                  #:binary #t)
                (chmod "client.elf" #o755)
                (invoke patchelf-bin "--page-size" "65536"
                        "--set-interpreter" ld "client.elf")

                ;; 2. Unpack appended install_base ZIP and patch embedded native tools.
                (mkdir-p "payload")
                ;; unzip exits 1 on warning ("extra bytes at beginning of zipfile").
                (let ((st (status:exit-val (system* unzip-bin "-q" "bazel-nojdk" "-d" "payload"))))
                  (unless (or (= st 0) (= st 1))
                    (error "unzip bazel-nojdk failed with status" st)))
                (for-each
                 (lambda (rel)
                   (let ((f (string-append "payload/" rel)))
                     (when (file-exists? f)
                       (chmod f #o755)
                       (invoke patchelf-bin "--page-size" "65536"
                               "--set-interpreter" ld "--set-rpath" rpath f))))
                 '("daemonize"
                   "linux-sandbox"
                   "process-wrapper"
                   "embedded_tools/tools/zip/zipper/zipper"
                   "embedded_tools/tools/cpp/modules_tools/aggregate-ddi"
                   "embedded_tools/tools/cpp/modules_tools/generate-modmap"))
                (let ((prof "payload/libcpu_profiler.so"))
                  (when (file-exists? prof)
                    (chmod prof #o755)
                    (invoke patchelf-bin "--page-size" "65536"
                            "--set-rpath" rpath prof)))

                ;; 3. Re-zip payload with install_base_key LAST (Bazel's extractor
                ;; stops at install_base_key) and no directory entries (-D).
                ;; Set install_base_key to the 32-hex MD5 of the patched payload
                ;; so Bazel's ServerDirectories validates it and each patched
                ;; Guix build extracts into its own install base.
                ;; Bazel's client runs the first entry as the server jar, and
                ;; readdir order differs between file systems, so zip a sorted
                ;; list: A-server.jar is named to sort first.
                (with-directory-excursion "payload"
                  (delete-file "install_base_key")
                  (let ((files (find-files ".")))
                    (for-each (lambda (f) (utime f zip-epoch zip-epoch 0 0)) files)
                    (apply invoke zip-bin "-q" "-X" "-D" "-0" "../payload.zip" files))
                  (let* ((p (open-pipe* OPEN_READ "md5sum" "../payload.zip"))
                         (line (get-line p)))
                    (close-pipe p)
                    (call-with-output-file "install_base_key"
                      (lambda (port)
                        (display (substring line 0 32) port))))
                  (utime "install_base_key" zip-epoch zip-epoch 0 0)
                  (invoke zip-bin "-q" "-X" "-0" "../payload.zip" "install_base_key"))
                (mkdir-p libexec)
                (call-with-output-file real
                  (lambda (out)
                    (for-each
                     (lambda (part)
                       (call-with-input-file part
                         (lambda (in)
                           (let loop ()
                             (let ((chunk (get-bytevector-n in 65536)))
                               (unless (eof-object? chunk)
                                 (put-bytevector out chunk)
                                 (loop)))))
                         #:binary #t))
                     '("client.elf" "payload.zip")))
                  #:binary #t)
                (invoke zip-bin "-q" "-A" real)
                (chmod real #o555)

                ;; 4. Wrap with Guix's OpenJDK and client-side library path.
                (mkdir-p bin)
                (call-with-output-file wrapper
                  (lambda (port)
                    (format port "#!~a
install_base_key=~a
export LD_LIBRARY_PATH=\"~a${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}\"
case \"${1:-}\" in
  --version|--help|-h)
    exec ~a \"$@\"
    ;;
  *)
    # desktop/bin/bazel-aot reads install_base_key above and trains this cache.
    aot_cache=\"${XDG_CACHE_HOME:-$HOME/.cache}/bazel-aot/$install_base_key.aot\"
    if [ -n \"${BAZEL_AOT_OUTPUT:-}\" ]; then
      set -- \"--host_jvm_args=-XX:AOTCacheOutput=$BAZEL_AOT_OUTPUT\" \"$@\"
    elif [ \"${BAZEL_NO_AOT:-}\" != 1 ] && [ -r \"$aot_cache\" ]; then
      # auto: a cache the JVM rejects costs only the speedup; =on would abort.
      set -- \"--host_jvm_args=-XX:AOTCache=$aot_cache\" --host_jvm_args=-XX:AOTMode=auto \"$@\"
    fi
    exec ~a --server_javabase=~a --host_jvm_args=--enable-native-access=ALL-UNNAMED \"$@\"
    ;;
esac
"
                            #$(file-append bash-minimal "/bin/sh")
                            (call-with-input-file "payload/install_base_key" get-line)
                            rpath real real jdk)))
                (chmod wrapper #o555)
                (invoke wrapper "--version")))))))
    (synopsis "Fast, scalable, multi-language and extensible build system")
    (description "Bazel builds and tests software of any size quickly and
reliably across languages.  This package installs the upstream ARM64 no-JDK
release patched for Guix and paired with Guix's OpenJDK.")
    (home-page "https://bazel.build")
    (license license:asl2.0)))

(define-public bazel-remote
  (package
    (name "bazel-remote")
    (version (pin 'bazel-remote 'version))
    (source
     (origin
       (method url-fetch)
       (uri (string-append "https://github.com/buchgr/bazel-remote/releases/download/v"
                           version "/bazel-remote-" version "-linux-arm64"))
       (sha256 (base32 (pin 'bazel-remote 'hash)))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list
      #:install-plan #~'(("bazel-remote" "bin/bazel-remote"))
      #:phases
      #~(modify-phases %standard-phases
          (replace 'unpack
            (lambda* (#:key source #:allow-other-keys)
              (copy-file source "bazel-remote")
              (chmod "bazel-remote" #o555)))
          (delete 'strip)
          (add-after 'install 'check-binary
            (lambda _
              (invoke (string-append #$output "/bin/bazel-remote") "--help"))))))
    (synopsis "Remote HTTP/gRPC build cache for Bazel and REAPI clients")
    (description "bazel-remote is a remote build cache implementing the Bazel
HTTP and Remote Execution API v2 gRPC caching protocols with zstd storage and
LRU disk eviction.  This package installs the static ARM64 Linux binary.")
    (home-page "https://github.com/buchgr/bazel-remote")
    (license license:asl2.0)))
