import base64
import os
import sys
import termios

try:
    a = termios.tcgetattr(0)
    a[3] &= ~(termios.ECHO | termios.ECHONL)
    termios.tcsetattr(0, termios.TCSANOW, a)
except termios.error:
    pass

log = open(sys.argv[1], 'a', buffering=1)
out = sys.stdout
print('ready', flush=True)
for raw in sys.stdin:
    line = raw.rstrip('\r\n')
    log.write(line + '\n')
    if not line:
        continue
    c, rest = line[0], line[1:]
    if c == 't':
        out.write(f'@{rest}@\r\n')
    elif c == 'f':
        tag, n = rest.split(' ', 1)
        n = int(n)
        i = 0
        while n > 0:
            s = f'{tag}:{i:07d} ' + '.' * 60
            out.write(s + '\r\n')
            n -= len(s) + 2
            i += 1
        out.write(f'@{tag}@\r\n')
    elif c == 'g':
        tag, n = rest.split(' ', 1)
        data = base64.standard_b64encode(os.urandom(max(3, int(n))))
        img = abs(hash(tag)) % 100000 + 1
        chunks = [data[i:i + 4096] for i in range(0, len(data), 4096)] or [b'']
        for k, ch in enumerate(chunks):
            m = 1 if k + 1 < len(chunks) else 0
            ctl = f'a=t,f=100,i={img},q=2,m={m}' if k == 0 else f'm={m}'
            out.write(f'\x1b_G{ctl};{ch.decode()}\x1b\\')
        out.write(f'@{tag}@\r\n')
    else:
        out.write('?\r\n')
    out.flush()
