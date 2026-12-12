from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import bld_bench, perf_eval
from tools.bld import evaluation as ev
from tools.bld.benchmark import BenchmarkUncertain
from tools.bld.client import CliError


def volume(label="NC", guid="ab", mode="root"):
    path = "/dev/block/sdb1" if mode == "root" else "usb://1/p1"
    return dict(id=path + "#" + guid, label=label, guid=guid, unlocked=True, read_only=False)


class Tablet:
    def __init__(self):
        self.mode = "root"
        self.aes = True
        self.sha = True
        self.switches = []
        self.commands = []

    def command(self, name, extras=(), **kwargs):
        self.commands.append(name)
        if name == "status":
            return dict(authorized=True, capabilities=["CONFIGURE_APP"], commands=["config.get"],
                        mode=self.mode, benchmark_version=2)
        if name == "volume.list":
            return {"volumes": [volume(mode=self.mode)]}
        if name == "config.get":
            return dict(mode=self.mode, aes_enabled=self.aes, sha2_enabled=self.sha,
                        aes_supported=True, sha2_supported=True)
        if name == "config.set":
            key, value = (s.split(":")[-1] for s in extras)
            if key == "mode":
                self.mode = value
                self.switches.append(value)
                return {}
            setattr(self, {"hardware-aes": "aes", "hardware-sha": "sha"}[key], value == "on")
            return {"enabled": value == "on"}
        if name == "bench.crypto":
            return dict(rounds=ev.STRETCH_ROUNDS, hw_enabled=self.sha, us=1000)
        raise AssertionError(name)


class EvaluationTests(unittest.TestCase):
    def setUp(self):
        self.client = Tablet()
        for key in ("environment", "save_reports", "run_benchmark"):
            patcher = patch.object(ev, key, return_value={})
            setattr(self, key, patcher.start())
            self.addCleanup(patcher.stop)
        for context in (redirect_stderr(StringIO()), redirect_stdout(StringIO())):
            context.__enter__()
            self.addCleanup(context.__exit__, None, None, None)

    def evaluate(self, *args):
        return ev.evaluate(self.client, bld_bench.parse_args(["run", *args]), Path("unused"))

    def test_read_only_defaults_and_no_abbreviations(self):
        self.evaluate()
        self.assertFalse(self.run_benchmark.call_args.kwargs["write"])
        with patch.object(bld_bench, "AdbClient", return_value=self.client):
            self.assertEqual(0, perf_eval.main(["--skip-warmup"]))
        self.assertEqual(0, self.run_benchmark.call_args.kwargs["warmup"])
        self.assertFalse(self.run_benchmark.call_args.kwargs["write"])
        for invalid in (["--w"], ["--write", "--read-only"], ["--write", "--crypto-only"],
                        ["--volume-label", ""], ["--samples", "0"], ["--seed", "-1"]):
            with self.assertRaises(SystemExit):
                bld_bench.parse_args(["run", *invalid])

    def test_cache_drop_is_an_explicit_separate_job(self):
        args = bld_bench.parse_args(["run", "--drop-page-cache"])
        self.assertEqual((0, 1, False), (args.warmup, args.samples, args.write))
        for flag in (["--samples", "2"], ["--warmup", "1"], ["--write"]):
            with self.assertRaises(SystemExit):
                bld_bench.parse_args(["run", "--drop-page-cache", *flag])

    def test_write_permission_required_before_mode_change(self):
        with self.assertRaisesRegex(CliError, "WRITE_BENCHMARK"):
            self.evaluate("--write", "--mode", "both")
        self.assertEqual(["status"], self.client.commands)

    def test_matching_guid_uses_new_volume_id_and_restores_mode(self):
        report = self.evaluate("--mode", "both", "--volume-label", "NC")
        self.assertEqual(["non-root", "root"], self.client.switches)
        self.assertEqual(["root", "non-root"], [g["mode"] for g in report["groups"]])
        self.assertTrue(self.run_benchmark.call_args.args[1]["id"].startswith("usb://"))
        self.assertEqual("completed", report["state"])

    def test_different_guids_prevent_second_mode_job(self):
        expected = ev.guid_map([volume(guid="different")])
        args = bld_bench.parse_args(["run", "--mode", "both", "--all-volumes"])
        with patch.object(ev.time, "monotonic", side_effect=[0, 1, 95]), patch.object(ev.time, "sleep"):
            with self.assertRaisesRegex(CliError, "GUIDs differ"):
                ev.reacquire(self.client, "root", expected, args, set())
        self.run_benchmark.assert_not_called()

    def test_generic_client_requires_explicit_write_flag(self):
        from tools import bld_cli
        with self.assertRaises(SystemExit):
            bld_cli.make_parser().parse_args(["bench", "run", "volume-id", "--w"])

    def test_selection_rejects_ambiguity_and_read_only(self):
        args = bld_bench.parse_args(["run", "--volume-label", "NC"])
        with self.assertRaises(CliError):
            ev.select_volumes([volume(), volume(guid="cd")], args)
        with self.assertRaises(CliError):
            ev.guid_map([volume(guid="aB"), volume(guid="Ab")])
        args.write = True
        with self.assertRaises(CliError):
            ev.select_volumes([dict(volume(), read_only=True)], args)

    def test_software_comparison_failure_restores_configuration(self):
        self.run_benchmark.side_effect = [{}, CliError("test failure")]
        with self.assertRaisesRegex(CliError, "test failure"):
            self.evaluate("--compare-crypto", "--mode", "non-root")
        self.assertTrue(self.client.aes and self.client.sha)
        self.assertEqual("root", self.client.mode)
        partial = self.save_reports.call_args.args[1]
        self.assertEqual("failed", partial["state"])
        self.assertEqual(1, len(partial["groups"]))

    def test_unconfirmed_job_never_changes_device_state_after_failure(self):
        self.run_benchmark.side_effect = [{}, BenchmarkUncertain("unknown")]
        with self.assertRaises(BenchmarkUncertain):
            self.evaluate("--compare-crypto", "--mode", "non-root")
        self.assertFalse(self.client.sha or self.client.aes)
        self.assertEqual(["non-root"], self.client.switches)
        self.assertEqual("failed", self.save_reports.call_args.args[1]["state"])

    def test_crypto_only_uses_sha_and_retains_warmup(self):
        self.client.aes = False
        report = self.evaluate("--crypto-only", "--warmup", "2", "--samples", "3")
        self.assertFalse(self.client.aes)
        self.assertTrue(self.client.sha)
        self.assertNotIn("volume.list", self.client.commands)
        self.run_benchmark.assert_not_called()
        self.assertEqual(2, len(report["crypto_microbenchmark"]))
        for item in report["crypto_microbenchmark"]:
            self.assertEqual([1000] * 2, item["warmup_us"])
            self.assertEqual([1000] * 3, item["samples_us"])

    def test_offline_report_does_not_open_adb(self):
        with TemporaryDirectory() as tmp, patch.object(bld_bench, "AdbClient") as adb:
            source = Path(tmp) / "results.json"
            source.write_text(json.dumps(dict(schema_version=3, groups=[], crypto_microbenchmark=[],
                                             metadata=dict(time="T", app={}), state="failed")))
            self.assertEqual(0, bld_bench.main(["report", str(source), "--output-dir", tmp]))
            self.assertEqual(1, len(list(Path(tmp).glob("*/report.md"))))
            adb.assert_not_called()
