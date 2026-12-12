#!/usr/bin/env python3
"""Command line client for BitLockerDroid's Debug/Release ADB provider."""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
from tempfile import NamedTemporaryFile

if __package__:
    from .bld.client import PROFILE_ROUNDS, AdbClient, CliError, benchmark_extras
else:
    from bld.client import PROFILE_ROUNDS, AdbClient, CliError, benchmark_extras


CONFIG_VALUES = {
    "mode": ("root", "non-root"),
    "hardware-aes": ("on", "off"),
    "hardware-sha": ("on", "off"),
}


def _target(value: str) -> str:
    if not value:
        raise argparse.ArgumentTypeError("target ID must not be empty")
    return value


def _crypto_rounds(value: str) -> int:
    rounds = int(value)
    if not 1 <= rounds <= 1048576:
        raise argparse.ArgumentTypeError("rounds must be between 1 and 1048576")
    return rounds


def make_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Control BitLockerDroid through ADB")
    parser.add_argument("--serial", help="ADB device serial (required when multiple devices are online)")
    commands = parser.add_subparsers(dest="group", required=True)

    for command in ("status", "doctor"):
        sub = commands.add_parser(command)
        sub.set_defaults(command=command)

    auth = commands.add_parser("auth")
    auth_commands = auth.add_subparsers(dest="action", required=True)
    auth_commands.add_parser("status").set_defaults(command="auth.status")

    config = commands.add_parser("config")
    config_commands = config.add_subparsers(dest="action", required=True)
    get = config_commands.add_parser("get")
    get.add_argument("key", nargs="?", choices=CONFIG_VALUES, help="omit to show all settings")
    get.set_defaults(command="config.get")
    change = config_commands.add_parser("set", help="requires permission to change app settings")
    keys = change.add_subparsers(dest="key", required=True)
    for key, values in CONFIG_VALUES.items():
        sub = keys.add_parser(key)
        sub.add_argument("value", choices=values)
        sub.set_defaults(command="config.set")

    log = commands.add_parser("log")
    log_commands = log.add_subparsers(dest="action", required=True)
    export = log_commands.add_parser("export")
    export.add_argument("--output", type=Path, required=True, help="save the UTF-8 log to this path")
    export.set_defaults(command="log.export")

    device = commands.add_parser("device")
    device_commands = device.add_subparsers(dest="action", required=True)
    for action in ("list", "scan"):
        sub = device_commands.add_parser(action)
        sub.set_defaults(command=f"device.{action}")
    for action in ("info", "eject"):
        sub = device_commands.add_parser(action)
        sub.add_argument("target", type=_target)
        sub.set_defaults(command=f"device.{action}", target_arg=True)

    volume = commands.add_parser("volume")
    volume_commands = volume.add_subparsers(dest="action", required=True)
    listing = volume_commands.add_parser("list")
    listing.set_defaults(command="volume.list")
    for action in ("info", "unlock", "close"):
        sub = volume_commands.add_parser(action)
        sub.add_argument("target", type=_target)
        sub.set_defaults(command=f"volume.{action}", target_arg=True)

    bench = commands.add_parser("bench")
    bench_commands = bench.add_subparsers(dest="action", required=True)
    crypto = bench_commands.add_parser("crypto", help="benchmark BitLocker key stretching")
    crypto.add_argument("--rounds", type=_crypto_rounds, help="stretching rounds (1-1048576, default 1048576)")
    crypto.set_defaults(command="bench.crypto")
    run = bench_commands.add_parser("run", allow_abbrev=False)
    run.add_argument("target", type=_target)
    run.add_argument("--write", action="store_true", help="include write benchmarks")
    run.add_argument("--profile", choices=PROFILE_ROUNDS,
                     help="warmup + samples (default: quick): " + ", ".join(
                         f"{name} ({warmup} + {samples})"
                         for name, (warmup, samples) in PROFILE_ROUNDS.items()))
    run.add_argument("--warmup", type=int, help="override warmup count (0-8)")
    run.add_argument("--samples", type=int, help="override measured sample count (1-30)")
    run.add_argument("--seed", type=int, help="read window and random access seed (0-2147483647, default 42)")
    run.set_defaults(command="bench.run")
    for action in ("status", "cancel", "export"):
        sub = bench_commands.add_parser(action)
        if action == "status":
            sub.add_argument("job_id", type=_target, nargs="?", help="defaults to the latest job in this session")
        else:
            sub.add_argument("job_id", type=_target)
        if action == "export":
            sub.add_argument("--output", type=Path, help="write JSON to this path")
        sub.set_defaults(command=f"bench.{action}", job_arg=True)
    return parser


