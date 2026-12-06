"""Replay a dumped case: python -m varv_netem.repro CASE.json [--times N]."""
import sys

from varv_netem.actions import World, load_case


def main(argv):
    path = argv[0]
    times = int(argv[argv.index('--times') + 1]) if '--times' in argv else 1
    case = load_case(path)
    fails = 0
    for n in range(times):
        w = World(seed=case['seed'])
        try:
            w.run(case['actions'])
            if case.get('property') == 'views':   # as test_busy_views_never_block_commands
                for op in w.ops:
                    if 'timeout' in op['attempts']:
                        w.findings.append(('command-blocked', f"{op['op']} {op['attempts']} with views busy"))
            w.heal_and_check()
            print(f'run {n + 1}: passed')
        except AssertionError as e:
            fails += 1
            print(f'run {n + 1}: FAILED {e}')
            print(w.ctl.tail(15))
        finally:
            print('root', w.root)
            w.close()
    print(f'{fails}/{times} failed')
    sys.exit(1 if fails else 0)


if __name__ == '__main__':
    main(sys.argv[1:])
