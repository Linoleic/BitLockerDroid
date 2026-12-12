"""ADB transport and typed arguments for the BitLockerDroid command provider."""

from __future__ import annotations

import base64
import binascii
import json
import shlex
import subprocess


PACKAGE = "com.bitlockerdroid"
PROVIDER_URI = f"content://{PACKAGE}.commands"
ADB_TIMEOUT = 120
# Default (warmup, measured) rounds in Android BenchmarkPlan v2.
PROFILE_ROUNDS = {"quick": (1, 3), "standard": (3, 10)}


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
    def __init__(self, serial: str | None = None):
        self.serial = self._select_device(serial)

    @staticmethod
    def _run(args: list[str], timeout: float = ADB_TIMEOUT) -> str:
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

    def shell(self, command: str, timeout: float = ADB_TIMEOUT) -> str:
        return self._run(["adb", "-s", self.serial, "shell", "-T", command], timeout=timeout)

    def command(self, name: str, extras: tuple[str, ...] = (), timeout: float = ADB_TIMEOUT) -> dict:
        args = ["content", "call", "--uri", PROVIDER_URI, "--method", "adb_command",
                "--arg", name]
        for extra in extras:
            if extra.startswith("target:s:"):
                target = extra[len("target:s:"):]
                # Android's content CLI splits typed extras on every colon.
                if ":" in target:
                    encoded = base64.urlsafe_b64encode(target.encode("utf-8")).decode("ascii")
                    extra = f"target_base64:s:{encoded}"
            args.extend(("--extra", extra))
        return decode_bundle(self.shell(shlex.join(args), timeout=timeout))


def benchmark_extras(target: str, *, profile: str | None = None, warmup: int | None = None,
                     samples: int | None = None, seed: int | None = None,
                     write: bool = False) -> tuple[str, ...]:
    """Build bench.run arguments without overriding unspecified device defaults."""
    if not target or not target.strip():
        raise CliError("target ID must not be empty")
    extras = [f"target:s:{target}"]
    if type(write) is not bool:
        raise CliError("write must be a boolean")
    if write:
        extras.append("write:b:true")
    if profile is not None:
        if profile not in PROFILE_ROUNDS:
            raise CliError("--profile must be quick or standard")
        extras.append(f"profile:s:{profile}")
    for name, value, low, high in (
        ("warmup", warmup, 0, 8),
        ("samples", samples, 1, 30),
        ("seed", seed, 0, 2147483647),
    ):
        if value is not None:
            if type(value) is not int or not low <= value <= high:
                raise CliError(f"--{name} must be between {low} and {high}")
            extras.append(f"{name}:i:{value}")
    return tuple(extras)
