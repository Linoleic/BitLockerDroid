#!/usr/bin/env python3
"""Run BitLockerDroid Benchmark v2 experiments over ADB or regenerate reports offline."""

import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import sys

if __package__:
    from .bld.checkpoint import exclusive
    from .bld.resume import resume
    from .bld.benchmark import window_seed
    from .bld.client import AdbClient, CliError, PROFILE_ROUNDS, benchmark_extras
    from .bld.comparison import compare
    from .bld.evaluation import environment, evaluate, preview_plan
    from .bld.identity import installed_apk
    from .bld.regions import load_report
    from .bld.report import save_reports
    from .bld.stability import stability
else:
    from bld.checkpoint import exclusive
    from bld.resume import resume
    from bld.benchmark import window_seed
    from bld.client import AdbClient, CliError, PROFILE_ROUNDS, benchmark_extras
    from bld.comparison import compare
    from bld.evaluation import environment, evaluate, preview_plan
    from bld.identity import installed_apk
    from bld.regions import load_report
    from bld.report import save_reports
    from bld.stability import stability

DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "docs" / "validation" / "perf"


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    commands = parser.add_subparsers(dest="action", required=True)
    inspect = commands.add_parser("inspect", help="show environment and authorization", allow_abbrev=False)
    inspect.add_argument("--serial")
    report = commands.add_parser("report", help="regenerate Markdown and CSV from results.json", allow_abbrev=False)
    report.add_argument("input", type=Path)
    report.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT)

    spread = commands.add_parser("stability", help="analyze variation within one multi-batch experiment",
                                 allow_abbrev=False)
    spread.add_argument("input", type=Path)
    spread.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT)

    diff = commands.add_parser("compare", help="compare two completed results.json files offline", allow_abbrev=False)
    diff.add_argument("before", type=Path)
    diff.add_argument("after", type=Path)
    diff.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT)

    restart = commands.add_parser("resume", help="continue an interrupted results.json in place", allow_abbrev=False)
    restart.add_argument("input", type=Path)
    restart.add_argument("--serial")
    restart.add_argument("--timeout", type=int, default=900)
    restart.add_argument("--authorization-timeout", type=int, default=90)
    restart.add_argument("--write", action="store_true", help="required for an existing read/write run")
    restart.add_argument("--drop-page-cache", action="store_true", help="required for a cache-drop run")

    run = argparse.ArgumentParser(add_help=False)
    run.add_argument("--batches", type=int, default=1, help="repeat conditions in alternating order (1..30)")
    run.add_argument("--serial")
    run.add_argument("--mode", choices=("auto", "root", "non-root", "both"), default="auto",
                     help="both starts in the current mode; switching requires reauthorization")
    run.add_argument("--authorization-timeout", type=int, default=90, metavar="SECONDS")
    run.add_argument("--timeout", type=int, default=900, help="seconds per storage job (default 900)")
    run.add_argument("--profile", choices=PROFILE_ROUNDS, default="quick")
    run.add_argument("--samples", type=int, help="measured samples per condition, 1..30")
    warmup = run.add_mutually_exclusive_group()
    warmup.add_argument("--warmup", type=int, help="warmup rounds, 0..8")
    warmup.add_argument("--skip-warmup", dest="warmup", action="store_const", const=0, help=argparse.SUPPRESS)
    run.add_argument("--windows", choices=("repeat", "rotate"),
                     help="rotate by default for multi-batch storage runs; repeat for cache tests")
    run.add_argument("--avoid", type=Path, action="append", default=[], metavar="RESULTS_JSON",
                     help="avoid read regions from a previous report by volume GUID (repeatable, online)")
    run.add_argument("--seed", type=int, default=42)
    cache = run.add_mutually_exclusive_group()
    cache.add_argument("--drop-page-cache", action="store_true",
                       help="use su to drop clean Linux page cache once before each read-only job (default 0+1)")
    cache.add_argument("--skip-cache-drop", action="store_false", dest="drop_page_cache", help=argparse.SUPPRESS)
    access = run.add_mutually_exclusive_group()
    access.add_argument("--write", action="store_true", help="include temporary file writes and verification")
    access.add_argument("--read-only", action="store_false", dest="write", help="default")
    crypto = run.add_mutually_exclusive_group()
    crypto.add_argument("--crypto-only", action="store_true", help="compare hardware and software key stretching")
    crypto.add_argument("--compare-crypto", action="store_true", help="compare storage with acceleration on and off")
    crypto.add_argument("--no-compare-crypto", action="store_false", dest="compare_crypto", help=argparse.SUPPRESS)
    run.add_argument("--no-compare-pipeline", action="store_true", help=argparse.SUPPRESS)
    run.set_defaults(write=False, drop_page_cache=False, compare_crypto=False)
    volume = run.add_mutually_exclusive_group()
    volume.add_argument("--device-path", help="exact path or ID in the current mode")
    volume.add_argument("--volume-label", action="append", default=[],
                        help="exact label of an unlocked volume; repeat for multiple volumes")
    volume.add_argument("--all-volumes", action="store_true", help="select all currently unlocked test volumes")
    plan = commands.add_parser("plan", parents=[run], allow_abbrev=False,
                               help="preview workload and permissions without running jobs")
    plan.add_argument("--start-mode", choices=("root", "non-root"),
                      help="offline preview assuming this initial mode, without ADB")
    plan.add_argument("--volume-count", type=int, help="offline count for --all-volumes")
    run = commands.add_parser("run", parents=[run], help="run experiments (read-only by default)", allow_abbrev=False)
    run.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT, help="parent of the new report directory")
    args = parser.parse_args(argv)
    if args.action not in ("run", "plan"):
        return args
    if not 1 <= args.batches <= 30:
        parser.error("--batches must be 1..30")
    if args.action == "plan":
        if args.start_mode and args.serial:
            parser.error("offline preview cannot select an ADB device")
        if args.volume_count is not None and not (args.start_mode and args.all_volumes and args.volume_count > 0):
            parser.error("--volume-count needs --start-mode, --all-volumes and a positive count")
        if args.start_mode and args.all_volumes and args.volume_count is None:
            parser.error("offline --all-volumes needs --volume-count")
        if args.start_mode and args.device_path and args.mode not in ("auto", args.start_mode):
            parser.error("device paths cannot be used across modes")
    if args.timeout < 1 or args.authorization_timeout < 1:
        parser.error("timeouts must be positive")
    if args.device_path is not None and (not args.device_path.strip() or args.mode == "both"):
        parser.error("--device-path requires a nonempty target in --mode auto")
    if any(not label.strip() for label in args.volume_label):
        parser.error("--volume-label must not be blank")
    if len(set(args.volume_label)) != len(args.volume_label):
        parser.error("duplicate --volume-label")
    if args.crypto_only and (args.device_path or args.volume_label or args.all_volumes or
                             args.write or args.drop_page_cache or args.mode != "auto"):
        parser.error("--crypto-only cannot be combined with volume, mode, cache or write options")
    if args.windows is None:
        rotate = bool(args.avoid) or (args.batches > 1 and not args.crypto_only and not args.drop_page_cache)
        args.windows = "rotate" if rotate else "repeat"
    if args.avoid and (args.windows != "rotate" or getattr(args, "start_mode", None)):
        parser.error("--avoid requires online planning with rotating windows")
    if args.windows == "rotate" and (args.crypto_only or args.drop_page_cache):
        parser.error("--windows rotate requires a storage job with preserved page cache")
    if args.drop_page_cache:
        if args.write or args.warmup not in (None, 0) or args.samples not in (None, 1):
            parser.error("--drop-page-cache requires read-only, zero warmup and one sample")
        args.warmup, args.samples = 0, 1
    try:
        warm, samples = PROFILE_ROUNDS[args.profile]
        rounds = (args.warmup if args.warmup is not None else warm) + (args.samples or samples)
        window_seed(args.seed, args.windows, args.batches * (2 if args.mode == "both" else 1), rounds)
        benchmark_extras("validation", warmup=args.warmup, samples=args.samples, seed=args.seed)
    except CliError as exc:
        parser.error(str(exc))
    return args


