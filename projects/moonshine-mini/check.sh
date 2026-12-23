#!/usr/bin/env bash
# Every check, inside the Guix environment of manifest.scm. The first run
# compiles ONNX Runtime; after that it takes about a minute.
#   PROPS_SEED=N replays the properties, PROPS_SCALE=20 soaks them.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
if [ -z "${MOONSHINE_MINI_ENV:-}" ]; then
  export MOONSHINE_MINI_ENV=1
  exec guix shell -m manifest.scm -- bash ./check.sh "$@"
fi
export PYTHONPATH=$PWD/src PYTHONDONTWRITEBYTECODE=1 RUFF_NO_CACHE=true

python3 - <<'EOF'
import sys

import hypothesis, numpy, onnx, onnxruntime

store = [m.__name__ for m in (hypothesis, numpy, onnx, onnxruntime) if "/gnu/store/" not in m.__file__]
sys.exit(f"not from Guix: {store}" if store else 0)
EOF
echo 'ok imports, all from Guix'

for script in check.sh bin/moonshine-mini; do bash -n "$script"; done
for script in tests/fake-recorder tests/fake-typer; do sh -n "$script"; done
pycache=$(mktemp -d)
trap 'rm -rf "$pycache"' EXIT
env -u PYTHONDONTWRITEBYTECODE PYTHONPYCACHEPREFIX="$pycache" python3 -m compileall -q src tests colab
ruff check .
ruff format --check .
echo 'ok syntax and ruff'

python3 colab/build_notebook.py --check
echo 'ok notebook: valid, in step with its sources, every cell compiles'

python3 tests/properties.py

if [ -d "${XDG_DATA_HOME:-$HOME/.local/share}/moonshine-mini/tiny" ]; then
  python3 tests/published.py
else
  echo 'skipped tests/published.py: run bin/moonshine-mini download tiny first'
fi
echo 'all checks passed'
