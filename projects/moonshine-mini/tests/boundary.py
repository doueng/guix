"""The command line without a model, numpy or ONNX Runtime: any Python 3.12 runs it.

python3 tests/boundary.py   (Bazel's boundary_test; properties.py runs it too)
"""

import os
import subprocess
import sys
import tempfile
from pathlib import Path

CLI = [sys.executable, "-m", "moonshine_mini"]


def cli(*args, **env):
    done = subprocess.run(
        [*CLI, *map(str, args)], capture_output=True, text=True, env={**os.environ, **env}
    )
    return done.returncode, done.stdout, done.stderr


def check_exits(table, **env):
    """Rows are (arguments, exit status, stdout). A failure gives its reason, not a traceback."""
    for args, status, out in table:
        got = cli(*args, **env)
        assert got[:2] == (status, out), (args, got)
        assert "Traceback" not in got[2], (args, got)
        assert not (status and status != 4) or got[2], (args, "failed without a reason")


def exit_codes():
    """What scripts such as spejare branch on, up to where a model is needed."""
    table = [
        ([], 2, ""),
        (["transcribe"], 2, ""),
        (["download", "huge"], 2, ""),
        (["download", "tiny", "--quant", "int4"], 2, ""),
        (["dictation", "pause"], 2, ""),
        (["download", "small", "--quant", "fp32"], 1, ""),
        (["transcribe", "--model", "absent", "any.wav"], 1, ""),
        (["dictation", "start", "--model", "absent"], 1, ""),
        (["dictation", "stop"], 0, ""),
        (["dictation", "stop", "--print"], 4, ""),
    ]
    with tempfile.TemporaryDirectory(prefix="moonshine-mini-boundary.") as scratch:
        nowhere = Path(scratch)
        check_exits(
            table,
            XDG_DATA_HOME=str(nowhere / "share"),
            MOONSHINE_MINI_SOCKET=str(nowhere / "no-session"),
        )
    print(f"ok exit_codes without a model ({len(table)} rows)", flush=True)


if __name__ == "__main__":
    exit_codes()
