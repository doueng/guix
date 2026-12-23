"""moonshine-mini: Moonshine speech recognition with eko's command line."""

import argparse
import os
import sys


def parser():
    top = argparse.ArgumentParser(prog="moonshine-mini", description=__doc__)
    commands = top.add_subparsers(dest="command", required=True)

    get = commands.add_parser("download", help="install Moonshine's published ONNX files")
    get.add_argument("model", nargs="?", default="tiny", choices=["tiny", "base", "small"])
    get.add_argument("--quant", default="int8", choices=["int8", "fp32"])

    def model_flags(command):
        command.add_argument(
            "--model",
            default=os.environ.get("MOONSHINE_MINI_MODEL") or "tiny",
            help="tiny, base, small, tiny-fp32, base-fp32 or any name under "
            "~/.local/share/moonshine-mini (default: $MOONSHINE_MINI_MODEL, else tiny)",
        )
        command.add_argument("--model-dir", help="a model directory, instead of --model")

    say = commands.add_parser("transcribe", help="16 kHz mono s16 WAV to text")
    model_flags(say)
    say.add_argument("files", nargs="+", metavar="FILE.wav")

    talk = commands.add_parser("dictation", help="push-to-talk, as eko does it")
    talk.add_argument("action", choices=["start", "stop", "toggle"])
    talk.add_argument(
        "--print",
        action="store_true",
        dest="printing",
        help="print the text instead of typing it; exit 4 if nothing was said",
    )
    model_flags(talk)

    compare = commands.add_parser("bench", help="compare models, and eko, over a directory")
    compare.add_argument("directory", metavar="DIR")
    compare.add_argument("--models", default="tiny", help="comma-separated names or paths")
    compare.add_argument("--with-eko", action="store_true")
    compare.add_argument(
        "--all",
        action="store_true",
        dest="everything",
        help="training clips too, not only held-out",
    )
    return top


def peak_rss_mib():
    with open("/proc/self/status") as status:
        return next(int(s.split()[1]) for s in status if s.startswith("VmHWM")) // 1024


def transcribe(directory, files):
    from . import wav
    from .model import Model

    model, failed = Model(directory), False
    for file in files:
        try:
            audio = wav.read(file)
        except (OSError, wav.BadWav) as error:
            print(f"{file}: {error}", file=sys.stderr)
            failed = True
            continue
        result = model.transcribe(audio)
        print(result.text, flush=True)
        total = result.encode_ms + result.decode_ms
        print(
            f"{file}: {len(audio) / wav.RATE:.2f}s audio, load {model.load_ms:.0f}ms, "
            f"encode {result.encode_ms:.0f}ms, decode {result.decode_ms:.0f}ms, "
            f"total {total:.0f}ms, rss {peak_rss_mib()} MiB",
            file=sys.stderr,
            flush=True,
        )
    return int(failed)


def main(argv=None):
    args = parser().parse_args(argv)
    from . import models

    if args.command == "download":
        print(models.download(args.model, args.quant))
        return 0
    if args.command == "bench":
        from . import bench

        names = [n for n in args.models.split(",") if n]
        print(bench.table(bench.run(args.directory, names, args.with_eko, args.everything)))
        return 0
    if args.command == "dictation":
        from . import dictation

        # Only a session needs the model, so a stop works without one.
        needs_model = args.action != "stop"
        directory = models.directory(args.model_dir or args.model) if needs_model else None
        return dictation.run(args.action, args.printing, directory)
    return transcribe(models.directory(args.model_dir or args.model), args.files)


def cli():
    try:
        return main()
    except KeyboardInterrupt:
        return 130
    except Exception as error:
        if os.environ.get("MOONSHINE_MINI_DEBUG"):
            raise
        print(f"moonshine-mini: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(cli())
