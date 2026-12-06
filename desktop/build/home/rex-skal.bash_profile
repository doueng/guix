# skal in every Rex tab (T328). modules/engstrand/features/shell.scm adds this
# to ~/.bash_profile, after PATH is set; desktop/build/home/rex-skal-test.bb and
# desktop/build/ghostty-rex's bb verify:shell test it.
#
# A Rex tab that names no shell starts the account's login shell, bash: Rex
# ignores $SHELL and has no setting for it. ghostty-rex names skal (its :shell),
# but the Rex phone app, rex new and rex api name none. So an interactive login
# bash in a Rex block (REX_BLOCK) runs skal, ends the tab when skal ends, and
# stays bash, saying why, when skal is missing or fails as it starts.
#
# REX_SKAL marks everything below as handled: a bash started inside skal
# stays bash, and so does the bash Rex runs a program or a named shell through
# (bash -ilc, with BASH_EXECUTION_STRING set), and the login bash it falls
# back to after that shell exits.
if [[ -n $REX_BLOCK && -z $REX_SKAL && -z $REX_CLJSH ]]; then
  export REX_SKAL=1
  if [[ $- == *i* && -z $BASH_EXECUTION_STRING ]]; then
    if command -v skal >/dev/null; then
      SECONDS=0
      skal
      rex_skal_status=$?
      # A skal that ran a while or exited 0 was left by the person.
      if (( rex_skal_status == 0 || SECONDS >= 5 )); then exit $rex_skal_status; fi
      echo "rex: skal exited $rex_skal_status as it started, so this tab runs bash" >&2
      unset rex_skal_status
    else
      echo "rex: skal is not on PATH, so this tab runs bash" >&2
    fi
  fi
fi
