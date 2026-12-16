# Rex ignores $SHELL and starts login bash; run skal in interactive REX_BLOCK tabs.
if [[ -n $REX_BLOCK && -z $REX_SKAL ]]; then
  export REX_SKAL=1
  if [[ $- == *i* && -z $BASH_EXECUTION_STRING ]]; then
    if command -v skal >/dev/null; then
      SECONDS=0
      skal
      rex_skal_status=$?
      if (( rex_skal_status == 0 || SECONDS >= 5 )); then exit $rex_skal_status; fi
      echo "rex: skal exited $rex_skal_status as it started, so this tab runs bash" >&2
      unset rex_skal_status
    else
      echo "rex: skal is not on PATH, so this tab runs bash" >&2
    fi
  fi
fi
