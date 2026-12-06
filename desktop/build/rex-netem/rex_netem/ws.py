"""A small WebSocket client over a Unix socket, enough to speak Rex's control
and data protocols and to break them on purpose. One reader thread per
connection puts whole messages on a queue, answers pings, and records how the
connection ended. Frames are masked as RFC 6455 asks of a client."""
import base64
import os
import queue
import socket
import struct
import threading
import time


class Closed(Exception):
    pass


def frame(opcode, payload, fin=True, mask=True, rsv=0):
    b0 = (0x80 if fin else 0) | (rsv << 4) | opcode
    n = len(payload)
    m = 0x80 if mask else 0
    if n < 126:
        hdr = struct.pack('!BB', b0, m | n)
    elif n < 65536:
        hdr = struct.pack('!VARV', b0, m | 126, n)
    else:
        hdr = struct.pack('!BBQ', b0, m | 127, n)
    if not mask:
        return hdr + payload
    key = os.urandom(4)
    # XOR by whole words: payloads reach megabytes in the flood actions.
    k = (key * (n // 4 + 1))[:n]
    body = (int.from_bytes(payload, 'big') ^ int.from_bytes(k, 'big')).to_bytes(n, 'big') if n else b''
    return hdr + key + body


def upgrade_request(resource, subprotocol, key=None):
    key = key or base64.b64encode(os.urandom(16)).decode()
    lines = [f'GET {resource} HTTP/1.1', 'Host: localhost', 'Upgrade: websocket',
             'Connection: Upgrade', f'Sec-WebSocket-Key: {key}', 'Sec-WebSocket-Version: 13']
    if subprotocol:
        lines.append(f'Sec-WebSocket-Protocol: {subprotocol}')
    return ('\r\n'.join(lines) + '\r\n\r\n').encode()


def open_unix(path, timeout=5.0):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    s.connect(path)
    return s


class WS:
    """One WebSocket. recv() returns (opcode, bytes) of whole messages:
    1 text, 2 binary, 8 close (payload: status and reason)."""

    def __init__(self, path, resource, subprotocol, timeout=5.0, read=True):
        self.sock = open_unix(path, timeout)
        self.lock = threading.Lock()
        self.q = queue.Queue()
        self.closed = False
        self.close_reason = None
        self.bytes_in = 0
        self.sock.sendall(upgrade_request(resource, subprotocol))
        buf = b''
        end = time.monotonic() + timeout
        while b'\r\n\r\n' not in buf:
            self.sock.settimeout(max(0.01, end - time.monotonic()))
            try:
                d = self.sock.recv(4096)
            except socket.timeout:
                self.sock.close()
                raise Closed(f'no upgrade answer for {resource} in {timeout}s')
            if not d:
                self.sock.close()
                raise Closed(f'closed during upgrade of {resource}: {buf[:200]!r}')
            buf += d
        head, self.rest = buf.split(b'\r\n\r\n', 1)
        if b' 101 ' not in head.split(b'\r\n')[0]:
            self.sock.close()
            raise Closed(f'upgrade of {resource} refused: {head[:200]!r}')
        self.sock.settimeout(None)
        self.paused = threading.Event()   # set: the reader stops reading (a slow reader)
        if read:
            self.t = threading.Thread(target=self._run, daemon=True)
            self.t.start()

    # -- sending ------------------------------------------------------------
    def send_raw(self, data):
        with self.lock:
            try:
                self.sock.sendall(data)
            except OSError as e:
                self.closed = True
                raise Closed(str(e))

    def send(self, opcode, payload):
        self.send_raw(frame(opcode, payload))

    def send_text(self, s):
        self.send(1, s.encode())

    def send_binary(self, b):
        self.send(2, b)

    # -- reading ------------------------------------------------------------
    def _read_exact(self, n):
        out = bytearray()
        if self.rest:
            take = self.rest[:n]
            self.rest = self.rest[n:]
            out += take
        while len(out) < n:
            d = self.sock.recv(min(1 << 20, n - len(out)))
            if not d:
                raise Closed('eof')
            out += d
        return bytes(out)

    def _run(self):
        op, acc = None, bytearray()
        try:
            while True:
                while self.paused.is_set():
                    time.sleep(0.01)
                b0, b1 = self._read_exact(2)
                n = b1 & 0x7f
                if n == 126:
                    n = struct.unpack('!H', self._read_exact(2))[0]
                elif n == 127:
                    n = struct.unpack('!Q', self._read_exact(8))[0]
                if b1 & 0x80:
                    self._read_exact(4)   # servers do not mask; tolerate it
                payload = self._read_exact(n)
                fin, opcode = b0 & 0x80, b0 & 0x0f
                if opcode == 9:
                    try:
                        self.send(10, payload)
                    except Closed:
                        pass
                    continue
                if opcode == 10:
                    continue
                if opcode == 8:
                    self.close_reason = (struct.unpack('!H', payload[:2])[0] if len(payload) >= 2 else 1005,
                                         payload[2:].decode(errors='replace'))
                    self.q.put((8, payload))
                    break
                if opcode:
                    op = opcode
                acc += payload
                if fin:
                    self.bytes_in += len(acc)
                    self.q.put((op, bytes(acc)))
                    op, acc = None, bytearray()
        except (Closed, OSError) as e:
            if self.close_reason is None:
                self.close_reason = (1006, str(e))
        self.closed = True
        self.q.put(None)

    def recv(self, timeout):
        try:
            m = self.q.get(timeout=timeout)
        except queue.Empty:
            return None
        if m is None:
            self.q.put(None)
            raise Closed(f'connection ended: {self.close_reason}')
        return m

    # -- ending -------------------------------------------------------------
    def close(self, code=1000):
        """A clean close: a close frame, then the socket."""
        try:
            self.send(8, struct.pack('!H', code))
        except Closed:
            pass
        self.drop()

    def drop(self):
        """Vanish without a close frame, as a phone losing its network."""
        self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.sock.close()
