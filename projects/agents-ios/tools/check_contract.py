#!/usr/bin/env python3
"""Checks this app's files against the frozen AMP/1 contract in docs/amp1-wire-contract.md.

--write-golden writes the golden vectors that WireTests.swift and agents-gw's golden_test.zig both read.
The encoder here is built from the contract with struct, so it shares nothing with either of them.
"""

import argparse
import json
import os
import plistlib
import re
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).parent.parent
GOLDEN = Path("Tests/AgentsCoreTests/Fixtures/amp1-golden.json")
CONN, SEGMENT = 0x1122334455667788, 1175

# The public keys of RFC 8032, 7.1, tests 1 and 2, and what OpenSSL signed with their private halves.
PHONE = bytes.fromhex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
LAPTOP = bytes.fromhex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c")
HELLO_SIG = bytes.fromhex(
    "58e3371d7888b2d3f4c1b72006a1e8838680eb15ec65a77f49377a80387bf01c"
    "03fe25e0928b1086b352ec6aa93d2c942f1022f1c3eb9139fa9ea3cc022ccb00"
)
WELCOME_SIG = bytes.fromhex(
    "c3c49bb6f53c9fa700ec0ffe05d4f3a3ce05be8b8482ee62026189682427cf07"
    "47762cebdde1643df23188023437b373a60252eaebfd10d36ee31a0b8fb3d108"
)
BIOGATE_SIG = bytes.fromhex(
    "e8cc4fd1077b48e01bf74257c8ecbb0a12e2f4a4b9cb300d5b9e28f79291b199"
    "00d3a3d488cfdd3025534195cf5cbff74dbffde83604ec729d7245a9770b670e"
)


def frame(kind, flags, req, body):
    return struct.pack("<BBHI", kind, flags, req, len(body)) + body


def frames():
    # By hand, because two LZ4 encoders may pack one text differently: the letter a, a match of 194
    # one byte back, and the five literals a block must end with.
    run = bytes([0x1F]) + b"a" + struct.pack("<H", 1) + bytes([194 - 4 - 15]) + bytes([0x50]) + b"a" * 5
    rows = [("plain", 0x10, 0, 9, b"{}", b"{}"), ("error", 0x07, 6, 65535, b'{"error":"no"}', b'{"error":"no"}'), ("lz4", 0x12, 3, 0, b"a" * 200, run)]
    return [
        {"name": name, "type": kind, "flags": flags, "req": req, "body": body.hex(), "hex": frame(kind, flags, req, sent).hex()}
        for name, kind, flags, req, body, sent in rows
    ]


def ack(arrivals):
    """What a receiver answers to (offset, length) arrivals: a set of bytes, straight from the contract's words."""
    held = {at for offset, count in arrivals for at in range(offset, offset + count)}
    cum = next(at for at in range(1 << 20) if at not in held)
    sack = sum(1 << i for i in range(64) if held.issuperset(range(cum + i * SEGMENT, cum + (i + 1) * SEGMENT)))
    return {"arrivals": [list(a) for a in arrivals], "cum": cum, "sack": f"{sack:016x}"}


def biogate():
    challenge = {"id": "bg-7", "command": "guix system reconfigure ~/é.scm", "nonce": "c0ffee", "host": "laptop", "expires": 1766690060000}
    signed = b""
    for field in ("agents-biogate-v1", "approve", challenge["id"], challenge["nonce"], challenge["host"], challenge["command"]):
        signed += struct.pack("<I", len(field.encode())) + field.encode()
    answer = {"id": challenge["id"], "approve": True, "signature": BIOGATE_SIG.hex()}
    return {"challenge": challenge, "signed": signed.hex(), "key": PHONE.hex(), "answer": answer}


