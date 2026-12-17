import os
import socket
import sys
import threading


def _close_quiet(s):
    try:
        s.close()
    except OSError:
        pass


def pump(a, b, state=None):
    errored = False
    try:
        while True:
            d = a.recv(65536)
            if not d:
                try:
                    b.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
                return
            b.sendall(d)
    except OSError:
        errored = True
        _close_quiet(a)
        _close_quiet(b)
    finally:
        if not errored:
            if state is None:
                _close_quiet(a)
                _close_quiet(b)
            else:
                with state[1]:
                    state[0] -= 1
                    close_now = state[0] <= 0
                if close_now:
                    _close_quiet(a)
                    _close_quiet(b)


def serve(lsock, connect):
    while True:
        c, _ = lsock.accept()
        try:
            v = connect()
        except OSError:
            c.close()
            continue
        state = [2, threading.Lock()]
        threading.Thread(target=pump, args=(c, v, state), daemon=True).start()
        threading.Thread(target=pump, args=(v, c, state), daemon=True).start()


def main(mode, a, b):
    if mode == 'unix2tcp':
        if os.path.exists(a):
            os.unlink(a)
        ls = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        ls.bind(a)
        host, port = b.rsplit(':', 1)
        ls.listen(64)
        serve(ls, lambda: socket.create_connection((host, int(port))))
    else:
        host, port = a.rsplit(':', 1)
        ls = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        ls.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        ls.bind((host, int(port)))
        ls.listen(64)

        def connect():
            s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            s.connect(b)
            return s
        serve(ls, connect)


if __name__ == '__main__':
    main(*sys.argv[1:4])