def main(argv=None):
    args = parse_args(argv)
    try:
        if args.action == "resume":
            path = args.input.resolve(strict=True)
            if path.name != "results.json" or not path.is_file():
                raise CliError("Specify the original experiment results.json")
            with exclusive(path.parent):
                resume(AdbClient(args.serial), args, path.parent)
            print(path.parent / "report.md")
            return 0
        if args.action == "plan":
            print(json.dumps(preview_plan(args), ensure_ascii=False, indent=2))
            return 0
        if args.action == "inspect":
            client = AdbClient(args.serial)
            status = client.command("status")
            info = {"app": status, "apk": installed_apk(client), "environment": environment(client)}
            if status.get("authorized"):
                info.update(client.command("volume.list"))
                if "config.get" in status.get("commands", []):
                    info["config"] = client.command("config.get")
            print(json.dumps(info, ensure_ascii=False, indent=2))
            return 0
        directory = args.output_dir / datetime.now(timezone.utc).strftime("bld_%Y%m%d_%H%M%S_%fZ")
        if args.action in ("compare", "stability"):
            markdown = (compare(load_report(args.before), load_report(args.after))
                        if args.action == "compare" else stability(load_report(args.input)))
            directory.mkdir(parents=True, exist_ok=False)
            output = directory / ("comparison.md" if args.action == "compare" else "stability.md")
            output.write_text(markdown, encoding="utf-8")
            print(output)
            return 0
        if args.action == "report":
            data = load_report(args.input)
            save_reports(directory, data)
        else:
            print(f"Report directory: {directory}", flush=True)
            with exclusive(directory):
                evaluate(AdbClient(args.serial), args, directory)
        print(directory / "report.md")
        return 0
    except KeyboardInterrupt:
        print("Interrupted. Check bench status before retrying.", file=sys.stderr)
        return 130
    except (CliError, OSError, ValueError, KeyError, TypeError, AttributeError, ZeroDivisionError) as exc:
        print(f"Benchmark failed: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
