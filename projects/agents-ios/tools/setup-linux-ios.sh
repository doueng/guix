#!/usr/bin/env bash
# Installs what builds and deploys this app from Linux: Swift, joshuaswarren/xtool, pymobiledevice3.
#   tools/setup-linux-ios.sh            install, then check
#   tools/setup-linux-ios.sh --check    only say what is there
# Everything goes under AGENTS_IOS_HOME (default ~/.local/share/agents-ios); run it again to repair.
#
# The iOS SDK is the one part a script cannot fetch, because Apple serves Xcode only to a signed-in
# account. Full mode: download the Xcode .xip that README.md names, then
#   ~/.local/share/agents-ios/env xtool sdk install /path/to/Xcode.xip
# No-Xcode mode (omarchy-apple-dev sdk-free/) cuts link stubs from a connected iPhone. It is
# experimental and has no Swift overlay for UIKit or Metal, so it cannot build this app yet.
set -euo pipefail

HOME_DIR=${AGENTS_IOS_HOME:-$HOME/.local/share/agents-ios}
# xtool at the commit below needs Swift 6.4, and Xcode 27.2 carries the matching SDK.
SWIFT_VERSION=6.4.2
SWIFT_NAME=swift-$SWIFT_VERSION-RELEASE-debian12-aarch64
SWIFT_URL=https://download.swift.org/swift-$SWIFT_VERSION-release/debian12-aarch64/swift-$SWIFT_VERSION-RELEASE/$SWIFT_NAME.tar.gz
SWIFT_SHA256=a3398796390db7e0ec2e06029c302d3b6702c0c1ce0a36c9099912db6711844b
XTOOL_REPO=https://github.com/joshuaswarren/xtool
# Tag omarchy-main-pin.
XTOOL_COMMIT=7cc56c391a67652e86d164eddbbd62065a26599f
PMD3_VERSION=11.26.0

is_guix() { [ -e /run/current-system/provenance ] || [ -d /gnu/store ]; }

install_swift() {
  [ "$(uname -m)" = aarch64 ] || [ ! -x "$HOME_DIR/swift/usr/bin/swiftc" ] || return 0
  [ "$(cat "$HOME_DIR/swift/version" 2>/dev/null)" != "$SWIFT_VERSION" ] || return 0
  [ "$(uname -m)" = aarch64 ] || { echo "put a swift.org $SWIFT_VERSION toolchain at $HOME_DIR/swift" >&2; exit 1; }
  local tar=$HOME_DIR/$SWIFT_NAME.tar.gz
  echo "$SWIFT_SHA256  $tar" | sha256sum --status -c - 2>/dev/null ||
    curl -fL --retry 3 -C - -o "$tar" "$SWIFT_URL"
  echo "$SWIFT_SHA256  $tar" | sha256sum -c -
  rm -rf "$HOME_DIR/swift.new" "$HOME_DIR/swift"
  mkdir -p "$HOME_DIR/swift.new"
  tar -xzf "$tar" -C "$HOME_DIR/swift.new" --strip-components=1
  echo "$SWIFT_VERSION" >"$HOME_DIR/swift.new/version"
  mv "$HOME_DIR/swift.new" "$HOME_DIR/swift"
  rm "$tar"
}

