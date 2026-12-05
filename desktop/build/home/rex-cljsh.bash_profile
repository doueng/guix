# cljsh in every Rex tab (T328). modules/engstrand/features/shell.scm adds this
# to ~/.bash_profile, after PATH is set; desktop/build/home/rex-cljsh-test.bb and
# desktop/build/ghostty-rex's bb verify:shell test it.
#
# A Rex tab that names no shell starts the account's login shell, bash: Rex
# ignores $SHELL and has no setting for it. ghostty-rex names cljsh (its :shell),
# but the Rex phone app, rex new and rex api name none. So an interactive login
# bash in a Rex block (REX_BLOCK) runs cljsh, ends the tab when cljsh ends, and
# stays bash, saying why, when cljsh is missing or fails as it starts.
#
# REX_CLJSH marks everything below as handled: a bash started inside cljsh
# stays bash, and so does the bash Rex runs a program or a named shell through
# (bash -ilc, with BASH_EXECUTION_STRING set), and the login bash it falls
# back to after that shell exits.
if [[ -n $REX_BLOCK && -z $REX_CLJSH ]]; then
  export REX_CLJSH=1
  if [[ $- == *i* && -z $BASH_EXECUTION_STRING ]]; then
    if command -v cljsh >/dev/null; then
      SECONDS=0
      cljsh
      rex_cljsh_status=$?
      # A cljsh that ran a while or exited 0 was left by the person.
      if (( rex_cljsh_status == 0 || SECONDS >= 5 )); then exit $rex_cljsh_status; fi
      echo "rex: cljsh exited $rex_cljsh_status as it started, so this tab runs bash" >&2
      unset rex_cljsh_status
    else
      echo "rex: cljsh is not on PATH, so this tab runs bash" >&2
    fi
  fi
fi
