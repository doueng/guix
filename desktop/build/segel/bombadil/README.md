# Bombadil on segel

Property-based tests of segel, the compositor, with [Bombadil](https://github.com/antithesishq/bombadil)'s
terminal mode (T317). Bombadil types random keys into `segel-tty.bb`; each key
is one action on a headless segel of its own, and the screen it draws after
says what segel and its clients report. `segel-tty.ts` holds the properties.

Nothing touches the person's session: segel runs `--headless` in a scratch
directory with its own runtime dir, sockets, HOME and state; the commands its
default binds run (wpctl, brightnessctl, grim, varv and so on) are stubs that
only log; real clients get a private D-Bus and, for Chrome, their own profile;
and only processes the harness started are killed, by pid.

## Run

    snabb desktop/build/segel/bombadil/run.bb                    # 120 s, random seed
    snabb desktop/build/segel/bombadil/run.bb --time 900 --seed 7
    snabb desktop/build/segel/bombadil/run.bb --real ghostty,chrome   # also real clients
    snabb desktop/build/segel/bombadil/run.bb --strict           # also known stray key releases
    snabb desktop/build/segel/bombadil/run.bb --reproduce TRACE --seed N
    snabb desktop/build/segel/bombadil/run.bb --shrink TRACE --seed N --time 900

segel is `SEGEL_BIN`, else the Guix build of `(engstrand packages segel)`. A
failure prints the property, the screen, the last keys, the trace and the
commands that replay or shrink it; its logs stay in /tmp (`tty.log` has every
action, client event and failing screen, `segel.err` segel's stderr). Replays are
best effort: the harness picks with a seeded RNG, so pass the same `--seed`.
Shrinking replays the trace many times at about two actions a second, so give
it time, or `--parallelism` through bombadil itself.

## Parts

- `segel-tty.bb`: the program under test. Keys: `n` open a probe client, `q`
  quit one, `X` kill one, `A` make one abort, `x` close the focused window,
  `1-4` switch workspace, `!@#$` move the focused window there, `hjkl` focus,
  `HJKL` move, `f` fullscreen, `F`/`U` a client asks for or leaves fullscreen,
  `m` maximize, `t` float, `p`/`P` popup, `g` a buffer bigger than configured,
  `z` a huge or zero min size, `T` a long title, `c` click somewhere, `abdey`
  type a key, `Y` press one of segel's binds, `o` palette, `w` window hints, ESC
  close overlays, `r` a layout tree (some naming missing windows), `G` a Rex
  tab reconcile with a stale id, `R` reload config, `s`/`S` start or stop a real
  client, `+`/`-` add or remove an output (once segel has
  `segel.core/add-headless-output!`), `.` just look.
- `probe.c`: a Wayland client that reports configures, keyboard and pointer
  events and popups on stdout and takes commands on stdin.
- `vkbd.c`: one virtual keyboard for the run, sending evdev codes under a US
  keymap, so segel's key router sees what the laptop's keyboard sends.
- `build.bb`: builds both with Guix into `~/.cache/segel-bombadil/<hash>`.

## Properties

segel stays up and answers `segel ctl`; frames keep coming; the focused window
exists, is on the active workspace, and exists whenever that workspace shows a
window; the keyboard is on the focused window; a typed key reaches the focused
client and no other; no window is zero-sized or off the output; each window is
in exactly one workspace, only the active one shows, and a move lands; a
layout gives rects only to windows; clients that map get a window and dead
ones lose it; a client's configured size and fullscreen state match segel's
layout; Zig and Clojure agree on the window list; no client gets a protocol
error; and segel shows no error banner.

The network side (slow or lossy Wayland and IPC sockets) is T314's Hegel and
netem harness, which lives in the segel repo under test/netem.
