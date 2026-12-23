#!/usr/bin/env bash
# Download + verify + unpack the v0.0.19 linux-arm64 release into <dir>/rel/x (untrusted: only ever run via blood-sh).
set -e
D=${1:?dir}; mkdir -p "$D/rel"; cd "$D/rel"
gh release download v0.0.19 -R anomalyco/blood -p 'blood-0.0.19-linux-arm64.tar.gz' -p SHA256SUMS.txt --clobber
sha256sum -c --ignore-missing SHA256SUMS.txt
mkdir -p x && tar xzf blood-0.0.19-linux-arm64.tar.gz -C x
