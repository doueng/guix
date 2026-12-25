#!/usr/bin/env python3
"""Puts the SQLite amalgamation in Sources/CSQLite/vendor, because no Linux libsqlite3 links into an iOS binary."""

import argparse
import hashlib
import io
import sys
import urllib.request
import zipfile
from pathlib import Path

URL = "https://sqlite.org/2026/sqlite-amalgamation-3550000.zip"
SHA3_256 = "d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214"
VENDOR = Path(__file__).resolve().parent.parent / "Sources/CSQLite/vendor"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--zip", type=Path, help="use this archive instead of downloading it")
    given = parser.parse_args().zip
    data = given.read_bytes() if given else urllib.request.urlopen(URL, timeout=60).read()
    found = hashlib.sha3_256(data).hexdigest()
    if found != SHA3_256:
        sys.exit(f"SHA3-256 is {found}, not {SHA3_256}")
    VENDOR.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        folder = Path(URL).stem
        for name in ("sqlite3.h", "sqlite3.c"):
            (VENDOR / name).write_bytes(archive.read(f"{folder}/{name}"))
    print(f"wrote {VENDOR}")


if __name__ == "__main__":
    main()
