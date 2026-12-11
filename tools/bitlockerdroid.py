#!/usr/bin/env python3
"""Command line client for BitLockerDroid's Debug/Release ADB provider."""

from __future__ import annotations

import argparse
import base64
import binascii
import json
from pathlib import Path
import shlex
import subprocess
import sys


PACKAGE = "com.bitlockerdroid"
PROVIDER_URI = f"content://{PACKAGE}.commands"
ADB_TIMEOUT = 120


class CliError(RuntimeError):
    def __init__(self, message: str, envelope: dict | None = None):
        super().__init__(message)
        self.envelope = envelope


def decode_bundle(stdout: str) -> dict:
    """Decode the JSON envelope returned in Android's Result: Bundle output."""
    text = stdout.strip()
    prefix = "Result: Bundle[{"
    suffix = "}]"
    if not text.startswith(prefix) or not text.endswith(suffix):
        raise CliError(f"Expected Result: Bundle response, received {text!r}")
    contents = text[len(prefix):-len(suffix)]
    key, separator, encoded = contents.partition("=")
    if not separator or key != "json_base64" or not encoded:
        raise CliError("Provider response is missing json_base64")
    try:
        raw = encoded.encode("ascii")
        raw += b"=" * (-len(raw) % 4)
        decoded = base64.urlsafe_b64decode(raw)
        envelope = json.loads(decoded.decode("utf-8"))
    except (UnicodeEncodeError, UnicodeDecodeError, binascii.Error, ValueError, json.JSONDecodeError) as error:
        raise CliError(f"Invalid provider JSON envelope: {error}") from error
    if not isinstance(envelope, dict) or type(envelope.get("ok")) is not bool:
        raise CliError("Provider JSON envelope must contain a boolean 'ok'")
    if envelope["ok"]:
        if not isinstance(envelope.get("data"), dict):
            raise CliError("Successful provider envelope must contain an object 'data'")
    else:
        error = envelope.get("error")
        if not isinstance(error, dict):
            raise CliError("Failed provider envelope must contain an object 'error'")
        code = error.get("code", "unknown")
        message = error.get("message", "Provider command failed")
        raise CliError(f"Provider error {code}: {message}", envelope)
    return envelope["data"]


class AdbClient:
    def __init__(self, serial: str | None):
        self.serial = self._select_device(serial)

    @staticmethod
    def _run(args: list[str], timeout: int = ADB_TIMEOUT) -> str:
        try:
            result = subprocess.run(args, capture_output=True, text=True,
                                    encoding="utf-8", errors="replace", timeout=timeout)
        except FileNotFoundError as error:
            raise CliError("adb executable was not found on PATH") from error
        except subprocess.TimeoutExpired as error:
            raise CliError(f"ADB command timed out after {timeout} seconds") from error
        stderr = [line for line in result.stderr.splitlines()
                  if line.strip() and not line.startswith(("* daemon not running", "* daemon started successfully"))]
        if result.returncode != 0 or stderr:
            detail = "\n".join(stderr) or result.stdout.strip()
            raise CliError(detail or f"ADB exited with status {result.returncode}")
        return result.stdout.strip()

    @classmethod
    def _select_device(cls, serial: str | None) -> str:
        output = cls._run(["adb", "devices"])
        rows = [line.split() for line in output.splitlines()[1:] if line.strip()]
        online = [row[0] for row in rows if len(row) >= 2 and row[1] == "device"]
        if serial:
            if serial not in online:
                raise CliError(f"ADB device {serial!r} is not connected and authorized")
            return serial
        if len(online) != 1:
            raise CliError("Connect one authorized ADB device or select it with --serial")
        return online[0]

    def command(self, command: str, extras: tuple[str, ...] = ()) -> dict:
        args = ["content", "call", "--uri", PROVIDER_URI, "--method", "adb_command",
                "--arg", command]
        for extra in extras:
            if extra.startswith("target:s:"):
                target = extra.removeprefix("target:s:")
                # Android's content CLI splits typed extras on every colon.
                if ":" in target:
                    encoded = base64.urlsafe_b64encode(target.encode("utf-8")).decode("ascii")
                    extra = f"target_base64:s:{encoded}"
            args.extend(("--extra", extra))
        shell_command = shlex.join(args)
        output = self._run(["adb", "-s", self.serial, "shell", "-T", shell_command])
        return decode_bundle(output)


def _target(value: str) -> str:
    if not value:
        raise argparse.ArgumentTypeError("target ID must not be empty")
    return value


def make_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Control BitLockerDroid through ADB")
    parser.add_argument("--serial", help="ADB device serial (required when multiple devices are online)")
    commands = parser.add_subparsers(dest="group", required=True)

    for command in ("status",):
        sub = commands.add_parser(command)
        sub.set_defaults(command=command)

    device = commands.add_parser("device")
    device_commands = device.add_subparsers(dest="action", required=True)
    for action in ("list", "scan"):
        sub = device_commands.add_parser(action)
        sub.set_defaults(command=f"device.{action}")
    eject = device_commands.add_parser("eject")
    eject.add_argument("target", type=_target)
    eject.set_defaults(command="device.eject", target_arg=True)

    volume = commands.add_parser("volume")
    volume_commands = volume.add_subparsers(dest="action", required=True)
    listing = volume_commands.add_parser("list")
    listing.set_defaults(command="volume.list")
    for action in ("unlock", "close"):
        sub = volume_commands.add_parser(action)
        sub.add_argument("target", type=_target)
        sub.set_defaults(command=f"volume.{action}", target_arg=True)

    bench = commands.add_parser("bench")
    bench_commands = bench.add_subparsers(dest="action", required=True)
    run = bench_commands.add_parser("run")
    run.add_argument("target", type=_target)
    run.add_argument("--write", action="store_true", help="include write benchmarks")
    run.add_argument("--samples", type=int, help="sample count")
    run.set_defaults(command="bench.run", target_arg=True)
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


def dispatch(args: argparse.Namespace, client: AdbClient) -> dict:
    extras: list[str] = []
    if getattr(args, "target_arg", False):
        extras.append(f"target:s:{args.target}")
    if args.command == "bench.run":
        if args.write:
            extras.append("write:b:true")
        if args.samples is not None:
            if not 1 <= args.samples <= 30:
                raise CliError("--samples must be between 1 and 30")
            extras.append(f"samples:i:{args.samples}")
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
        output_path = getattr(args, "output", None)
        if output_path is not None:
            output_path.write_text(rendered + "\n", encoding="utf-8")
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
