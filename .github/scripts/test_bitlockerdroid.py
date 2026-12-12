import base64
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
import shlex
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import call, patch

from tools import bitlockerdroid, bld_cli
from tools.bld import client as transport


SERIAL = "tablet.example:5555"
ROOT_VOLUME = "/dev/block/sdb1#6c1ea528-4128-4a42-95bc-5ed050df5a5d"
USB_VOLUME = "usb://2002/p5#6c1ea528-4128-4a42-95bc-5ed050df5a5d"
USB_DISK = "usb://2002"


def bundle(envelope):
    encoded = base64.urlsafe_b64encode(json.dumps(envelope).encode("utf-8"))
    return f"Result: Bundle[{{json_base64={encoded.decode('ascii').rstrip('=')}}}]"


class SharedClientTest(unittest.TestCase):
    def test_legacy_entry_point_reuses_client_and_cli(self):
        self.assertIs(bitlockerdroid.AdbClient, transport.AdbClient)
        self.assertIs(bitlockerdroid.CliError, transport.CliError)
        self.assertIs(bitlockerdroid.decode_bundle, transport.decode_bundle)
        self.assertIs(bitlockerdroid.main, bld_cli.main)
        self.assertIs(bitlockerdroid.dispatch, bld_cli.dispatch)

    def test_selected_serial_and_deadlines_apply_to_both_call_paths(self):
        with patch.object(transport.AdbClient, "_run") as run:
            run.side_effect = [
                f"List of devices attached\n{SERIAL}\tdevice\nother\toffline",
                "16",
                bundle({"ok": True, "data": {"authorized": False}}),
            ]
            client = transport.AdbClient()
            self.assertEqual(client.serial, SERIAL)
            self.assertEqual(client.shell("getprop ro.build.version.release", timeout=3), "16")
            self.assertEqual(client.command("status", timeout=2), {"authorized": False})
        prefix = ["adb", "-s", SERIAL, "shell", "-T"]
        self.assertEqual(run.call_args_list[1], call([*prefix, "getprop ro.build.version.release"], timeout=3))
        self.assertEqual(run.call_args_list[2].kwargs, {"timeout": 2})
        self.assertEqual(run.call_args_list[2].args[0][:-1], prefix)

    def test_batch_benchmark_rejects_invalid_types_and_never_defaults_to_write(self):
        self.assertEqual(transport.benchmark_extras(ROOT_VOLUME), (f"target:s:{ROOT_VOLUME}",))
        for options in ({"write": "false"}, {"samples": True}, {"warmup": 2.5}, {"profile": "other"}):
            with self.subTest(options=options), self.assertRaises(transport.CliError):
                transport.benchmark_extras(ROOT_VOLUME, **options)


