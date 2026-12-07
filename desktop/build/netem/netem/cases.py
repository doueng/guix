"""The repro case format rex-netem and varv-netem share: a netem profile, the
action list and the error, as JSON. segel's own harness (test/netem in the
segel repo) writes the same format."""
import json

from .shaper import Profile


def dump_case(path, profile, actions, error):
    """Write a test case as JSON so a repro.py can replay it."""
    def enc(x):
        if isinstance(x, Profile):
            return {'profile': x.__dict__}
        if isinstance(x, (list, tuple)):
            return [enc(y) for y in x]
        return x
    with open(path, 'w') as f:
        json.dump({'profile': profile.__dict__, 'actions': enc(actions), 'error': str(error)}, f, indent=1)


def load_case(path):
    d = json.load(open(path))

    def dec(x):
        if isinstance(x, dict) and 'profile' in x:
            return Profile(**x['profile'])
        if isinstance(x, list):
            return tuple(dec(y) for y in x)
        return x
    return Profile(**d['profile']), [dec(a) for a in d['actions']], d.get('error')