# `env CMD` runs CMD with Swift and xtool on PATH. swift.org binaries expect the file layout of
# Debian, which Guix gives them only inside a container.
write_env() {
  mkdir -p "$HOME_DIR/home" "$HOME_DIR/xtool"
  if is_guix; then
    # Swift Build starts its tools without LD_LIBRARY_PATH or CPLUS_INCLUDE_PATH, so what Guix names
    # or places differently has to be where the tools look by themselves.
    local dir lib
    for dir in "$HOME_DIR/swift/usr/lib" "$HOME_DIR/swift/usr/lib/swift/linux" "$HOME_DIR/xtool"; do
      for lib in ncurses tinfo form panel; do ln -sfn /lib/libncursesw.so.6 "$dir/lib$lib.so.6"; done
      ln -sfn /lib/libxml2.so.16 "$dir/libxml2.so.2"
    done
    # Clang reads a file with this name only when it targets Linux, so iOS builds do not see it.
    # The last line is for the linker: Guix builds libxml2 and libcurl without symbol versions, which
    # the loader accepts.
    local triple=$(uname -m)-unknown-linux-gnu
    printf -- '-cxx-isystem /usr/include/c++\n-cxx-isystem /usr/include/c++/%s\n$-Wl,--allow-shlib-undefined\n' "$triple" \
      >"$HOME_DIR/swift/usr/bin/$triple.cfg"
    cat >"$HOME_DIR/env" <<EOF
#!/usr/bin/env bash
exec guix shell --container --emulate-fhs --network --no-cwd --share="$HOME_DIR" --share="\$PWD" \\
  \$(for a in "\$@"; do case \$a in /*.xip) echo "--expose=\$a" ;; esac; done) \\
  bash coreutils curl findutils gcc-toolchain@14 git-minimal grep gzip libedit libxml2 ncurses nss-certs \\
  libimobiledevice libimobiledevice-glue libplist libtatsu libusbmuxd openssl pkg-config python sed sqlite \\
  tar util-linux util-linux:lib which xz zip unzip zlib -- \\
  env HOME="$HOME_DIR/home" SSL_CERT_DIR=/etc/ssl/certs \\
  PATH="$HOME_DIR/xtool:$HOME_DIR/swift/usr/bin:/bin:/usr/bin" \\
  bash -c 'cd "\$0" && exec "\$@"' "\$PWD" "\$@"
EOF
  else
    cat >"$HOME_DIR/env" <<EOF
#!/usr/bin/env bash
PATH="$HOME_DIR/xtool:$HOME_DIR/swift/usr/bin:\$PATH" exec "\$@"
EOF
  fi
  chmod +x "$HOME_DIR/env"
}

install_xtool() {
  local src=$HOME_DIR/src/xtool-$XTOOL_COMMIT out=$HOME_DIR/xtool
  local stamp="$XTOOL_COMMIT swift-$SWIFT_VERSION"
  [ "$(cat "$out/stamp" 2>/dev/null)" != "$stamp" ] || return 0
  if [ ! -d "$src/.git" ]; then
    mkdir -p "$src"
    git -C "$src" init -q
  fi
  git -C "$src" fetch -q --depth 1 "$XTOOL_REPO" "$XTOOL_COMMIT"
  git -C "$src" checkout -qf FETCH_HEAD
  (
    cd "$src"
    "$HOME_DIR/env" swift build -c release --product xtool -Xswiftc -no-toolchain-stdlib-rpath
    install -m755 .build/release/xtool "$out/xtool"
  )
  cp -L "$HOME_DIR/swift/usr/lib/swift/linux/"*.so "$out/"
  echo "$stamp" >"$out/stamp"
}

# The tunnel needs TLS-PSK, which Python has since 3.13; the standalone builds uv downloads leave it out.
find_python() {
  local p
  if is_guix; then
    p=$(guix build python-next | grep -v -e '-tk$' -e '-idle$' | tail -1)/bin/python3
    [ -x "$p" ] && echo "$p" && return
  fi
  for p in python3.14 python3.13 python3; do
    if "$p" -c 'import ssl, sys; sys.exit(sys.version_info < (3, 13) or not ssl.HAS_PSK)' 2>/dev/null; then
      command -v "$p"
      return
    fi
  done
  echo "Python 3.13 or newer with TLS-PSK is needed" >&2
  return 1
}

install_pmd3() {
  local python
  if ! "$HOME_DIR/pmd3/bin/python" -c 'import pymobiledevice3' 2>/dev/null; then
    python=$(find_python)
    rm -rf "$HOME_DIR/pmd3"
    "$python" -m venv "$HOME_DIR/pmd3"
    "$HOME_DIR/pmd3/bin/pip" install -q "pymobiledevice3==$PMD3_VERSION"
  fi
}

check() {
  local bad=0
  say() { printf '%-16s %s\n' "$1" "$2"; }
  probe() {
    local name=$1 out
    shift
    if out=$("$@" 2>/dev/null | head -1) && [ -n "$out" ]; then say "$name" "$out"; else say "$name" missing; bad=1; fi
  }
  probe swift "$HOME_DIR/env" swift --version
  probe xtool "$HOME_DIR/env" xtool --version
  probe pymobiledevice3 "$HOME_DIR/pmd3/bin/python" -m pymobiledevice3 version
  probe tls-psk "$HOME_DIR/pmd3/bin/python" -c 'import ssl; print("yes" if ssl.HAS_PSK else "")'
  if "$HOME_DIR/env" swift sdk list 2>/dev/null | grep -qx darwin; then
    say ios-sdk darwin
  else
    say ios-sdk "missing: $HOME_DIR/env xtool sdk install /path/to/Xcode.xip"
    bad=1
  fi
  return $bad
}

case ${1:-} in
  --check) check ;;
  '')
    mkdir -p "$HOME_DIR"
    install_swift
    write_env
    install_xtool
    install_pmd3
    check
    ;;
  *) sed -n '2,5s/^# *//p' "$0" >&2; exit 2 ;;
esac
