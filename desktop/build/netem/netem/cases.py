import json

from .shaper import Profile


def _enc(x):
    if isinstance(x, Profile):
        return {'__netem_profile__': dict(x.__dict__)}
    if isinstance(x, tuple):
        return {'__netem_tuple__': [_enc(y) for y in x]}
    if isinstance(x, list):
        return [_enc(y) for y in x]
    if isinstance(x, dict):
        return {k: _enc(v) for k, v in x.items()}
    return x


def _dec(x):
    if isinstance(x, dict):
        if set(x.keys()) == {'__netem_profile__'}:
            return Profile(**x['__netem_profile__'])
        if set(x.keys()) == {'__netem_tuple__'}:
            return tuple(_dec(y) for y in x['__netem_tuple__'])
        return {k: _dec(v) for k, v in x.items()}
    if isinstance(x, list):
        return [_dec(y) for y in x]
    return x


def dump_case(path, profile, actions, error):
    with open(path, 'w') as f:
        json.dump({
            'profile': dict(profile.__dict__),
            'actions': _enc(actions),
            'error': None if error is None else str(error),
        }, f, indent=1)


def load_case(path):
    with open(path) as f:
        d = json.load(f)
    return Profile(**d['profile']), _dec(d['actions']), d.get('error')