def golden():
    nonce = bytes(range(16))
    text = "é/plan".encode()
    row = struct.pack("<HHIIHH", 7, 1, 0xFF3D0F99, 0, 0x0011, len(text)) + text
    delta = struct.pack("<HQHHhhBBH", 81, 0x0102030405060708, 120, 40, -1, 39, 0x23, 2, 1) + row
    assert len(delta) - len(row) == 22
    log = frame(0x31, 2, 9, b"{}")
    payloads = {
        "hello": (0x01, PHONE + struct.pack("<Q", 1766690000123) + nonce + HELLO_SIG + struct.pack("<QHQ", 77, 3, 1 << 40)),
        "welcome": (0x02, LAPTOP + struct.pack("<Q", CONN) + nonce + WELCOME_SIG + struct.pack("<Q", 1766690000456)),
        "ping": (0x03, struct.pack("<Q", 123456789)),
        "pong": (0x04, struct.pack("<Q", 123456789)),
        "term_input": (0x10, struct.pack("<HIBH", 81, 1, 1, 3) + b"ls\r"),
        "term_ack": (0x11, struct.pack("<HQ", 81, 99)),
        "term_delta": (0x12, struct.pack("<I", 5) + delta),
        "term_delta_frag": (0x13, struct.pack("<QBB", 99, 1, 3) + bytes([1, 2, 3])),
        "term_sub": (0x14, struct.pack("<HB", 81, 1)),
        "stream_data": (0x20, struct.pack("<HIBH", 1, SEGMENT, 0, len(log)) + log),
        "stream_ack": (0x21, struct.pack("<HIQ", 3, 4096, 0x8000000000000005)),
    }
    lz4_flagged = struct.pack("<HBBQI", 0x414D, 1, 0x20, CONN, 42) + struct.pack("<HIBH", 1, SEGMENT, 2, len(log)) + log
    return {
        "dropped": [lz4_flagged.hex()],
        "packets": [
            {"name": name, "type": kind, "hex": (struct.pack("<HBBQI", 0x414D, 1, kind, CONN, 42) + body).hex()}
            for name, (kind, body) in payloads.items()
        ],
        "frames": frames(),
        "acks": [
            ack([(0, SEGMENT), (2 * SEGMENT, SEGMENT), (4000, 3000)]),
            # The last bit, and a segment just past it.
            ack([(64 * SEGMENT, SEGMENT), (63 * SEGMENT, SEGMENT)]),
            ack([(700, 1100), (0, 700), (3000, 10)]),
        ],
        "biogate": biogate(),
    }


def contract_tables(text):
    packets = {name.lower(): int(code, 16) for code, name in re.findall(r"`(0x[0-9a-fA-F]{2})` \*\*`(\w+)`\*\*", text)}
    packets["term_delta_frag"] = int(re.search(r"`(0x13)` `TERM_DELTA_FRAG`", text)[1], 16)
    opcodes = text[text.index("### Stream Message Opcodes") :]
    messages = {name.lower(): int(code, 16) for code, name in re.findall(r"`(0x[0-9A-F]{2})` `(\w+)`", opcodes)}
    kinds = {name: int(n) for n, name in re.findall(r"^\| `(\d+)` \| `(\w+)` \|", text, re.M)}
    flags = {name: int(bit, 16) for bit, name in re.findall(r"\(0x([0-9a-f]{2})\)`: `PHONE_FLAG_(\w+)`", text)}
    return packets, messages, kinds, flags


def swift_enum(source, name):
    body = re.search(r"public enum " + name + r": UInt8[^{]*\{(.*?)\n\}", source, re.S)[1]
    out, at = {}, 0
    for line in re.findall(r"^    case (.*)$", body, re.M):
        for item in line.split(","):
            m = re.match(r"\s*`?(\w+)`?(?:\s*=\s*(\w+))?", item)
            at = int(m[2], 0) if m[2] else at
            out[m[1]] = at
            at += 1
    return out


def snake(name):
    return re.sub(r"(?<!^)([A-Z])", r"_\1", name).lower()


def check_contract():
    text = (ROOT / "docs/amp1-wire-contract.md").read_text()
    packets, messages, kinds, flags = contract_tables(text)
    source = (ROOT / "Sources/AgentsCore/AmpCodec.swift").read_text()
    assert len(packets) == 11 and len(messages) == 35 and len(kinds) == 11 and len(flags) == 6, "the contract's tables did not parse"
    assert {snake(k): v for k, v in swift_enum(source, "AmpPacketType").items()} == packets
    assert {snake(k): v for k, v in swift_enum(source, "AmpMessage").items()} == messages
    assert swift_enum(source, "AppKind") == kinds
    bits = re.search(r"struct PhoneFlags.*?\n\}", source, re.S)[0]
    assert sorted(1 << int(b) for b in re.findall(r"rawValue: 1 << (\d)", bits)) == sorted(flags.values())
    assert json.loads((ROOT / GOLDEN).read_text()) == golden(), "run tools/check_contract.py --write-golden"
    assert {p["type"] for p in golden()["packets"]} == set(packets.values())


