CONFIG ?= desktop/system.scm
HOME_CONFIG ?= desktop/home.scm
CHANNELS ?= channels.scm
MODULES ?= modules

GC_AGE ?= 5d
GC_KEEP ?= 5

GUIX := $(HOME)/.config/guix/current/bin/guix
BB := $(HOME)/.guix-home/profile/bin/snabb
JOBS ?=
JOBS_FLAG = $(if $(JOBS),--max-jobs=$(JOBS))
COMMON := -L "$(MODULES)"
CHECK_SHEPHERD := $(BB) desktop/build/home/check-shepherd.bb
STALE := $(BB) desktop/bin/stale
CHECKS := $(BB) desktop/build/checks/affected.bb
OBS := $(BB) desktop/bin/obs
# Not named BYGG: make would export its value over the person's BYGG=0.
LIVE = $(BB) desktop/bin/bygg $(if $(PLAIN),--plain) $(if $(VERBOSE),--verbose)
REV ?= @

.PHONY: help lint perf check test verify build switch system home status refresh reload doctor queue pull gc prebuild builder infra tailscale-acl ci ci-status bazel-test bazel-lock bazel-aot compiler-facts

help:
	@echo 'status        what runs stale after a change, why, and the command that refreshes it; ALL=1 lists every component'
	@echo 'reload        apply a new segel and Kaj build live (segel reload, kaj reload: windows, shells and scrollback stay); lists what needs a restart'
	@echo 'refresh       run every refresh that is safe unattended, then list what needs you (reboot, re-login) and what is pending'
	@echo 'doctor        one view of what needs care: stale components, Shepherd services, disk, core dumps, Worker workspaces, checks.edn drift, obs alerts, each with a fix; FIX=1 runs the safe ones'
	@echo 'queue         who holds the heavy-job slot and who waits for it, other running jobs, guix builds, guix-builder and memory; WATCH=1 refreshes live'
	@echo 'switch        build, check, and activate both system and Home only when changed (Touch ID via biogate/cap-execd, or sudo fallback / USE_SUDO=1; FORCE=1 always), link configs, then refresh'
	@echo 'system        build and activate system only when changed (Touch ID via biogate/cap-execd, or sudo fallback / USE_SUDO=1; writes ESP; FORCE=1 always), then refresh'
	@echo 'home          build, check Shepherd, and activate Home only when changed (no sudo; survives reboot; FORCE=1 always), link configs, then refresh'
	@echo 'build         build without activating: the system, or NAME=home|oilfm|pi-sci|pierre-diff-ansi|varv-web-highlights; DRY=1 shows what it would fetch, REPRO=1 uses the pinned channels'
	@echo '              (switch, system, home, build and bazel-test draw a live view on a terminal, docs/bygg.html; VERBOSE=1 scrolls the log too, PLAIN=1 turns it off)'
	@echo 'lint          fast checks for every change: Scheme compiles, scripts parse, Lisp is parinfer-stable, docs agree'
	@echo 'perf          the timing budgets make lint leaves out, since a machine loaded by other work misses them: vimium-cljs rank latency; run by hand on a quiet machine'
	@echo 'check         fast Tier 1 pre-land gate: affected Bazel --config=fast targets (+ reverse dependents), plus make lint when non-projects/ files changed'
	@echo 'test          lint, then the checks.edn checks covering files changed in REV (default @); ONLY=name[,name] picks rules by name prefix, ALL=1 every rule, LIST=1 only lists, NOCACHE=1 ignores stamps'
	@echo 'verify        test, plus the slow and live checks of the same rules'
	@echo 'pull          update the user Guix profile from $(CHANNELS)'
	@echo 'gc            delete generations older than $(GC_AGE) but the $(GC_KEEP) newest, rewrite the boot menu, then collect garbage; DRY=1 shows what it would delete and builds the menu, without sudo'
	@echo 'prebuild      push @ to the builder and build system, Home and pull there'
	@echo 'builder       the Hetzner builder: ACTION=check (default: reachable, last prebuild, nothing to build here), deploy, or create (spends money)'
	@echo 'infra         Hetzner Cloud IaC (infra/hetzner.edn): INFRA_ACTION=plan (default), apply, status, or check-sync'
	@echo 'tailscale-acl Asymmetric zero-trust Tailscale ACLs (infra/tailscale-acl.edn): TS_ACTION=status (default), check-sync, render, plan, validate, or apply'
	@echo 'ci            run full Tier 2 Bazel --config=verify remotely on guix-builder (REV=master, TARGETS=//..., CONFIG_BAZEL=verify, WAIT=1)'
	@echo 'ci-status     show guix-builder Tier 2 CI status and shared bazel-remote cache metrics'
	@echo 'bazel-test    run Bazel tests across the monorepo (TARGETS=//..., CONFIG_BAZEL=fast|verify|perf)'
	@echo 'bazel-lock    refresh guix-tools.lock.json from current /gnu/store tool paths'
	@echo 'bazel-aot     train the JDK AOT cache that speeds up cold Bazel server starts; keeps a cache that still loads, FORCE=1 retrains'
	@echo 'compiler-facts collect per-function Malm compiler facts across repo modules and publish to factd (PROJECT=segel, MODE=fast, EMIT=1)'