def export_log(client: AdbClient, output: Path) -> dict:
    # Publish only complete exports, including when access is revoked mid-transfer.
    offset = 0
    snapshot_id = None
    temporary = NamedTemporaryFile(dir=output.parent, delete=False)
    path = Path(temporary.name)
    try:
        with temporary:
            while True:
                extras = (f"offset:i:{offset}",)
                if snapshot_id is not None:
                    extras += (f"snapshot_id:s:{snapshot_id}",)
                page = client.command("log.export", extras)
                if snapshot_id is not None and page.get("snapshot_id", snapshot_id) != snapshot_id:
                    raise CliError("Log snapshot changed during export")
                text = page.get("text")
                if not isinstance(text, str):
                    raise CliError("Log export response is missing text")
                temporary.write(text.encode("utf-8"))
                next_offset = page.get("next_offset")
                if next_offset is None:
                    break
                if type(next_offset) is not int or next_offset <= offset or not text:
                    raise CliError("Invalid log export continuation offset")
                if snapshot_id is None:
                    snapshot_id = page.get("snapshot_id")
                    if not isinstance(snapshot_id, str) or not snapshot_id:
                        raise CliError("Missing log export snapshot ID")
                offset = next_offset
            size = temporary.tell()
        path.replace(output)
    finally:
        path.unlink(missing_ok=True)
    return {"output": str(output), "bytes": size}


def dispatch(args: argparse.Namespace, client: AdbClient) -> dict:
    if args.command == "log.export":
        return export_log(client, args.output)
    extras: list[str] = []
    if getattr(args, "target_arg", False):
        extras.append(f"target:s:{args.target}")
    if args.command in ("config.get", "config.set") and args.key is not None:
        extras.append(f"key:s:{args.key}")
        if args.command == "config.set":
            extras.append(f"value:s:{args.value}")
    if args.command == "bench.crypto" and args.rounds is not None:
        extras.append(f"rounds:i:{args.rounds}")
    if args.command == "bench.run":
        options = benchmark_extras(args.target, profile=args.profile, warmup=args.warmup,
                                   samples=args.samples, seed=args.seed, write=args.write)
        if any(value is not None for value in (args.profile, args.warmup, args.seed)):
            # Older providers silently ignore unknown extras, even on write jobs.
            version = client.command("status").get("benchmark_version")
            if type(version) is not int or version < 2:
                raise CliError("--profile, --warmup and --seed require benchmark engine v2 or later")
        return client.command("bench.run", options)
    if getattr(args, "job_arg", False) and args.job_id is not None:
        extras.append(f"job_id:s:{args.job_id}")
    return client.command(args.command, tuple(extras))


def main(argv: list[str] | None = None) -> int:
    parser = make_parser()
    args = parser.parse_args(argv)
    try:
        client = AdbClient(args.serial)
        data = dispatch(args, client)
        rendered = json.dumps(data, ensure_ascii=False, indent=2)
        if args.command == "bench.export" and args.output is not None:
            args.output.write_text(rendered + "\n", encoding="utf-8")
        print(rendered)
        return 0
    except CliError as error:
        if error.envelope is not None:
            print(json.dumps(error.envelope, ensure_ascii=False), file=sys.stderr)
        else:
            print(f"error: {error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
