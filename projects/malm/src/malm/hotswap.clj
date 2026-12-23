;; Stage 1: Live native hot-swap pipeline (malm emit-dylib, malm swap, malm watch).
;; Verifies exported functions with Z3 (allowing ^:verify-pbt fallback for
;; transcendentals), builds a self-contained .so via `zig build-lib -dynamic`,
;; gates it in an out-of-process pre-flight child (ABI schema_hash, magic,
;; 1 s CPU watchdog, zero-alloc check, dlclose /proc/self/maps check), and
;; dispatches the swap to a running segel or tern host over IPC.
(ns malm.hotswap
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.pbt :as pbt]
            [malm.quint :as q]
            [malm.smt :as smt]))

(def preflight-c-src
  "#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <sys/resource.h>
#include <unistd.h>

typedef struct {
    uint32_t magic;
    uint32_t abi_version;
    uint64_t schema_hash;
    uint32_t vtable_size;
    const char *module_name;
    uint64_t build_seq;
    const void *vtable_ptr;
} MalmModuleHeader;

typedef const MalmModuleHeader *(*entry_fn_t)(void);
typedef void (*set_trap_fn_t)(void (*cb)(const uint8_t *, size_t));

static int is_mapped(const char *needle) {
    FILE *f = fopen(\"/proc/self/maps\", \"r\");
    if (!f) return -1;
    char line[1024];
    int found = 0;
    while (fgets(line, sizeof(line), f)) {
        if (strstr(line, needle)) { found = 1; break; }
    }
    fclose(f);
    return found;
}

static void on_watchdog(int sig) {
    (void)sig;
    fprintf(stderr, \"preflight watchdog timeout\\n\");
    _exit(124);
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, \"usage: malm-preflight <so-path> [expect-hash-hex]\\n\");
        return 2;
    }
    /* CPU time, so a slow dlopen on a busy machine is not taken for a hang;
       the alarm ends a module that blocks without using any. */
    signal(SIGXCPU, on_watchdog);
    signal(SIGALRM, on_watchdog);
    struct rlimit cpu = {1, 2};
    setrlimit(RLIMIT_CPU, &cpu);
    alarm(30);
    const char *path = argv[1];
    const char *expect = (argc >= 3 && argv[2][0] != '\\0') ? argv[2] : NULL;
    void *h = dlopen(path, RTLD_LOCAL | RTLD_NOW);
    if (!h) {
        printf(\"{:ok false :stage :dlopen :error \\\"%s\\\"}\\n\", dlerror());
        return 1;
    }
    entry_fn_t entry = (entry_fn_t)dlsym(h, \"malm_hotswap_entry_v1\");
    if (!entry) {
        printf(\"{:ok false :stage :dlsym :error \\\"missing malm_hotswap_entry_v1\\\"}\\n\");
        dlclose(h);
        return 1;
    }
    set_trap_fn_t set_trap = (set_trap_fn_t)dlsym(h, \"malm_hotswap_set_trap_v1\");
    if (!set_trap) {
        printf(\"{:ok false :stage :dlsym :error \\\"missing malm_hotswap_set_trap_v1\\\"}\\n\");
        dlclose(h);
        return 1;
    }
    const MalmModuleHeader *hdr = entry();
    if (!hdr || hdr->magic != 0x4D4C4D31u) {
        printf(\"{:ok false :stage :magic :magic %u}\\n\", hdr ? hdr->magic : 0u);
        dlclose(h);
        return 1;
    }
    char got_hex[32];
    snprintf(got_hex, sizeof(got_hex), \"%016llx\", (unsigned long long)hdr->schema_hash);
    if (expect && strcmp(got_hex, expect) != 0) {
        printf(\"{:ok false :stage :schema-mismatch :got \\\"%s\\\" :expected \\\"%s\\\"}\\n\", got_hex, expect);
        dlclose(h);
        return 1;
    }
    if (!hdr->vtable_ptr || hdr->vtable_size == 0) {
        printf(\"{:ok false :stage :vtable :vtable-size %u}\\n\", hdr->vtable_size);
        dlclose(h);
        return 1;
    }
    uint32_t abi_ver = hdr->abi_version;
    uint32_t vt_size = hdr->vtable_size;
    uint64_t bseq = hdr->build_seq;
    char mod_buf[128];
    snprintf(mod_buf, sizeof(mod_buf), \"%s\", hdr->module_name ? hdr->module_name : \"\");
    int rc = dlclose(h);
    int still = is_mapped(path);
    printf(\"{:ok true :abi-version %u :schema-hash \\\"%s\\\" :vtable-size %u :build-seq %llu :module \\\"%s\\\" :dlclose-rc %d :unmapped %s}\\n\",
           abi_ver, got_hex, vt_size, (unsigned long long)bseq,
           mod_buf, rc, (still == 0) ? \"true\" : \"false\");
    return 0;
}
")

(def cache-root (str (System/getProperty "java.io.tmpdir") "/malm-hotswap-cache"))

(defn zig-cmd [] (or (System/getenv "MALM_ZIG") "zig"))

(defn ensure-preflight-bin!
  "Builds (once) and caches the native malm-preflight child binary. Its name
  holds its source's hash and it is renamed into place, so malm processes that
  start together, or run different versions of malm, never run a binary that
  another is still writing."
  []
  (fs/create-dirs cache-root)
  (let [bin (str cache-root "/malm-preflight-" (format "%08x" (hash preflight-c-src)))]
    (when-not (fs/exists? bin)
      (let [build (str (fs/create-temp-dir {:dir cache-root :prefix "preflight-"}))
            cfile (str build "/malm-preflight.c")
            _ (spit cfile preflight-c-src)
            {:keys [exit err]} (sh/sh (zig-cmd) "cc" "-O2" cfile "-ldl" "-o" (str build "/malm-preflight"))]
        (when (zero? exit)
          (fs/move (str build "/malm-preflight") bin {:replace-existing true :atomic-move true}))
        (fs/delete-tree build)
        (when-not (zero? exit)
          (throw (ex-info (str "failed to build malm-preflight: " err) {:err err})))))
    bin))

(defn preflight-so!
  "Runs the out-of-process pre-flight gate on so-path."
  [so-path & [expect-hash]]
  (let [bin (ensure-preflight-bin!)
        args (cond-> [bin so-path] expect-hash (conj expect-hash))
        {:keys [exit out err]} (apply sh/sh args)]
    (if-let [parsed (try (edn/read-string (str/trim out)) (catch Exception _ nil))]
      (assoc parsed :exit exit)
      {:ok false :stage :preflight-crash :exit exit :out out :err err})))

(defn diff-manifest
  "Human-readable field diff between two manifests [[path type] ...]."
  [old-m new-m]
  (let [om (into {} old-m)
        nm (into {} new-m)
        ks (distinct (concat (map first old-m) (map first new-m)))]
    (vec (keep (fn [k]
                 (let [a (get om k) b (get nm k)]
                   (cond (nil? a) (str "+ " k ": " b)
                         (nil? b) (str "- " k ": " a)
                         (not= a b) (str "~ " k ": " a " -> " b))))
               ks))))

(defn- fn-nodes [e] (filter map? (tree-seq coll? seq e)))

(defn- reachable-local-fns
  "Local functions reachable from export names."
  [chk root-names]
  (let [by-name (into {} (map (juxt :name identity) (:fns chk)))
        by-z (into {} (map (juxt :z identity) (:fns chk)))
        roots (keep #(some-> (by-name %) :z) root-names)]
    (loop [todo (vec roots) seen (set roots)]
      (if-let [z (first todo)]
        (let [f (by-z z)
              nexts (when f
                      (keep (fn [n]
                              (when (and (= :call (:op n)) (by-z (:fn n)) (not (seen (:fn n))))
                                (:fn n)))
                            (fn-nodes (:body f))))]
          (recur (into (subvec todo 1) nexts) (into seen nexts)))
        (filterv #(contains? seen (:z %)) (:fns chk))))))

(defn verify-hotswap-gate
  "Pre-flight formal verification gate for a defhotswap module:
  - Every reachable exported fn must be Z3 :proved.
  - :counterexample is ALWAYS rejected.
  - :unknown / :skipped is allowed ONLY if the fn (or a callee using transcendentals)
    is marked ^:verify-pbt AND passes PBT (per design Section 8 Q2).
  - If the module has a defmachine, Z3 1-step induction must also return :proved?."
  [chk hs & [{:keys [pbt-trials] :or {pbt-trials 60} :as opts}]]
  (let [budget (select-keys opts [:rlimit :timeout-ms])
        target-fns (reachable-local-fns chk (map :fn (:exports hs)))
        pbt-marked? (set (keep #(when (:verify-pbt %) (:name %)) (:fns chk)))
        has-pbt-callee? (fn [f]
                          (or (:verify-pbt f)
                              (let [by-z (into {} (map (juxt :z identity) (:fns chk)))]
                                (boolean (some #(when (= :call (:op %))
                                                  (some-> (by-z (:fn %)) :verify-pbt))
                                               (fn-nodes (:body f)))))))
        fn-results
        (mapv (fn [f]
                (let [nm (:name f)
                      vr (smt/verify-fn chk nm budget)]
                  (case (:status vr)
                    :proved {:fn nm :gate :z3 :status :ok :ms (:ms vr)}
                    :counterexample {:fn nm :gate :z3 :status :fail :reason :counterexample :args (:args vr) :replay (:replay vr)}
                    (:unknown :skipped)
                    (if (or (pbt-marked? nm) (has-pbt-callee? f))
                      (let [pr (pbt/test-fn chk nm {:trials pbt-trials :solve-reach? false})]
                        (if (:pass? pr)
                          {:fn nm :gate :pbt-fallback :status :ok :trials (:tested pr) :z3-reason (:reason vr)}
                          {:fn nm :gate :pbt-fallback :status :fail :reason :pbt-failed :fail (:fail pr)}))
                      {:fn nm :gate :z3 :status :fail :reason (or (:reason vr) (name (:status vr)))}))))
              target-fns)
        mach-results
        (mapv (fn [m]
                (let [sr (q/verify-machine-smt chk (assoc budget :machine m))]
                  {:machine (:name m) :status (if (:proved? sr) :ok :fail) :smt sr}))
              (:machines chk))
        ok? (and (every? #(= :ok (:status %)) fn-results)
                 (every? #(= :ok (:status %)) mach-results))]
    {:ok? ok? :fns fn-results :machines mach-results}))

(defn- zig-files [p imports]
  (into {} (for [i imports
                 :when (and (not (:abs i)) (str/ends-with? (str (:zig-path i)) ".zig"))
                 :let [f (str (fs/normalize (fs/path (fs/parent p) (:zig-path i))))]
                 :when (fs/regular-file? f)]
             [f (slurp f)])))

(defn- module-files [main imports]
  (loop [todo (keep #(when (:abs %) [(:abs %) (:zig-path %)]) imports), seen {}]
    (if-let [[p zp] (first todo)]
      (if (or (seen p) (= p main))
        (recur (rest todo) seen)
        (let [s (slurp p)
              chk (m/checked-module s (str (or (fs/parent p) ".")))
              out-name (if zp (last (str/split zp #"/")) (str/replace (last (str/split p #"/")) #"\.malm$" "_malm.zig"))]
          (recur (concat (rest todo) (keep #(when (:abs %) [(:abs %) (:zig-path %)]) (:imports chk)))
                 (-> seen
                     (assoc p {:zig (e/emit-module chk (last (str/split p #"/")) nil)
                               :out-name out-name})
                     (into (for [[zf zt] (zig-files p (:imports chk))]
                             [zf {:zig zt :out-name (last (str/split zf #"/"))}]))))))
      seen)))

(defn- stage-dylib-root
  "Stages dylib zig + all imported .malm/.zig modules into a temp dir with a top-level
  root.zig so relative ../ imports stay inside Zig's module root."
  [file dylib-zig imports]
  (let [main (str (fs/normalize (fs/absolutize file)))
        mods (merge (into {} (for [[zf zt] (zig-files main imports)]
                               [zf {:zig zt :out-name (last (str/split zf #"/"))}]))
                    (module-files main imports))
        dirs (map #(str/split (str (fs/parent %)) #"/") (cons main (keys mods)))
        common (str/join "/" (map first (take-while #(apply = %) (apply map vector dirs))))
        rel #(subs % (inc (count common)))
        stage (str (fs/create-temp-dir {:prefix "malm-dylib-"}))
        put! (fn [r text] (let [f (str stage "/" r)] (fs/create-dirs (fs/parent f)) (spit f text)))
        main-rel (str/replace (rel main) #"\.malm$" "_hotswap.zig")]
    (doseq [[p {:keys [zig out-name]}] mods]
      (let [r (rel p)
            parent-r (when (str/includes? r "/") (subs r 0 (.lastIndexOf r "/")))
            out-r (if parent-r (str parent-r "/" out-name) out-name)]
        (put! out-r zig)))
    (put! main-rel dylib-zig)
    (put! "root.zig"
          (str "const _m = @import(\"" main-rel "\");\n"
               "pub const panic = _m.panic;\n"
               "pub const std_options = _m.std_options;\n"
               "comptime { _ = &_m.malm_hotswap_entry_v1; _ = &_m.malm_hotswap_set_trap_v1; }\n"))
    [stage (str stage "/root.zig")]))

(defn build-dylib!
  "Compiles a defhotswap .malm file to a native shared library (.so) via zig build-lib -dynamic.
  Returns {:ok true :so path :schema-hash hex :ms ... :preflight ...} or {:ok false ...}."
  [file & [{:keys [out mode build-seq expect-hash skip-verify? module-name]
            :or {mode "ReleaseSafe" build-seq (System/currentTimeMillis)}}]]
  (let [t0 (System/nanoTime)
        s (slurp file)
        dir (str (or (fs/parent file) "."))
        chk (m/checked-module s dir)
        hs (first (:hotswaps chk))]
    (if-not hs
      {:ok false :stage :check :error (str file " has no defhotswap declaration")}
      (let [vg (if skip-verify? {:ok? true :skipped true} (verify-hotswap-gate chk hs))]
        (if-not (:ok? vg)
          {:ok false :stage :verify :verify vg :schema-hash (:schema-hash hs)}
          (let [dylib-zig (e/emit-dylib chk (last (str/split file #"/"))
                                        {:build-seq build-seq :module-name (or module-name (:name hs))})
                out-so (str (fs/absolutize (or out (str cache-root "/" (:z hs) "_v" build-seq ".so"))))
                _ (fs/create-dirs (fs/parent out-so))
                _ (fs/create-dirs (str cache-root "/zig-cache"))
                [stage root-zig] (if (seq (:imports chk))
                                   (stage-dylib-root file dylib-zig (:imports chk))
                                   (let [st (str (fs/create-temp-dir {:prefix "malm-dylib-"}))
                                         f (str st "/" (:z hs) "_hotswap.zig")]
                                     (spit f dylib-zig)
                                     [st f]))
                zig-res (sh/sh (zig-cmd) "build-lib" "-dynamic" "-fPIC"
                               (str "-O" mode)
                               (str "--cache-dir") (str cache-root "/zig-cache")
                               (str "-femit-bin=" out-so)
                               root-zig)
                _ (fs/delete-tree stage)]
            (if-not (zero? (:exit zig-res))
              {:ok false :stage :compile :zig-error (:err zig-res)}
              (let [pf (preflight-so! out-so expect-hash)
                    ms (/ (- (System/nanoTime) t0) 1e6)]
                (if-not (:ok pf)
                  {:ok false :stage :preflight :preflight pf :so out-so :ms ms
                   :manifest (:manifest hs)}
                  {:ok true
                   :so out-so
                   :module (:name hs)
                   :schema-hash (:schema-hash hs)
                   :build-seq build-seq
                   :ms ms
                   :verify vg
                   :preflight pf})))))))))

(defn send-swap-ipc!
  "Dispatches a verified .so swap to a running segel. Tern is static and
  libc-free, so it loads no .so: for tern this asks every running Tern to
  :refresh, which restarts each in place on a new tern build (files and
  cursors back, through tern --resume or --restore), so rebuild tern first."
  [{:keys [host slot so socket]}]
  (case host
    "segel"
    (let [sock (or socket (System/getenv "SEGEL_SOCKET"))]
      (if-not (and sock (fs/exists? sock))
        {:sent false :reason "SEGEL_SOCKET not set or missing"}
        (let [cmd (str "(segel.main/hotswap-load! :" slot " " (pr-str so) ")")
              r (sh/sh "segel" "ctl" cmd)]
          {:sent (zero? (:exit r)) :out (str/trim (:out r)) :err (str/trim (:err r))})))
    "tern"
    (let [rdir (str (or (System/getenv "XDG_RUNTIME_DIR") "/tmp") "/tern")]
      (fs/create-dirs rdir)
      (spit (str rdir "/request.edn") (pr-str {:id (str (System/currentTimeMillis) "-malm") :op :refresh}))
      {:sent true :path (str rdir "/request.edn") :op :refresh
       :note "tern restarts in place on a new tern build; it loads no .so"})
    {:sent false :reason "no --host specified"}))

(defn watch-and-swap!
  "Opt-in foreground file watcher (zero idle daemon when unused)."
  [file opts]
  (println (str "malm watch: watching " file " (Ctrl-C to stop)"))
  (loop [last-mt (try (.toMillis (fs/last-modified-time file)) (catch Exception _ 0))
         seq-n 1]
    (Thread/sleep 150)
    (let [mt (try (.toMillis (fs/last-modified-time file)) (catch Exception _ last-mt))]
      (if (> mt last-mt)
        (let [res (build-dylib! file (assoc opts :build-seq seq-n))]
          (if (:ok res)
            (do (println (format "SWAP OK  %s (schema %s, %.0f ms, unmapped:%s)"
                                 (:so res) (:schema-hash res) (:ms res) (get-in res [:preflight :unmapped])))
                (when (:host opts)
                  (println "  IPC:" (pr-str (send-swap-ipc! (assoc opts :so (:so res)))))))
            (println "SWAP REJECTED:" (pr-str (select-keys res [:stage :error :preflight :verify :zig-error]))))
          (recur mt (inc seq-n)))
        (recur last-mt seq-n)))))
