"""Runs properties from a printed seed and fails when a claimed state was never reached.

PROPS_SEED=N    replays a run
PROPS_SCALE=20  is the soak: that many times the examples
"""

import collections
import os
import random
import sys
import time

import hypothesis

SEED = int(os.environ.get("PROPS_SEED") or random.SystemRandom().randrange(1 << 32))
SCALE = int(os.environ.get("PROPS_SCALE") or 1)
PROPERTIES = []
_reached = collections.Counter()


def reached(label):
    _reached[label] += 1


def prop(examples, reach=()):
    """Registers a hypothesis test; `reach` names states that it must have visited."""

    def register(test):
        settings = hypothesis.settings(
            max_examples=examples * SCALE,
            deadline=None,
            database=None,
            suppress_health_check=list(hypothesis.HealthCheck),
        )
        PROPERTIES.append((test.__name__, hypothesis.seed(SEED)(settings(test)), reach))
        return test

    return register


def main(only=()):
    print(f"PROPS_SEED={SEED}", flush=True)
    for name, test, reach in PROPERTIES:
        if only and name not in only:
            continue
        _reached.clear()
        started = time.monotonic()
        test()
        if missed := [label for label in reach if not _reached[label]]:
            sys.exit(f"FAIL {name}: never reached {', '.join(missed)}")
        counts = ", ".join(f"{label} {_reached[label]}" for label in reach)
        print(f"ok {name} ({time.monotonic() - started:.1f}s) {counts}", flush=True)
