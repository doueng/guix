# agents-ios

The iPhone app for this laptop's agents: the varv inbox, agent sessions, a Kaj terminal, jj, docs,
heavy queues and Face ID approvals. UIKit, Metal and Network.framework, with no third-party Swift
packages. It talks AMP/1 (`docs/amp1-wire-contract.md`) to agents-gw over Tailscale, UDP port 8449.

| directory | what is in it | builds on Linux |
| --- | --- | --- |
| `Sources/AgentsCore` | codec, streams, predictive echo, inbox, palette, SQLite store | yes, and tested there |
| `Sources/AgentsNet` | UDP client, peer keys, Face ID signing | iOS SDK only |
| `Sources/AgentsMetal` | terminal renderer, glyph atlas, glass | iOS SDK only |
| `Sources/AgentsUI`, `Sources/AgentsApp` | the screens and the app | iOS SDK only |

Status: the iOS-only layers have been parsed but not yet compiled, because no iOS SDK was at hand when
they were written. Expect to fix compile errors on the first build.

## 1. Set up Linux (once)

    tools/setup-linux-ios.sh

It puts Swift 6.4.2, [joshuaswarren/xtool](https://github.com/joshuaswarren/xtool) and
pymobiledevice3 under `~/.local/share/agents-ios`, then says what is missing. On Guix, Swift runs in
a container, through `~/.local/share/agents-ios/env COMMAND`.

Apple serves the iOS SDK only to a signed-in account, so that step is yours. Download the Xcode 27.2
`.xip` (its Swift is also 6.4) from <https://developer.apple.com/download/all/?q=Xcode>, then:

    ~/.local/share/agents-ios/env xtool sdk install /path/to/Xcode_27.2.xip
    ~/.local/share/agents-ios/env xtool setup      # sign in; a free Apple ID works
    tools/setup-linux-ios.sh --check               # no line should say missing

omarchy-apple-dev also has an experimental mode without Xcode, which cuts link stubs from a
connected iPhone. It has no Swift overlay for UIKit or Metal, so it cannot build this app.

## 2. Pair the phone (once, over USB)

Unlock the phone, plug it in, tap Trust, turn on Developer Mode, and sign in to Tailscale on it.
The wireless route was measured on iOS 27; older versions need the cable
([OVER-TAILNET.md](https://github.com/joshuaswarren/omarchy-apple-dev/blob/main/docs/OVER-TAILNET.md)).

    tools/deploy-tailnet.py pair

This writes `~/.local/share/pymobiledevice3/remote_<udid>.plist`. It holds a private key, so treat it
like an SSH key.

## 3. Build and deploy over Tailscale

    tools/deploy-tailnet.py build
    tools/deploy-tailnet.py deploy 100.x.y.z       # the iOS line of `tailscale status`

- `deploy` asks for sudo, because the tunnel needs a TUN device.
- `--screenshot shot.png` saves the phone's screen after the launch.
- `--console 30` prints the app's output for 30 seconds.
- A free Apple ID signs for 7 days; build and deploy again after that.

`build` downloads the SQLite amalgamation first (`tools/fetch-sqlite.py`), because a Linux libsqlite3
cannot link into an iOS app.

## 4. Pair the app with agents-gw

Open System, then Pairing. Enter the laptop's tailnet address, port 8449 and the gateway's public key
(64 hex digits). The same sheet shows two keys to copy to the gateway: the phone key, which signs the
connection, and the approval key, which Face ID unlocks to sign a privileged command.

## Tests

    bazel test --config=fast //projects/agents-ios/...

This checks the wire constants against the contract, the golden packets, `xtool.yml`, `Info.plist`,
the shader (as C++, through `tools/metal_shim.h`) and the deploy tool's command line. Bazel's PATH has
no Swift on this laptop, so run the Swift tests with the toolchain from step 1:

    ~/.local/share/agents-ios/env swift test

`PROP_SEED=N` replays a failed property and `PROP_SCALE=20` soaks them. After a contract change, run
`tools/check_contract.py --write-golden`.
