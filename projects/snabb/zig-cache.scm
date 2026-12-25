(use-modules (guix packages)
             (guix gexp)
             (guix build-system zig)
             ((guix licenses) #:prefix license:))

(let ((zig (primitive-load (string-append (dirname (current-filename)) "/zig.scm"))))
  (package
    (name "zig-runner-cache")
    (version (package-version zig))
    (source #f)
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig
      #:skip-build? #t
      #:tests? #f
      #:install-source? #f
      #:phases
      #~(modify-phases %standard-phases
          (replace 'unpack
            (lambda _
              (call-with-output-file "build.zig"
                (lambda (port)
                  (display "const std = @import(\"std\");
pub fn build(b: *std.Build) void {
    _ = b;
}
" port)))))
          (add-after 'unpack-dependencies 'compile-runners
            (lambda _
              (invoke "zig" "fetch" (getcwd))
              (unsetenv "ZIG_LIBC")
              (invoke "zig" "build" "--help")
              (when (file-exists? "/tmp/zig-cache/tmp")
                (delete-file-recursively "/tmp/zig-cache/tmp"))
              (copy-recursively "/tmp/zig-cache" #$output)))
          (delete 'strip)
          (delete 'validate-runpath))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://ziglang.org")
    (synopsis "Zig's build runner, compiled, as a Zig cache")
    (description "The global Zig cache after zig build --help in an empty
project, with Guix's glibc and with Zig's musl.")
    (license license:expat)))
