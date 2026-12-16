#!/usr/bin/env python3
"""Warm YouTube stream resolver for yt-play.

Keeps yt_dlp (YoutubeIE only), a cached visitor_data token, yt-dlp's EJS
preprocessed player cache, and a single persistent node worker warm so
resolving a YouTube video takes ~0.25 s instead of ~4 s per video.

mpv's hook.lua reads resolved.json in <1 ms on load, swaps stream-open-filename
to the resolved edl:// URL, and skips ytdl_hook while preserving the canonical
https://www.youtube.com/watch?v=ID path for watch-later resume.
"""

from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.request


def add_ytdlp_sys_path():
    """Add Guix yt-dlp's PYTHONPATH to sys.path so plain python3 can import yt_dlp."""
    try:
        import yt_dlp  # noqa: F401
        return True
    except ImportError:
        pass
    bin_path = shutil.which("yt-dlp") or os.path.expanduser("~/.guix-home/profile/bin/yt-dlp")
    if not bin_path or not os.path.exists(bin_path):
        return False
    try:
        text = open(bin_path, "r", encoding="utf-8", errors="ignore").read(16384)
    except OSError:
        return False
    m = re.search(r'PYTHONPATH="([^"]+)"', text)
    if m:
        for p in m.group(1).split(":"):
            if p and p not in sys.path:
                sys.path.insert(0, p)
    try:
        import yt_dlp  # noqa: F401
        return True
    except ImportError:
        return False


def format_string(max_height=1440):
    """VP9 SDR up to max_height with Opus, then H.264 up to 1080p, never AV1."""
    mh = int(max_height or 1440)
    return (
        f"bestvideo[vcodec^=vp9][height<={mh}][dynamic_range!=HDR]+bestaudio[acodec^=opus]"
        f"/bestvideo[vcodec^=avc1][height<={min(1080, mh)}]+bestaudio"
        "/best[vcodec!^=av01]"
    )


def hls_format_string(max_height=1440):
    """Fallback HLS format when direct HTTPS returns 403 (e.g. VEVO/music)."""
    mh = int(max_height or 1440)
    return (
        f"bestvideo[vcodec^=vp9][height<={mh}][dynamic_range!=HDR][protocol*=m3u8]+bestaudio[protocol*=m3u8]"
        f"/bestvideo[vcodec^=avc1][height<={min(1080, mh)}][protocol*=m3u8]+bestaudio[protocol*=m3u8]"
        "/best[protocol*=m3u8][vcodec!^=av01]"
        f"/{format_string(mh)}"
    )


def build_edl(urls):
    """Build an mpv edl:// URL for one or more stream URLs (video + audio)."""
    urls = [u for u in urls if u]
    if not urls:
        return None
    if len(urls) == 1:
        return urls[0]
    parts = []
    for u in urls:
        b = u.encode("utf-8")
        parts.append(f"!new_stream;!no_clip;!no_chapters;%{len(b)}%{u}")
    return "edl://" + ";".join(parts)


def placeholder_title(title):
    """Whether TITLE is yt-dlp's placeholder when initial_data was skipped."""
    return not title or bool(re.match(r"^youtube video #[A-Za-z0-9_-]{11}$", title.strip()))


def extract_entry(info, fallback_title=None):
    """Turn a yt_dlp info dict into {stream_url, title, user_agent, probe_url, headers}."""
    rf = info.get("requested_formats") or [info]
    urls = [f.get("url") for f in rf if f.get("url")]
    stream_url = build_edl(urls)
    if not stream_url:
        return None
    headers = dict(rf[0].get("http_headers") or info.get("http_headers") or {})
    title = info.get("title") or ""
    if placeholder_title(title) and fallback_title:
        title = fallback_title
    # Probe audio (last) stream when separate, as 403s frequently hit it first.
    probe_url = urls[-1]
    return {
        "stream_url": stream_url,
        "title": title,
        "user_agent": headers.get("User-Agent", ""),
        "probe_url": probe_url,
        "headers": headers,
        "format_id": info.get("format_id", ""),
    }


