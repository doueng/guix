"""Just enough EDN for the controller's line protocol: write requests, read
responses. Keywords read as ':name' strings so they compare as plain data."""
import re

_TOKEN = re.compile(r'''\s*(?:(,)|(;[^\n]*)|(\#\{)|([\[\]{}()])|("(?:[^"\\]|\\.)*")|([^\s,\[\]{}()"]+))''', re.S)


def dumps(x):
    if x is None:
        return 'nil'
    if x is True:
        return 'true'
    if x is False:
        return 'false'
    if isinstance(x, str):
        if x.startswith(':') and re.fullmatch(r':[A-Za-z][\w\-!?*./]*', x):
            return x
        return '"' + x.replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n') + '"'
    if isinstance(x, (int, float)):
        return repr(x)
    if isinstance(x, dict):
        return '{' + ' '.join(dumps(k) + ' ' + dumps(v) for k, v in x.items()) + '}'
    if isinstance(x, (list, tuple)):
        return '[' + ' '.join(dumps(v) for v in x) + ']'
    if isinstance(x, (set, frozenset)):
        return '#{' + ' '.join(dumps(v) for v in x) + '}'
    raise TypeError(type(x))


def _atom(t):
    if t == 'nil':
        return None
    if t == 'true':
        return True
    if t == 'false':
        return False
    if re.fullmatch(r'[-+]?\d+N?', t):
        return int(t.rstrip('N'))
    if re.fullmatch(r'[-+]?\d+\.\d*(?:[eE][-+]?\d+)?M?|[-+]?\d+[eE][-+]?\d+', t):
        return float(t.rstrip('M'))
    return t  # keyword (':x'), symbol, char, tagged literal: kept as text


def _unescape(s):
    return re.sub(r'\\(.)', lambda m: {'n': '\n', 't': '\t', 'r': '\r'}.get(m.group(1), m.group(1)), s)


def loads(text):
    toks = []
    pos = 0
    while pos < len(text):
        m = _TOKEN.match(text, pos)
        if not m or m.end() == pos:
            break
        pos = m.end()
        comma, comment, hset, br, st, at = m.groups()
        if comma or comment:
            continue
        toks.append(('set',) if hset else ('br', br) if br else ('str', _unescape(st[1:-1])) if st else ('at', at))
    i = 0

    def read():
        nonlocal i
        t = toks[i]
        i += 1
        if t[0] == 'str':
            return t[1]
        if t[0] == 'at':
            if t[1].startswith('#') and t[1] != '#':  # tagged literal: read the form after it
                v = read()
                return v
            return _atom(t[1])
        if t[0] == 'set':
            return frozenset(_hashable(v) for v in seq('}'))
        b = t[1]
        if b == '{':
            items = seq('}')
            return {_hashable(items[k]): items[k + 1] for k in range(0, len(items) - 1, 2)}
        if b in '[(':
            return seq(']' if b == '[' else ')')
        raise ValueError('unexpected ' + b)

    def seq(close):
        nonlocal i
        out = []
        while toks[i] != ('br', close):
            out.append(read())
        i += 1
        return out

    return read()


def _hashable(v):
    if isinstance(v, list):
        return tuple(_hashable(x) for x in v)
    if isinstance(v, dict):
        return tuple(sorted((_hashable(k), _hashable(x)) for k, x in v.items()))
    return v
