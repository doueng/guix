# Guix references

- [Manual (devel)](https://guix.gnu.org/manual/devel/en/guix.html) / [Cookbook](https://guix.gnu.org/cookbook/en/guix-cookbook.html) — may lead `channels.scm`; prefer installed Info files below.

## Installed Info (`make pull`)

Located in `~/.config/guix/current/share/info/` (`guix.info*.gz`, `guix-cookbook.info*.gz`):

```sh
I=~/.config/guix/current/share/info
zcat $I/guix.info-*.gz | awk -v pat='zram-device-service-type' \
  '/^File: guix.info,  Node: /{n=$0; sub(/.*Node: /,"",n); sub(/,.*/,"",n)} index($0,pat){print n}' | sort -u
info -f $I/guix.info.gz -n 'Linux Services' -o -
info -f $I/guix-cookbook.info.gz -n 'Top' -o -
zcat $I/guix.info-*.gz | rg -n PATTERN
```

Asahi hardware/kernel/firmware/audio: `modules/engstrand/asahi/`, `modules/engstrand/build/`.
