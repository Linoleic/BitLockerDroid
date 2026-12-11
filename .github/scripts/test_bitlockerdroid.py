import base64
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
import shlex
import subprocess
import unittest
from unittest.mock import patch

from tools import bitlockerdroid


SERIAL = "tablet.example:5555"
ROOT_VOLUME = "/dev/block/sdb1#6c1ea528-4128-4a42-95bc-5ed050df5a5d"
USB_VOLUME = "usb://2002/p5#6c1ea528-4128-4a42-95bc-5ed050df5a5d"
USB_DISK = "usb://2002"


def bundle(envelope):
    encoded = base64.urlsafe_b64encode(json.dumps(envelope).encode("utf-8"))
    return f"Result: Bundle[{{json_base64={encoded.decode('ascii').rstrip('=')}}}]"


class BitLockerDroidCommandTest(unittest.TestCase):
    def invoke(self, arguments, envelope):
        devices = f"List of devices attached\n{SERIAL}\tdevice\n"
        stdout, stderr = StringIO(), StringIO()
        with patch.object(bitlockerdroid.subprocess, "run") as run:
            run.side_effect = [
                subprocess.CompletedProcess([], 0, devices, ""),
                subprocess.CompletedProcess([], 0, bundle(envelope), ""),
            ]
            with redirect_stdout(stdout), redirect_stderr(stderr):
                exit_code = bitlockerdroid.main(["--serial", SERIAL, *arguments])
        self.assertEqual(run.call_count, 2)
        self.assertEqual(run.call_args_list[0].args[0], ["adb", "devices"])
        *prefix, shell = run.call_args.args[0]
        self.assertEqual(prefix, ["adb", "-s", SERIAL, "shell", "-T"])
        return exit_code, stdout.getvalue(), stderr.getvalue(), shlex.split(shell)

    def test_colon_in_usb_targets_survives_android_content_binding(self):
        for group, action, target in (
            ("volume", "unlock", USB_VOLUME),
            ("volume", "close", USB_VOLUME),
            ("device", "eject", USB_DISK),
            ("bench", "run", USB_VOLUME),
        ):
            with self.subTest(group=group, action=action):
                exit_code, _, stderr, command = self.invoke(
                    [group, action, target], {"ok": True, "data": {}}
                )
                self.assertEqual(exit_code, 0)
                self.assertEqual(stderr, "")
                self.assertEqual(command[:-1], [
                    "content", "call", "--uri", "content://com.bitlockerdroid.commands",
                    "--method", "adb_command", "--arg", f"{group}.{action}",
                    "--extra",
                ])
                # Android splits the typed binding at every colon.
                field, kind, encoded = command[-1].split(":")
                self.assertEqual((field, kind), ("target_base64", "s"))
                self.assertEqual(base64.urlsafe_b64decode(encoded).decode("utf-8"), target)

    def test_root_target_retains_plain_binding_and_literal_guid_separator(self):
        data = {"state": "waiting_for_user", "request_id": "test-request"}
        exit_code, stdout, stderr, command = self.invoke(
            ["volume", "unlock", ROOT_VOLUME], {"ok": True, "data": data}
        )
        self.assertEqual(exit_code, 0)
        self.assertEqual(json.loads(stdout), data)
        self.assertEqual(stderr, "")
        self.assertEqual(command[-2:], ["--extra", f"target:s:{ROOT_VOLUME}"])

    def test_benchmark_writes_require_explicit_option(self):
        envelope = {"ok": True, "data": {"job_id": "test-job"}}
        for options, expected_bindings in (
            ([], []),
            (["--write"], ["--extra", "write:b:true"]),
        ):
            with self.subTest(options=options):
                exit_code, _, stderr, command = self.invoke(
                    ["bench", "run", ROOT_VOLUME, "--samples", "3", *options], envelope
                )
                self.assertEqual(exit_code, 0)
                self.assertEqual(stderr, "")
                self.assertEqual(command[6:], [
                    "--arg", "bench.run",
                    "--extra", f"target:s:{ROOT_VOLUME}",
                    *expected_bindings,
                    "--extra", "samples:i:3",
                ])

    def test_provider_error_is_json_on_stderr_with_nonzero_exit(self):
        envelope = {
            "ok": False,
            "error": {
                "code": "CAPABILITY_REQUIRED",
                "message": "Write benchmarks are not authorized",
            },
        }
        exit_code, stdout, stderr, _ = self.invoke(
            ["bench", "run", ROOT_VOLUME, "--write"], envelope
        )
        self.assertEqual(exit_code, 1)
        self.assertEqual(stdout, "")
        self.assertEqual(json.loads(stderr), envelope)


if __name__ == "__main__":
    unittest.main()
