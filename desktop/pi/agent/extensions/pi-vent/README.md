# pi-vent

Vendored copy of [`@howaboua/pi-vent`](https://www.npmjs.com/package/@howaboua/pi-vent) v0.2.3, with one local change (below).

Upstream repository: https://github.com/IgorWarzocha/pi-vent

This shared global Pi extension adds the `vent` tool, which lets the agent report repeated or systemic workflow friction.

Unlike upstream, an entry goes to varv's central vent log, the one varv's Workers report to with `super-vent!`, so there is one list to review. The tool runs

    varv super vent! '{:text "[pi <cwd>] <trigger>: <thought>"}'

and returns the vent's id (`v123`). See the log with `varv super vents '{:status "open"}'` and close an entry with `varv super close-vent!`.

When `varv` is not on PATH, exits non-zero (its controller is down, say) or does not answer in 20 s, the entry is appended to `VENT.md` in the current workspace instead, and the tool's result says why. Entries in a `VENT.md` are not forwarded later. After a timeout the entry can be in both places.

The runtime entrypoint for Pi auto-discovery is `index.ts` in this directory.
