#!@DASH@
# bb: Babashka or fastbb (T256), picked per program by a route file, so any
# piece can go back to Babashka at once. The bb-switch package
# (modules/engstrand/packages/fastbb.scm) installs this as the profile's bin/bb.
#
# The key is the program bb runs: the script (bb FILE, -f FILE, a #!/usr/bin/env
# bb shebang), else the bb.edn in use (--config FILE, else ./bb.edn) and what
# runs from it, as PATH:WHAT, WHAT the -m namespace, the task, tasks, or -e:
# .../bbh/bb.edn:bbh.workflow is wf, .../bbh/bb.edn:bbh.main the super-agent,
# .../rexmux/bb.edn:test a test task. ~/.config/fastbb/route (FBB_ROUTE_FILE overrides) has
# lines RUNTIME PATTERN, RUNTIME bb or fastbb, PATTERN a shell glob over the
# key's absolute path, as written (a ~/.local/bin link is not resolved);
# the first match wins and `default RUNTIME` ends the search:
#
#   bb     */desktop/build/bbh/bb.edn:bbh.main
#   fastbb */bin/wf
#   fastbb */desktop/build/bbh/bb.edn:bbh.workflow
#   default bb
#
# FBB_ROUTE=bb or FBB_ROUTE=fastbb overrides the file for a process and
# everything it starts. No file, no match or a missing fastbb: Babashka.
# FBB_ROUTE_DEBUG=1 says on stderr what it picked and why. FBB_ROUTE_PRINT=1
# prints the runtime's path instead of running it, for a wrapper that sets
# argv[0] itself (cljsh: exec -a cljsh "$(FBB_ROUTE_PRINT=1 bb ARGS)" ARGS).
real=@BABASHKA@
fast=@FASTBB@

rt=${FBB_ROUTE:-}
key=
if [ -z "$rt" ]; then
  route=${FBB_ROUTE_FILE:-${XDG_CONFIG_HOME:-$HOME/.config}/fastbb/route}
  if [ -r "$route" ]; then
    cfg=
    what=
    next=
    for a in "$@"; do
      case $next in
        cfg) cfg=$a; next=; continue ;;
        skip) next=; continue ;;
        file) key=$a; break ;;
        what) what=$a; break ;;
      esac
      case $a in
        --config) next=cfg ;;
        -cp|--classpath|--init|--deps-root) next=skip ;;
        -f|--file) next=file ;;
        -m|--main|-x|--exec|run) next=what ;;
        -e|--eval) what=-e; break ;;
        -*) ;;
        *) key=$a; break ;;
      esac
    done
    # A name that is no file is a task (or tasks, repl...): the bb.edn's.
    if [ -n "$key" ] && [ ! -f "$key" ]; then what=$key; key=; fi
    if [ -z "$key" ]; then
      key=${cfg:-bb.edn}
      case $key in /*) ;; *) key=$PWD/$key ;; esac
      key=$key:$what
    else
      case $key in /*) ;; *) key=$PWD/$key ;; esac
    fi
    while read -r r pat; do
      case $r in ''|'#'*) continue ;; esac
      if [ "$r" = default ]; then rt=$pat; break; fi
      # shellcheck disable=SC2254
      case $key in $pat) rt=$r; break ;; esac
    done < "$route"
  fi
fi
if [ "$rt" = fastbb ] && [ -x "$fast" ]; then
  [ -n "${FBB_ROUTE_DEBUG:-}" ] && echo "bb-switch: fastbb for $key" >&2
  [ -n "${FBB_ROUTE_PRINT:-}" ] && { echo "$fast"; exit 0; }
  exec "$fast" "$@"
fi
[ -n "${FBB_ROUTE_DEBUG:-}" ] && echo "bb-switch: bb for ${key:-everything (FBB_ROUTE)}" >&2
[ -n "${FBB_ROUTE_PRINT:-}" ] && { echo "$real"; exit 0; }
exec "$real" "$@"