CHANNELS_CURRENT = pinned=$$(grep -o '(commit "[0-9a-f]*")' "$(CHANNELS)" | sort); \
	pulled=$$("$(GUIX)" describe -f channels | grep -o '(commit "[0-9a-f]*")' | sort); \
	test "$$pinned" = "$$pulled" || { echo '$(CHANNELS) differs from the pulled Guix; run make pull' >&2; exit 1; }

lint:
	$(BB) desktop/build/checks/lint.bb

perf:
	cd desktop/build/chrome/vimium-cljs && $(BB) perf

check:
	$(BB) desktop/bin/monorepo-check $(if $(LOCAL),--local,--builder-first)

test:
	@$(CHECKS) $(if $(LIST),,--run) $(if $(NOCACHE),--no-cache) $(if $(ONLY),--only "$(ONLY)") $(if $(ALL),--all) $(REV)

verify:
	@$(CHECKS) $(if $(LIST),,--run) --slow $(if $(NOCACHE),--no-cache) $(if $(ONLY),--only "$(ONLY)") $(if $(ALL),--all) $(REV)

pull:
	"$(GUIX)" pull $(JOBS_FLAG) -C "$(CHANNELS)"

SYSTEM_BUILD = $(CHANNELS_CURRENT) && \
	env HOME=/var/empty XDG_CACHE_HOME="$${XDG_CACHE_HOME:-$$HOME/.cache}" \
	  "$(GUIX)" repl -L "$(MODULES)" -- desktop/system-facts.scm && \
	out=$$(GC_FREE_SPACE_DIVISOR=$${GC_FREE_SPACE_DIVISOR:-1} \
	  $(LIVE) "$(GUIX)" system build --save-provenance $(JOBS_FLAG) $(COMMON) "$(CONFIG)") && echo "$$out"
HOME_BUILD = $(CHANNELS_CURRENT) && \
	out=$$($(LIVE) "$(GUIX)" home build $(JOBS_FLAG) $(COMMON) "$(HOME_CONFIG)") && echo "$$out" && \
	  $(CHECK_SHEPHERD) "$$out"