def check_project():
    lines = (ROOT / "xtool.yml").read_text().splitlines()
    xtool = dict(line.split(": ", 1) for line in lines if re.match(r"\w+: ", line))
    info_path = "Sources/AgentsApp/Resources/Info.plist"
    assert (xtool["version"], xtool["bundleID"], xtool["product"], xtool["infoPath"]) == ("1", "dev.engstrand.agents", "AgentsApp", info_path)
    info = plistlib.loads((ROOT / info_path).read_bytes())
    assert info["CADisableMinimumFrameDurationOnPhone"] is True
    assert info["NSFaceIDUsageDescription"] and info["NSLocalNetworkUsageDescription"]
    fonts = [line.strip()[2:] for line in lines if line.strip().startswith("- ")]
    assert [Path(f).name for f in fonts] == info["UIAppFonts"]
    assert all((ROOT / f).read_bytes()[:4] == b"\0\1\0\0" for f in fonts)
    package = (ROOT / "Package.swift").read_text()
    assert package.startswith("// swift-tools-version: 6.0\n") and ".package(" not in package


_COMMENT_RE = re.compile(r"//[^\n]*|/\*(?:.|\n)*?\*/")
_STRING_RE = re.compile(r'(#*)("""|")')


def balanced(path):
    """Brackets that pair up outside comments and strings: all the syntax check there is without a Swift compiler."""
    text, at, expected = path.read_text(), 0, []
    while at < len(text):
        want = expected[-1] if expected else ""
        if want.startswith('"'):
            escape = "\\" + want.strip('"')
            if text.startswith(want, at):
                expected.pop()
                at += len(want)
            elif text.startswith(escape + "(", at):
                expected.append(")")
                at += len(escape) + 1
            elif text.startswith(escape, at):
                at += len(escape) + 1
            elif text[at] == "\n" and not want.startswith('"""'):
                return False
            else:
                at += 1
        elif skip := _COMMENT_RE.match(text, at):
            at = skip.end()
        elif string := _STRING_RE.match(text, at):
            expected.append(string[2] + string[1])
            at = string.end()
        else:
            if text[at] in "([{":
                expected.append({"(": ")", "[": "]", "{": "}"}[text[at]])
            elif text[at] in ")]}" and (not expected or expected.pop() != text[at]):
                return False
            at += 1
    return not expected


def check_shader():
    path = ROOT / "Sources/AgentsMetal/TermShaders.metal"
    source = path.read_text()
    cell = re.search(r"struct GpuCell \{(.*?)\};", source, re.S)[1]
    sizes = {"ushort": 2, "uint": 4}
    fields = re.findall(r"(ushort|uint) (\w+);", cell)
    assert [name for _, name in fields] == ["glyph", "attrs", "fg", "bg", "col", "row"]
    assert sum(sizes[kind] for kind, _ in fields) == 16
    assert balanced(path)
    compiler = os.environ.get("CXX", "").split() or list(filter(None, map(shutil.which, ("clang++", "g++"))))[:1]
    if not compiler:
        print("no C++ compiler: only checked the shader's brackets")
        return
    # Metal is C++14 with vector types, so a C++ front end and a shim of those types catch most slips.
    shim = (ROOT / "tools/metal_shim.h").read_text()
    body = re.sub(r"\[\[.*?\]\]", "", source.replace("#include <metal_stdlib>", "").replace("using namespace metal;", ""))
    with tempfile.TemporaryDirectory() as folder:
        source = Path(folder, "shader.cpp")
        source.write_text(shim + body)
        # An object, not -fsyntax-only: zig c++ fails when no output appears.
        subprocess.run([*compiler, "-std=c++17", "-w", "-c", source, "-o", source.with_suffix(".o")], check=True)


def check_tools():
    deploy = [sys.executable, str(ROOT / "tools/deploy-tailnet.py")]
    for args in ([], ["pair"], ["build"], ["deploy"]):
        subprocess.run([*deploy, *args, "--help"], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(["bash", "-n", str(ROOT / "tools/setup-linux-ios.sh")], check=True)


def check_swift():
    for path in sorted(ROOT.glob("Sources/**/*.swift")) + sorted(ROOT.glob("Tests/**/*.swift")):
        assert balanced(path), f"{path}: brackets do not pair up"
    if not shutil.which("swift"):
        print("swift is not on PATH: skipped swift test")
        return
    with tempfile.TemporaryDirectory() as scratch:
        subprocess.run(["swift", "test", "--package-path", str(ROOT), "--scratch-path", scratch], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write-golden", action="store_true")
    if parser.parse_args().write_golden:
        (ROOT / GOLDEN).parent.mkdir(parents=True, exist_ok=True)
        (ROOT / GOLDEN).write_text(json.dumps(golden(), indent=1) + "\n")
        return
    for check in (check_contract, check_project, check_shader, check_tools, check_swift):
        check()
        print(f"ok {check.__name__}")


if __name__ == "__main__":
    main()
