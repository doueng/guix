#!/usr/bin/env python3
"""Builds the app and puts it on the iPhone over Tailscale, without a cable or a Mac.

Pair once over USB; every later step reaches the phone at its tailnet address. The route is the one
measured in github.com/joshuaswarren/omarchy-apple-dev docs/OVER-TAILNET.md: the phone's
RemotePairing port answers a paired host from any address, while lockdownd does not.
"""

import argparse
import asyncio
import os
import plistlib
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
HOME = Path(os.environ.get("AGENTS_IOS_HOME", Path.home() / ".local/share/agents-ios"))
RECORDS = Path.home() / ".local/share/pymobiledevice3"
PORTS = range(49152, 49168)
BUNDLE = "dev.engstrand.agents"


def use_venv():
    """Continues in the interpreter that has pymobiledevice3, whichever one started this file."""
    try:
        import pymobiledevice3  # noqa: F401
    except ImportError:
        python = HOME / "pmd3/bin/python"
        if not python.exists() or Path(sys.prefix) == HOME / "pmd3":
            sys.exit("pymobiledevice3 is not installed: run tools/setup-linux-ios.sh")
        os.execv(python, [str(python), *sys.argv])


def pmd3(*args, **options):
    return subprocess.run([sys.executable, "-m", "pymobiledevice3", *map(str, args)], check=True, **options)


def pair(_):
    use_venv()
    from pymobiledevice3.pair_records import generate_host_id

    pmd3("lockdown", "remotepairing", "--pair", stdout=subprocess.DEVNULL)
    records = sorted(RECORDS.glob("remote_*.plist"))
    if not records:
        sys.exit(f"the phone paired, but no record appeared in {RECORDS}")
    for path in records:
        record = plistlib.loads(path.read_bytes())
        # The phone ties the key to the host's name; pinned, the record also works on another host.
        record.setdefault("host_identifier", generate_host_id())
        path.write_bytes(plistlib.dumps(record))
        path.chmod(0o600)
        print(f"{path}")


def build(args):
    env = HOME / "env"
    if not (ROOT / "Sources/CSQLite/vendor/sqlite3.c").exists():
        subprocess.run([sys.executable, str(ROOT / "tools/fetch-sqlite.py")], check=True)
    command = ["xtool", "dev", "build", "--configuration", args.configuration, "--ipa"]
    if not args.unsigned:
        command.append("--sign")
    subprocess.run([*([str(env)] if env.exists() else []), *command], check=True, cwd=ROOT)
    print(newest_ipa())


def newest_ipa():
    found = sorted((ROOT / "xtool").glob("*.ipa"), key=lambda p: p.stat().st_mtime)
    if not found:
        sys.exit("no .ipa in xtool/: run tools/deploy-tailnet.py build")
    return found[-1]


def bundle_id(ipa):
    """The id the phone will know the app by: free signing puts a prefix before the one in xtool.yml."""
    with zipfile.ZipFile(ipa) as archive:
        for name in archive.namelist():
            parts = name.split("/")
            if len(parts) == 3 and parts[0] == "Payload" and parts[1].endswith(".app") and parts[2] == "Info.plist":
                found = plistlib.loads(archive.read(name))["CFBundleIdentifier"]
                if not found.endswith(BUNDLE):
                    sys.exit(f"{ipa} is {found}, not {BUNDLE}")
                return found
    sys.exit(f"{ipa} holds no app")


def pick_udid(udid):
    found = [p.stem.removeprefix("remote_") for p in RECORDS.glob("remote_*.plist")]
    if udid:
        return udid
    if len(found) != 1:
        sys.exit(f"{len(found)} pairing records in {RECORDS}: " + ("name one with --udid" if found else "run pair first"))
    return found[0]


