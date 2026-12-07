# netem

The network links rex-netem and varv-netem put between their clients and
servers: `netem/shaper.py` (netem profiles, the userspace `Shaper` and the
`tc netem` `KernelNetem` backend), `netem/relay.py` (the byte relay
`KernelNetem` runs) and `netem/cases.py` (the JSON repro case format).
segel's netem harness, in the segel repo under test/netem, keeps its own copy
of the shaper and relay.

The harnesses put this directory on PYTHONPATH (`from netem.shaper import
Shaper`) and share the venv in ~/.cache/netem/venv (hegeltest and pytest).
