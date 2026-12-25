#!/usr/bin/env bash
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
zig=${1:-${ZIG:-zig}}
status=0
for m in "$root"/test/sim_mutants/T*.diff; do
    name=$(basename "$m" .diff)
    scratch=$(mktemp -d)
    (cd "$root" && tar --exclude=./.zig-cache --exclude=./zig-out --exclude=./.jj --exclude=./.git -cf - .) | tar -C "$scratch" -xf -
    patch -s -R -p1 -d "$scratch" < "$m"
    if (cd "$scratch" && "$zig" build sim-test --cache-dir "$root/.zig-cache" > "$scratch/log" 2>&1); then
        echo "MISSED $name: sim-test passed with the fix reverted"
        status=1
    elif v=$(grep -o 'violated [a-z_]*' "$scratch/log" | head -1) && [ -n "$v" ]; then
        echo "caught $name: $v"
    else
        echo "BROKEN $name: sim-test failed without an invariant violation"
        tail -20 "$scratch/log"
        status=1
    fi
    rm -rf "$scratch"
done
exit $status