class BitLockerDroidCommandTest(unittest.TestCase):
    def invoke(self, arguments, envelope):
        devices = f"List of devices attached\n{SERIAL}\tdevice\n"
        stdout, stderr = StringIO(), StringIO()
        with patch.object(transport.subprocess, "run") as run:
            run.side_effect = [
                subprocess.CompletedProcess([], 0, devices, ""),
                subprocess.CompletedProcess([], 0, bundle(envelope), ""),
            ]
            with redirect_stdout(stdout), redirect_stderr(stderr):
                exit_code = bld_cli.main(["--serial", SERIAL, *arguments])
        self.assertEqual(run.call_count, 2)
        self.assertEqual(run.call_args_list[0].args[0], ["adb", "devices"])
        *prefix, shell = run.call_args.args[0]
        self.assertEqual(prefix, ["adb", "-s", SERIAL, "shell", "-T"])
        return exit_code, stdout.getvalue(), stderr.getvalue(), shlex.split(shell)

    def test_colon_in_usb_targets_survives_android_content_binding(self):
        for group, action, target in (
            ("volume", "info", USB_VOLUME),
            ("device", "info", USB_DISK),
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

    def test_diagnostics_preserve_provider_data(self):
        for arguments in (["doctor"], ["auth", "status"]):
            with self.subTest(arguments=arguments):
                data = {"usb_host": None, "authorized": True}
                code, stdout, stderr, command = self.invoke(arguments, {"ok": True, "data": data})
                self.assertEqual(code, 0)
                self.assertEqual(json.loads(stdout), data)
                self.assertEqual(stderr, "")
                self.assertEqual(command[-2:], ["--arg", ".".join(arguments)])

    def test_config_get_with_optional_key(self):
        for key in (None, "mode", "hardware-aes", "hardware-sha"):
            with self.subTest(key=key):
                args = ["config", "get"] + ([key] if key else [])
                code, _, _, command = self.invoke(args, {"ok": True, "data": {}})
                self.assertEqual(code, 0)
                extras = ["--extra", f"key:s:{key}"] if key else []
                self.assertEqual(command[6:], ["--arg", "config.get", *extras])

    def test_config_set_sends_only_selected_setting(self):
        for key, values in (("mode", ("root", "non-root")),
                            ("hardware-aes", ("on", "off")), ("hardware-sha", ("on", "off"))):
            for value in values:
                with self.subTest(key=key, value=value):
                    code, _, _, command = self.invoke(
                        ["config", "set", key, value], {"ok": True, "data": {}}
                    )
                    self.assertEqual(code, 0)
                    self.assertEqual(command[6:], [
                        "--arg", "config.set", "--extra", f"key:s:{key}", "--extra", f"value:s:{value}"
                    ])

    def test_crypto_uses_provider_default_or_explicit_round_count(self):
        for rounds in (None, 1, 1048576):
            with self.subTest(rounds=rounds):
                options = ["--rounds", str(rounds)] if rounds else []
                code, _, _, command = self.invoke(["bench", "crypto", *options], {"ok": True, "data": {}})
                self.assertEqual(code, 0)
                extras = ["--extra", f"rounds:i:{rounds}"] if rounds else []
                self.assertEqual(command[6:], ["--arg", "bench.crypto", *extras])

    def test_invalid_config_and_crypto_arguments_never_contact_adb(self):
        for arguments in (
            "config get unknown", "config set mode", "config set mode on", "config set hardware-aes root",
            "config set hardware-sha non-root", "config set other off", "bench crypto --rounds 0",
            "bench crypto --rounds 1048577", "bench crypto --rounds 1.5", "bench crypto --write",
        ):
            with self.subTest(arguments=arguments), patch.object(bld_cli, "AdbClient") as client:
                with self.assertRaises(SystemExit) as error, redirect_stderr(StringIO()):
                    bld_cli.main(arguments.split())
                self.assertEqual(error.exception.code, 2)
                client.assert_not_called()

    def test_log_export_writes_complete_snapshot_without_printing_logs(self):
        with TemporaryDirectory() as directory, patch.object(bld_cli, "AdbClient") as client:
            output = Path(directory) / "example.log"
            command = client.return_value.command
            command.side_effect = [
                {"text": "日志\r\n", "next_offset": 4, "snapshot_id": "abc"},
                {"text": "last line", "next_offset": None, "snapshot_id": "abc"},
            ]
            stdout = StringIO()
            with redirect_stdout(stdout):
                code = bld_cli.main(["log", "export", "--output", str(output)])
            self.assertEqual(code, 0)
            self.assertEqual(command.call_args_list, [
                call("log.export", ("offset:i:0",)),
                call("log.export", ("offset:i:4", "snapshot_id:s:abc")),
            ])
            expected = "日志\r\nlast line".encode("utf-8")
            self.assertEqual(output.read_bytes(), expected)
            self.assertEqual(json.loads(stdout.getvalue()), {"output": str(output), "bytes": len(expected)})

    def test_invalid_log_continuation_preserves_old_file(self):
        with TemporaryDirectory() as directory, patch.object(bld_cli, "AdbClient") as client:
            output = Path(directory) / "existing.log"
            output.write_bytes(b"previous log")
            client.return_value.command.side_effect = [
                {"text": "a", "next_offset": 1, "snapshot_id": "abc"},
                {"text": "b", "next_offset": 1, "snapshot_id": "abc"},
            ]
            with redirect_stderr(StringIO()):
                code = bld_cli.main(["log", "export", "--output", str(output)])
            self.assertEqual(code, 1)
            self.assertEqual(output.read_bytes(), b"previous log")
            self.assertEqual(list(Path(directory).iterdir()), [output])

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

    def test_benchmark_profile_leaves_omitted_overrides_to_device(self):
        with patch.object(bld_cli, "AdbClient") as client, redirect_stdout(StringIO()):
            command = client.return_value.command
            command.side_effect = [{"benchmark_version": 2}, {"job_id": "test-job"}]
            code = bld_cli.main(["bench", "run", ROOT_VOLUME, "--profile", "standard"])
            self.assertEqual(code, 0)
            self.assertEqual(command.call_args_list, [
                call("status"),
                call("bench.run", (f"target:s:{ROOT_VOLUME}", "profile:s:standard")),
            ])

    def test_benchmark_integer_overrides_include_zero_and_upper_limits(self):
        for warmup, samples, seed in ((0, 1, 0), (8, 30, 2147483647)):
            with self.subTest(warmup=warmup), patch.object(bld_cli, "AdbClient") as client:
                command = client.return_value.command
                command.side_effect = [{"benchmark_version": 2}, {"job_id": "test-job"}]
                with redirect_stdout(StringIO()):
                    code = bld_cli.main([
                        "bench", "run", ROOT_VOLUME, "--warmup", str(warmup), "--write",
                        "--samples", str(samples), "--seed", str(seed),
                    ])
                self.assertEqual(code, 0)
                command.assert_called_with("bench.run", (
                    f"target:s:{ROOT_VOLUME}", "write:b:true", f"warmup:i:{warmup}",
                    f"samples:i:{samples}", f"seed:i:{seed}",
                ))

    def test_benchmark_rejects_out_of_range_before_dispatch(self):
        for option, value in (("--warmup", -1), ("--warmup", 9), ("--samples", 0),
                              ("--samples", 31), ("--seed", -1), ("--seed", 2147483648)):
            with self.subTest(option=option, value=value), patch.object(bld_cli, "AdbClient") as client:
                stderr = StringIO()
                with redirect_stderr(stderr):
                    code = bld_cli.main(["bench", "run", ROOT_VOLUME, option, str(value)])
                self.assertEqual(code, 1)
                self.assertIn(option, stderr.getvalue())
                client.return_value.command.assert_not_called()

    def test_legacy_device_cannot_silently_ignore_new_benchmark_options(self):
        for option, value in (("--profile", "quick"), ("--warmup", "0"), ("--seed", "0")):
            with self.subTest(option=option), patch.object(bld_cli, "AdbClient") as client:
                command = client.return_value.command
                command.return_value = {"api_version": 1}
                with redirect_stderr(StringIO()):
                    code = bld_cli.main(["bench", "run", ROOT_VOLUME, "--write", option, value])
                self.assertEqual(code, 1)
                command.assert_called_once_with("status")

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