def fetch_oembed_title(url, timeout=1.5):
    """Fast (~45 ms) title lookup run in parallel with extraction."""
    try:
        oembed = f"https://www.youtube.com/oembed?url={urllib.request.quote(url, safe='')}&format=json"
        req = urllib.request.Request(oembed, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8", "ignore")).get("title")
    except Exception:
        return None


def probe_playable(url, headers, timeout=4.0):
    """True when a 1-byte Range request does not return HTTP 403."""
    if not url or not url.startswith(("http://", "https://")):
        return True
    req_headers = dict(headers or {})
    req_headers["Range"] = "bytes=0-0"
    req = urllib.request.Request(url, headers=req_headers)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status in (200, 206)
    except urllib.error.HTTPError as e:
        return e.code != 403
    except Exception:
        # Network blip: let mpv try it rather than forcing a slow fallback.
        return True


class PersistentNodeWorker:
    """One long-lived node process evaluating yt-dlp's EJS challenge solver."""

    def __init__(self):
        self._lock = threading.Lock()
        self._proc = None

    def _ensure(self, lib_code, core_code):
        if self._proc is not None and self._proc.poll() is None:
            return self._proc
        bootstrap = (
            lib_code
            + "\nObject.assign(globalThis, lib);\n"
            + core_code
            + "\nconst rl = require('readline').createInterface({input: process.stdin, crlfDelay: Infinity});\n"
            + "rl.on('line', (line) => {\n"
            + "  try { process.stdout.write(JSON.stringify(jsc(JSON.parse(line))) + '\\n'); }\n"
            + "  catch (e) { process.stdout.write(JSON.stringify({type: 'error', error: String(e)}) + '\\n'); }\n"
            + "});\n"
        )
        node_bin = shutil.which("node") or os.path.expanduser("~/.guix-home/profile/bin/node")
        self._proc = subprocess.Popen(
            [node_bin, "-e", bootstrap],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            bufsize=1,
        )
        return self._proc

    def run(self, lib_code, core_code, payload_json):
        with self._lock:
            for attempt in range(2):
                proc = self._ensure(lib_code, core_code)
                try:
                    proc.stdin.write(payload_json + "\n")
                    proc.stdin.flush()
                    line = proc.stdout.readline()
                    if line:
                        return line
                except OSError:
                    pass
                self.close()
            raise RuntimeError("persistent node EJS worker failed")

    def close(self):
        if self._proc is not None:
            try:
                self._proc.terminate()
                self._proc.wait(timeout=2)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
            self._proc = None


class Resolver:
    """Warm YouTube resolver with in-memory cache and atomic resolved.json."""

    TTL_S = 1200  # 20 minutes (YouTube URLs last ~6 h)
    MAX_ENTRIES = 32

    def __init__(self, resolved_file):
        self.resolved_file = resolved_file
        self._lock = threading.Lock()
        self._cache = {}
        self._visitor_data = None
        self._visitor_at = 0.0
        self._fast_ydls = {}
        self._fallback_ydls = {}
        self._node = PersistentNodeWorker()
        self._pool = ThreadPoolExecutor(max_workers=2)
        self._patched = False

    def _init_ytdlp(self):
        if self._patched:
            return
        if not add_ytdlp_sys_path():
            raise RuntimeError("yt_dlp Python module not found")
        from yt_dlp.extractor.youtube.jsc._builtin.ejs import EJSBaseJCP
        from yt_dlp.extractor.youtube.jsc._builtin.node import NodeJCP

        EJSBaseJCP._ENABLE_PREPROCESSED_PLAYER_CACHE = True
        worker = self._node

        def fast_construct(jcp, player, preprocessed, requests):
            json_requests = [
                {"type": r.type.value, "challenges": r.input.challenges} for r in requests
            ]
            data = (
                {"type": "preprocessed", "preprocessed_player": player, "requests": json_requests}
                if preprocessed
                else {
                    "type": "player",
                    "player": player,
                    "requests": json_requests,
                    "output_preprocessed": True,
                }
            )
            return json.dumps(data)

        def fast_run(jcp, stdin):
            return worker.run(jcp._lib_script.code, jcp._core_script.code, stdin)

        EJSBaseJCP._construct_stdin = fast_construct
        NodeJCP._run_js_runtime = fast_run
        self._patched = True

    def _make_ydl(self, opts):
        from yt_dlp import YoutubeDL
        from yt_dlp.extractor.youtube import YoutubeIE

        ydl = YoutubeDL(opts, auto_init=False)
        ydl.add_info_extractor(YoutubeIE(ydl))
        return ydl

    def _fetch_visitor_data(self, force=False):
        if not force and self._visitor_data and (time.time() - self._visitor_at) < 3600:
            return self._visitor_data
        req = urllib.request.Request(
            "https://www.youtube.com/sw.js_data",
            headers={"User-Agent": "Mozilla/5.0"},
        )
        with urllib.request.urlopen(req, timeout=5) as r:
            body = r.read().decode("utf-8", "ignore")
        m = re.search(r'"(Cgt[A-Za-z0-9_%-]+)"', body)
        if m:
            self._visitor_data = m.group(1)
            self._visitor_at = time.time()
            self._fast_ydls.clear()
        return self._visitor_data

    def warmup(self):
        try:
            self._init_ytdlp()
            self._fetch_visitor_data()
        except Exception:
            pass

    def _fast_ydl(self, max_height, visitor_data):
        key = (int(max_height), visitor_data)
        ydl = self._fast_ydls.get(key)
        if ydl is None:
            ydl = self._make_ydl({
                "format": format_string(max_height),
                "quiet": True,
                "no_warnings": True,
                "noplaylist": True,
                "js_runtimes": {"node": {}},
                "remote_components": ["ejs:github"],
                "extractor_args": {
                    "youtube": {
                        "player_client": ["tv_samsung"],
                        "player_skip": ["webpage", "configs", "initial_data"],
                        "skip": ["hls", "translated_subs"],
                        **({"visitor_data": [visitor_data]} if visitor_data else {}),
                    }
                },
            })
            self._fast_ydls[key] = ydl
        return ydl

    def _fallback_ydl(self, max_height):
        key = int(max_height)
        ydl = self._fallback_ydls.get(key)
        if ydl is None:
            ydl = self._make_ydl({
                "format": hls_format_string(max_height),
                "quiet": True,
                "no_warnings": True,
                "noplaylist": True,
                "js_runtimes": {"node": {}},
                "remote_components": ["ejs:github"],
                "extractor_args": {"youtube": {"skip": ["translated_subs"]}},
            })
            self._fallback_ydls[key] = ydl
        return ydl

    def _write_resolved(self):
        if not self.resolved_file:
            return
        now = time.time()
        fresh = {
            u: {
                "stream_url": e["stream_url"],
                "title": e["title"],
                "user_agent": e["user_agent"],
                "expires_at": e["expires_at"],
            }
            for u, e in sorted(self._cache.items(), key=lambda kv: kv[1]["at"], reverse=True)[: self.MAX_ENTRIES]
            if e["expires_at"] > now
        }
        os.makedirs(os.path.dirname(self.resolved_file), exist_ok=True)
        tmp = f"{self.resolved_file}.{os.getpid()}.tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(fresh, f)
        os.replace(tmp, self.resolved_file)

    def resolve(self, url, max_height=1440, hint_title=None):
        now = time.time()
        with self._lock:
            cached = self._cache.get(url)
            if cached and cached["expires_at"] > now:
                self._write_resolved()
                return {"ok": True, "cached": True, **cached}

        t0 = time.monotonic()
        title_fut = self._pool.submit(fetch_oembed_title, url)
        entry = None
        path = "fast"

        with self._lock:
            self._init_ytdlp()
            vd = self._fetch_visitor_data()
            try:
                info = self._fast_ydl(max_height, vd).extract_info(url, download=False)
                cand = extract_entry(info)
                if cand and probe_playable(cand["probe_url"], cand["headers"]):
                    entry = cand
            except Exception:
                # Try refreshing visitor_data once before full fallback.
                try:
                    vd = self._fetch_visitor_data(force=True)
                    info = self._fast_ydl(max_height, vd).extract_info(url, download=False)
                    cand = extract_entry(info)
                    if cand and probe_playable(cand["probe_url"], cand["headers"]):
                        entry = cand
                except Exception:
                    entry = None

            if entry is None:
                path = "fallback"
                info = self._fallback_ydl(max_height).extract_info(url, download=False)
                entry = extract_entry(info)

            if entry is None:
                return {"ok": False, "error": "no playable stream"}

            oembed_title = None
            try:
                oembed_title = title_fut.result(timeout=0.15)
            except Exception:
                pass
            if placeholder_title(entry.get("title")):
                entry["title"] = oembed_title or hint_title or entry.get("title") or ""

            rec = {
                "stream_url": entry["stream_url"],
                "title": entry["title"],
                "user_agent": entry["user_agent"],
                "format_id": entry.get("format_id", ""),
                "path": path,
                "ms": int((time.monotonic() - t0) * 1000),
                "at": time.time(),
                "expires_at": time.time() + self.TTL_S,
            }
            self._cache[url] = rec
            self._write_resolved()
            return {"ok": True, "cached": False, **rec}

    def close(self):
        self._node.close()
        self._pool.shutdown(wait=False)


def serve(sock_path, resolved_file):
    os.makedirs(os.path.dirname(sock_path), exist_ok=True)
    if os.path.exists(sock_path):
        os.unlink(sock_path)
    resolver = Resolver(resolved_file)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(sock_path)
    os.chmod(sock_path, 0o600)
    srv.listen(16)

    stop = threading.Event()

    def handle_sig(*_):
        stop.set()
        try:
            srv.close()
        except OSError:
            pass

    signal.signal(signal.SIGTERM, handle_sig)
    signal.signal(signal.SIGINT, handle_sig)

    # Warm up yt_dlp + visitor_data in the background so the first video is fast too.
    threading.Thread(target=resolver.warmup, daemon=True).start()

    def handle_client(conn):
        with conn:
            f = conn.makefile("rwb")
            for raw in f:
                if not raw.strip():
                    continue
                try:
                    req = json.loads(raw.decode("utf-8"))
                    op = req.get("op")
                    if op == "ping":
                        resp = {"ok": True}
                    elif op == "resolve":
                        resp = resolver.resolve(
                            req["url"],
                            max_height=req.get("max_height", 1440),
                            hint_title=req.get("title"),
                        )
                    else:
                        resp = {"ok": False, "error": f"unknown op {op}"}
                except Exception as e:
                    resp = {"ok": False, "error": str(e)}
                f.write((json.dumps(resp) + "\n").encode("utf-8"))
                f.flush()

    try:
        while not stop.is_set():
            try:
                conn, _ = srv.accept()
            except OSError:
                break
            threading.Thread(target=handle_client, args=(conn,), daemon=True).start()
    finally:
        resolver.close()
        try:
            if os.path.exists(sock_path):
                os.unlink(sock_path)
        except OSError:
            pass


def main():
    args = sys.argv[1:]
    if len(args) >= 3 and args[0] == "serve":
        serve(args[1], args[2])
    elif len(args) >= 2 and args[0] == "resolve":
        r = Resolver(args[2] if len(args) > 2 else None)
        try:
            print(json.dumps(r.resolve(args[1])))
        finally:
            r.close()
    else:
        print("usage: yt_resolve.py serve SOCKET RESOLVED_JSON | resolve URL [RESOLVED_JSON]", file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
