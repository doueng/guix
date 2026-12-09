;; Performance tools for the Zig projects (T394, docs/zig-perf-tooling.html):
;; poop fixed for the M1's two PMUs, samply, Tracy 0.15's headless tools to
;; match ztracy's client, and ztracy and zprof as Zig packages for
;; zig-build-system. manifests/zig-perf.scm gathers them with what Guix
;; already packages.
(define-module (engstrand packages zig-perf)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages release-binary)
  #:use-module (engstrand packages zig)
  #:use-module (gnu packages)
  #:use-module (gnu packages cmake)
  #:use-module (gnu packages pkg-config)
  #:use-module (gnu packages zig)
  #:use-module ((gnu packages zig-xyz) #:prefix guix:)
  #:use-module (guix build-system gnu)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; Guix's poop 0.5.0 panics here: it opens generic hardware events, which
;; on the M1 count only on one cluster's PMU, and dies on the cache events
;; the M1 lacks. Upstream's latest (Zig 0.16) with a patch that names the
;; PMU of the core poop runs on and reads a missing counter as 0.
(define-public poop
  (let ((commit "e1a802d19a4b8267e2fa79c3ede15c09357b31c9")
        (revision "0"))
    (package
      (inherit guix:poop)
      (version (git-version "0.5.0" revision commit))
      (source
       (origin
         (method git-fetch)
         (uri (git-reference
               (url "https://github.com/andrewrk/poop")
               (commit commit)))
         (file-name (git-file-name "poop" version))
         (sha256 (base32 "1c06vb6xgm3hqqjkdh1jn3chyvxy5vdlnapym9yz9b0mmrw6wgvi"))
         (patches (list (local-file (string-append %repo-dir "/modules/engstrand/packages/patches/poop-hybrid-pmu.patch"))))))
      (arguments
       (list #:zig zig-0.16
             #:install-source? #f
             #:tests? #f
             #:zig-release-type "safe")))))

;; samply's own aarch64 release (cargo-dist): a sampling profiler that
;; records with perf_event_open and opens the Firefox Profiler on the result.
(define-public samply
  (release-binary
   #:name "samply"
   #:version "0.13.1"
   #:uri "https://github.com/mstange/samply/releases/download/samply-v0.13.1/samply-aarch64-unknown-linux-gnu.tar.xz"
   #:hash "0sm01qw81xd93qyvnadwvhv9811mph24izxpfn3icc18nri52ima"
   #:install-plan '(("samply-aarch64-unknown-linux-gnu/samply" "bin/"))
   #:dynamic '("bin/samply")
   #:synopsis "Sampling profiler that shows its profiles in the Firefox Profiler"
   #:home-page "https://github.com/mstange/samply"
   #:license (list license:expat license:asl2.0)))

(define (github-source repo tag hash)
  (origin
    (method git-fetch)
    (uri (git-reference (url (string-append "https://github.com/" repo)) (commit tag)))
    (file-name (git-file-name (basename repo) tag))
    (sha256 (base32 hash))))

;; The sources Tracy's CPM would download for its tools.
(define %tracy-capstone
  (github-source "capstone-engine/capstone" "6.0.0-Alpha11"
                 "08sjjczqr5y1y3zjxqdr7n110lkbjqjpmqyzzrvr1k714209262a"))
(define %tracy-zstd
  (github-source "facebook/zstd" "v1.5.7"
                 "13jbpfhx3as4494k2x9fci1c54mrrij74mn70wrzlxbj7whmdldl"))
(define %tracy-ppqsort
  (github-source "GabTux/PPQSort" "v1.0.6"
                 "0h3py4g3d4vwk6k4w79nnq7cbhpr06hmazy90fyd0xq6cjkkw0qy"))
(define %tracy-json
  (github-source "nlohmann/json" "v3.12.0"
                 "09nqq56ighr3lghhn3fs399lkllghz717j0xyp87x0giw86ayh3h"))

;; Tracy 0.15's command-line tools: tracy-capture records a client's zones
;; to a .tracy file, tracy-csvexport prints every zone's count and times,
;; tracy-update converts older captures. They match ztracy's client (0.15);
;; Guix's tracy 0.10 cannot read it. The viewer is the GUI or the web build.
;; The sources CPM would download are inputs instead.
(define-public tracy-tools
  (package
    (name "tracy-tools")
    (version "0.15.0")
    (source (github-source "wolfpld/tracy" "v0.15.0"
                           "0wampspxz8dr1ql887sxzcyqqq287gg8rgl2hicglhyd0pbp0f97"))
    (build-system gnu-build-system)
    (native-inputs (list cmake-minimal pkg-config))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (add-before 'build 'fixed-git-ref
            ;; Two targets race its custom command, which appends to
            ;; GitRef.hpp twice; write the header once instead.
            (lambda _
              (call-with-output-file "cmake/GitRef.cmake"
                (lambda (port)
                  (display "function(add_git_ref target)
  file(WRITE ${CMAKE_CURRENT_BINARY_DIR}/GitRef.hpp \"#pragma once\\nnamespace tracy { static inline const char* GitRef = \\\"v0.15.0\\\"; }\\n\")
  target_include_directories(${target} PRIVATE ${CMAKE_CURRENT_BINARY_DIR})
endfunction()
" port)))))
          (replace 'build
            (lambda* (#:key parallel-build? #:allow-other-keys)
              (define top (getcwd))
              ;; Fresh copies per tool: CPM patches PPQSort in place.
              (define (src tool name origin)
                (let ((dir (string-append top "/deps-" tool "/" name)))
                  (copy-recursively origin dir)
                  (for-each make-file-writable (find-files dir "." #:directories? #t))
                  dir))
              (for-each
               (lambda (tool)
                 (let ((capstone (src tool "capstone" #$%tracy-capstone))
                       (zstd (src tool "zstd" #$%tracy-zstd))
                       (ppqsort (src tool "PPQSort" #$%tracy-ppqsort))
                       (json (src tool "json" #$%tracy-json)))
                   ;; PPQSort is headers; its CMakeLists downloads CPM and
                   ;; PackageProject.cmake to install them, so a plain target.
                   (call-with-output-file (string-append ppqsort "/CMakeLists.txt")
                     (lambda (port)
                       (display "cmake_minimum_required(VERSION 3.14)
project(PPQSort VERSION 1.0.6 LANGUAGES CXX)
find_package(Threads REQUIRED)
add_library(PPQSort INTERFACE)
add_library(PPQSort::PPQSort ALIAS PPQSort)
target_include_directories(PPQSort INTERFACE ${PROJECT_SOURCE_DIR}/include)
target_link_libraries(PPQSort INTERFACE Threads::Threads)
" port)))
                   (invoke "cmake" "-S" tool "-B" (string-append "build-" tool)
                           "-DCMAKE_BUILD_TYPE=Release"
                           "-DNO_ISA_EXTENSIONS=ON" "-DNO_LTO=ON" "-DNO_CCACHE=ON"
                           "-DNO_MOLD_LINKER=ON"
                           ;; No checkout to name: GitRef.hpp says unknown.
                           "-DCMAKE_DISABLE_FIND_PACKAGE_Git=TRUE"
                           "-DCPM_USE_LOCAL_PACKAGES=OFF"
                           (string-append "-DCPM_capstone_SOURCE=" capstone)
                           (string-append "-DCPM_zstd_SOURCE=" zstd)
                           (string-append "-DCPM_PPQSort_SOURCE=" ppqsort)
                           (string-append "-DCPM_json_SOURCE=" json))
                   (invoke "cmake" "--build" (string-append "build-" tool)
                           "-j" (if parallel-build? (number->string (parallel-job-count)) "1"))))
               '("capture" "csvexport" "update"))))
          (replace 'install
            (lambda _
              (for-each
               (lambda (tool)
                 (install-file (string-append "build-" tool "/tracy-" tool)
                               (string-append #$output "/bin")))
               '("capture" "csvexport" "update")))))))
    (home-page "https://github.com/wolfpld/tracy")
    (synopsis "Tracy profiler's capture, CSV export and update tools")
    (description "tracy-capture connects to a program built with the Tracy
client and saves its zones, frames, plots and allocations to a file;
tracy-csvexport prints a capture's zone statistics as CSV; tracy-update
converts a capture from an older Tracy.")
    (license license:bsd-3)))

;; Zig packages, installed under src/zig/ where zig-build-system's
;; unpack-dependencies finds them (GUIX_ZIG_PACKAGE_PATH). Nothing is
;; built: the consumer compiles them.
(define (zig-source-package name version source synopsis home-page)
  (package
    (name name)
    (version version)
    (source source)
    (build-system zig-build-system)
    (arguments
     (list #:zig zig-0.17
           #:skip-build? #t
           #:tests? #f
           #:install-source? #t))
    (supported-systems '("aarch64-linux"))
    (home-page home-page)
    (synopsis synopsis)
    (description synopsis)
    (license license:expat)))

;; Tracy's client (0.15) and Zig bindings; virke's trace module uses it
;; with -Dtracy=true.
(define-public zig-ztracy
  (let ((commit "bdfdda4a26efa0313b2a946ea6e20b17ca662610"))
    (zig-source-package
     "ztracy" (git-version "0.14.0" "0" commit)
     (origin
       (method git-fetch)
       (uri (git-reference (url "https://github.com/zig-gamedev/ztracy") (commit commit)))
       (file-name (git-file-name "ztracy" commit))
       (sha256 (base32 "0qxf2q4bsmxxs2fg4ffvzya22s023bkq58ir9fg3xbdmxx951c9a")))
     "Tracy profiler client with Zig bindings"
     "https://github.com/zig-gamedev/ztracy")))

;; An allocator profiler: per-allocator counts, leaks and logging.
(define-public zig-zprof
  (zig-source-package
   "zprof" "5.0.0"
   (github-source "andrvv/zprof" "v5.0.0"
                  "0c7wzhlgbbxk4ag8wbi0z9v8rvfcsdzrq4yd8qwqfjs7b4701l0m")
   "Allocator profiler for Zig"
   "https://github.com/andrvv/zprof"))