class Tunnel:
    """The CoreDevice tunnel, held by a root child because it makes a network device."""

    def __init__(self, args):
        self.command = [
            "sudo", "env", f"HOME={Path.home()}", sys.executable, str(Path(__file__).resolve()), "tunnel",
            args.host, "--udid", pick_udid(args.udid), *(["--port", str(args.port)] if args.port else []),
        ]  # fmt: skip

    def __enter__(self):
        subprocess.run(["sudo", "-v"], check=True)
        self.child = subprocess.Popen(self.command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        for line in self.child.stdout:
            word, *address = line.split() or [""]
            if word == "RSD":
                return address
        sys.exit("no tunnel: is the phone unlocked, on the tailnet, and paired?")

    def __exit__(self, *_):
        # The child runs as root and cannot be signalled from here; it leaves when its input closes.
        self.child.stdin.close()
        self.child.wait(timeout=20)


def tunnel(args):
    use_venv()
    from pymobiledevice3.remote.common import TunnelProtocol
    from pymobiledevice3.remote.tunnel_service import RemotePairingTunnelService, start_tunnel_over_remotepairing

    async def service():
        last = None
        for port in [args.port] if args.port else PORTS:
            candidate = RemotePairingTunnelService(args.udid, args.host, port)
            try:
                await asyncio.wait_for(candidate.connect(autopair=False), timeout=20)
                return candidate
            except (OSError, TimeoutError, asyncio.TimeoutError) as error:
                last = error
        sys.exit(f"no RemotePairing service answered on {args.host}: {last!r}")

    async def hold():
        async with start_tunnel_over_remotepairing(await service(), protocol=TunnelProtocol.TCP) as opened:
            print(f"RSD {opened.address} {opened.port}", flush=True)
            await asyncio.get_running_loop().run_in_executor(None, sys.stdin.buffer.read)

    asyncio.run(hold())


def deploy(args):
    use_venv()
    ipa = args.ipa or newest_ipa()
    app = bundle_id(ipa)
    with Tunnel(args) as (host, port):
        rsd = ["--rsd", host, port]
        pmd3("apps", "install", ipa, *rsd)
        if args.console:
            launch = ["developer", "dvt", "launch", app, "--stream", *rsd]
            try:
                pmd3(*launch, timeout=args.console, env={**os.environ, "PYTHONUNBUFFERED": "1"})
            except subprocess.TimeoutExpired:
                print(f"{app} was still running after {args.console} s")
        else:
            pmd3("developer", "dvt", "launch", app, *rsd)
        if args.screenshot:
            pmd3("developer", "dvt", "screenshot", args.screenshot, *rsd)
    print(f"{app} is on {args.host}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(required=True, metavar="pair | build | deploy")

    def command(name, run, text):
        c = commands.add_parser(name, help=text, description=text)
        c.set_defaults(run=run)
        return c

    command("pair", pair, "once, with the phone on USB: make the pairing record the wireless route uses")
    c = command("build", build, "build and sign the .ipa with xtool")
    c.add_argument("--configuration", choices=("debug", "release"), default="release")
    c.add_argument("--unsigned", action="store_true", help="skip signing; the phone refuses such a build")
    d = command("deploy", deploy, "install and launch over the tailnet")
    d.add_argument("--ipa", type=Path, help="default: the newest one that build made")
    d.add_argument("--screenshot", type=Path, metavar="PNG", help="save the phone's screen after the launch")
    d.add_argument("--console", type=int, nargs="?", const=20, metavar="SECONDS", help="print the app's output (default 20)")
    t = command("tunnel", tunnel, "hold the tunnel until input closes (deploy runs this as root)")
    for c in (d, t):
        c.add_argument("host", metavar="TAILNET_IP", help="the phone's address in tailscale status")
        c.add_argument("--port", type=int, help=f"RemotePairing port (default: scan {PORTS[0]}-{PORTS[-1]})")
        c.add_argument("--udid", help="needed when more than one phone is paired")
    args = parser.parse_args()
    args.run(args)


if __name__ == "__main__":
    main()