PI_SCI ?= $(or $(PI_SCI_DIR),$(HOME)/projects/pi-sci)
ifeq ($(wildcard $(PI_SCI)/build.bb),)
ifneq ($(filter switch home build,$(MAKECMDGOALS)),)
$(warning No pi-sci checkout at $(PI_SCI), so Pi has no SCI codemode; clone it there or set PI_SCI_DIR)
endif
PI_SCI_OUTPUTS :=
else
PI_SCI_OUTPUTS := $(PI_SCI)/dist/sci.js $(addprefix $(PI_SCI)/dist/pi-,grep.mjs find.mjs read.mjs)
PI_SCI_SOURCES := $(addprefix $(PI_SCI)/,build.bb compiler.edn deps.edn externs.js \
                    package-lock.json scripts/prepare-search.mjs) \
                  $(wildcard $(PI_SCI)/src/pi/*)

$(PI_SCI_OUTPUTS) &: $(PI_SCI_SOURCES)
	$(PI_SCI)/build.bb
endif

PIERRE_DIFF := desktop/build/pierre-diff-ansi

$(PIERRE_DIFF)/node_modules: $(PIERRE_DIFF)/package.json $(PIERRE_DIFF)/bun.lock
	cd $(PIERRE_DIFF) && bun install --frozen-lockfile
	touch $@

VARV ?= $(or $(VARV_CHECKOUT),projects/varv)

build:
ifeq ($(NAME),)
ifneq ($(DRY),)
	$(CHANNELS_CURRENT) && "$(GUIX)" system build --dry-run $(COMMON) "$(CONFIG)"
else ifneq ($(REPRO),)
	GC_FREE_SPACE_DIVISOR=$${GC_FREE_SPACE_DIVISOR:-1} \
	  $(LIVE) "$(GUIX)" time-machine -C "$(CHANNELS)" -- system build $(COMMON) "$(CONFIG)"
else
	$(SYSTEM_BUILD)
endif
else ifeq ($(NAME),home)
	$(HOME_BUILD)
else ifeq ($(NAME),oilfm)
	$(LIVE) bazel build //projects/oilfm:oilfm_release
else ifeq ($(NAME),pi-sci)
	$(if $(PI_SCI_OUTPUTS),$(MAKE) $(PI_SCI_OUTPUTS),@echo 'No pi-sci checkout at $(PI_SCI)' >&2; exit 1)
else ifeq ($(NAME),pierre-diff-ansi)
	$(MAKE) $(PIERRE_DIFF)/node_modules
else ifeq ($(NAME),varv-web-highlights)
	$(MAKE) $(PIERRE_DIFF)/node_modules
	cd $(PIERRE_DIFF) && bun build browser.ts --target=browser --format=iife --minify --outfile=$(VARV)/src/varv/web/highlights.js
else
	@echo 'No component $(NAME); make help lists them' >&2; exit 2
endif

SWITCH_ENV = GUIX="$(GUIX)" BB="$(BB)" CONFIG="$(CONFIG)" HOME_CONFIG="$(HOME_CONFIG)" \
	MODULES="$(MODULES)" JOBS="$(JOBS)" FORCE="$(FORCE)"

switch: $(PI_SCI_OUTPUTS) $(PIERRE_DIFF)/node_modules
	$(SWITCH_ENV) MODE=both $(LIVE) $(BB) desktop/build/switch/switch.bb

system:
	$(SWITCH_ENV) MODE=system $(LIVE) $(BB) desktop/build/switch/switch.bb

home: $(PI_SCI_OUTPUTS) $(PIERRE_DIFF)/node_modules
	$(SWITCH_ENV) MODE=home $(LIVE) $(BB) desktop/build/switch/switch.bb

status:
	@$(STALE) $(if $(ALL),--all)

refresh:
	@$(OBS) run make-refresh -- $(STALE) refresh

reload:
	@$(OBS) run make-reload -- $(STALE) refresh segel kaj

doctor:
	@$(OBS) run make-doctor -- $(BB) desktop/bin/doctor $(if $(FIX),--fix)

queue:
	@$(BB) $(HOME)/.local/bin/varv queue $(if $(WATCH),--watch)

# guix system delete-generations cannot find this bootloader to rewrite the boot menu.
GC_GENERATIONS = "$(GUIX)" repl -L "$(MODULES)" -- desktop/gc-generations.scm --keep $(GC_KEEP) $(if $(DRY),--dry-run)
PER_USER := /var/guix/profiles/per-user/$(USER)

gc:
	$(if $(DRY),,sudo) $(GC_GENERATIONS) system $(GC_AGE)
	$(GC_GENERATIONS) profile $(PER_USER)/guix-home $(GC_AGE)
	$(GC_GENERATIONS) profile $(PER_USER)/current-guix $(GC_AGE)
	$(if $(DRY),,"$(GUIX)" gc)

prebuild:
	desktop/bin/builder-prebuild build

BUILDER_TOKEN ?= $(HOME)/.config/guix-builder/hcloud-token
ACTION ?= check

builder:
ifeq ($(ACTION),check)
	desktop/bin/builder-prebuild check
else ifeq ($(ACTION),deploy)
	"$(GUIX)" deploy $(COMMON) desktop/builder.scm
	desktop/bin/builder-prebuild restart nftables
	desktop/bin/builder-prebuild restart mcron
else ifeq ($(ACTION),create)
	test -r "$(BUILDER_TOKEN)" || { echo '$(BUILDER_TOKEN) is missing; see docs/archive/remote-builder-plan.html (phase 2)' >&2; exit 1; }
	GUIX_HETZNER_API_TOKEN="$$(cat "$(BUILDER_TOKEN)")" BUILDER_BOOTSTRAP=1 \
	  "$(GUIX)" deploy $(COMMON) desktop/builder.scm
else
	@echo 'usage: make builder ACTION=check|deploy|create' >&2; exit 2
endif

INFRA_ACTION ?= plan

infra:
	$(BB) desktop/bin/hetzner-infra $(INFRA_ACTION)

TS_ACTION ?= status

tailscale-acl:
	$(BB) desktop/bin/tailscale-acl $(TS_ACTION)

BAZEL ?= bazel
TARGETS ?= //...
CONFIG_BAZEL ?= fast
CI_CONFIG ?= verify
CI_REV ?=
WAIT ?= 1

ci:
	$(BB) desktop/bin/builder-ci run $(CI_REV) --config $(CI_CONFIG) --targets $(TARGETS) $(if $(filter 1 true yes,$(WAIT)),--wait)

ci-status:
	$(BB) desktop/bin/builder-ci status
	$(BB) desktop/bin/builder-ci cache

bazel-test:
	$(LIVE) $(BAZEL) test --config=$(CONFIG_BAZEL) $(TARGETS)

bazel-lock:
	$(BB) desktop/bin/guix-bazel-lock

bazel-aot:
	$(BB) desktop/bin/bazel-aot $(if $(FORCE),--force)

PROJECT ?=
MODE ?= fast
EMIT ?= 1

compiler-facts:
	$(BB) desktop/bin/compiler-facts --mode $(MODE) $(if $(PROJECT),--project $(PROJECT)) $(if $(filter 0 false no,$(EMIT)),--no-emit)
