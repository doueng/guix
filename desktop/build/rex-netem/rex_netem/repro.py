"""Replay a shrunk case: python -m rex_netem.repro CASE.json [--times N] [--keep]

Prints PASS or the broken invariant for each replay, so a flaky failure shows
its rate. --keep leaves the server's scratch dir (log, pane logs) for a look."""
import argparse
import sys
import time

from .actions import InvariantBroken, World, load_case


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('case')
    ap.add_argument('--times', type=int, default=1)
    ap.add_argument('--keep', action='store_true')
    ap.add_argument('--backend', default='shaper')
    a = ap.parse_args()
    profile, actions, err = load_case(a.case)
    print(f'profile: {profile.short()}')
    for x in actions:
        print(f'  {x!r}'[:300])
    print(f'recorded: {err}'[:600])
    fails = 0
    for i in range(a.times):
        t = time.monotonic()
        w = World(backend=a.backend, keep=a.keep)
        try:
            w.run(profile, actions)
            w.heal_and_check()
            print(f'[{i}] PASS ({time.monotonic() - t:.1f}s)')
        except InvariantBroken as e:
            fails += 1
            print(f'[{i}] FAIL: {e}'[:1500])
            if a.keep:
                print(f'    kept {w.rex.dir}')
        finally:
            if w.notes:
                print('    notes: ' + '; '.join(w.notes[-6:])[:800])
            w.close()
    print(f'{fails}/{a.times} failed')
    sys.exit(1 if fails else 0)


if __name__ == '__main__':
    main()
