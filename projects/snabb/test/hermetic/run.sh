#!/usr/bin/env bash
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)

if [ "${1:-}" != --inside ]; then
  exec unshare --user --map-root-user --net --mount --pid --fork --mount-proc --kill-child --propagation private -- \
    "$here/run.sh" --inside "$(id -u)" "$(id -g)" "$@"
fi

uid=$2 gid=$3
shift 3
PATH=$PATH:/run/current-system/profile/sbin:/usr/sbin:/sbin ip link set lo up

case $PWD/ in
  /tmp/*)
    mount -t tmpfs -o mode=1777 none /var/tmp
    mkdir -p "/var/tmp${PWD#/tmp}"
    mount --bind "$PWD" "/var/tmp${PWD#/tmp}"
    mount --move /var/tmp /tmp
    ;;
  *)
    mount -t tmpfs -o mode=1777 none /tmp
    ;;
esac

mkdir /tmp/.hermetic
{ echo '127.0.0.1 localhost'; echo '::1 localhost'
  echo '127.0.0.1 clojure.org www.clojure.org www.postman-echo.com raw.githubusercontent.com'
  echo '127.0.0.1 expired.badssl.com self-signed.badssl.com untrusted-root.badssl.com'; } > /tmp/.hermetic/hosts
mount --bind /tmp/.hermetic/hosts /etc/hosts
echo 'nameserver 127.0.0.1' > /tmp/.hermetic/resolv.conf
mount --bind /tmp/.hermetic/resolv.conf /etc/resolv.conf
rm -rf /tmp/.hermetic
if [ -d /var/run/nscd ]; then mount -t tmpfs none /var/run/nscd; fi

mkfifo /tmp/ready
node "$here/internet.mjs" /tmp/ready &
internet=$!
trap 'kill $internet 2>/dev/null || true' EXIT
exec 3<> /tmp/ready
until read -r -t 1 _ <&3; do
  if ! kill -0 $internet 2>/dev/null; then
    status=0; wait $internet || status=$?
    echo "hermetic/run.sh: internet.mjs ended (exit $status) before it was ready" >&2
    exit 1
  fi
done
exec 3>&-
rm /tmp/ready

export SNABB_HERMETIC=1 TMPDIR=/tmp
export SSL_CERT_FILE=$here/certs/ca.pem SNABB_TRUST_STORE=$here/certs/ca.p12
unshare --user --map-user="$uid" --map-group="$gid" -- env --default-signal "$@"
