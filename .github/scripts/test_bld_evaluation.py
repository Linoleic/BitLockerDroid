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
        if name == "volume.info":
            return dict(volume(mode=self.mode), filesystem="NTFS", cipher="AES-128", sector_size_bytes=512)
        if name == "config.get":
            return dict(mode=self.mode, aes_enabled=self.aes, sha2_enabled=self.sha,
                        aes_supported=True, sha2_supported=True)
        if name == "config.set":
            key, value = (s.split(":")[-1] for s in extras)
            if key == "mode":
                self.mode = value
                self.aes = self.sha = True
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
        stats = patch.object(ev.diskstats, "snapshot", return_value=None)
        self.snapshot = stats.start()
        self.addCleanup(stats.stop)
        for key in ("environment", "save_reports", "run_benchmark", "conditions", "installed_apk"):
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

    def test_plan_does_not_modify_device_or_require_write_grant(self):
        args = bld_bench.parse_args(["plan", "--write", "--mode", "both", "--batches", "3"])
        with patch.object(ev, "AdbClient", return_value=self.client):
            plan = ev.preview_plan(args)
        self.assertEqual(["status", "volume.list", "volume.info"], self.client.commands)
        self.assertEqual(["WRITE_BENCHMARK"], plan["missing_permissions"])
        self.assertEqual(6, plan["groups"])
        self.assertEqual(6 * (16 * 2**20 + 4 * (16 * 2**20 + 50 * 4096)), plan["write_bytes"])
        self.assertEqual(3, plan["reauthorizations"])
        self.assertTrue(plan["restore_mode"])

    def test_offline_plan_and_invalid_counts(self):
        args = bld_bench.parse_args(["plan", "--all-volumes", "--volume-count", "6", "--start-mode",
                                     "non-root", "--mode", "both", "--batches", "2", "--drop-page-cache"])
        with patch.object(ev, "AdbClient") as adb:
            plan = ev.preview_plan(args)
            adb.assert_not_called()
        self.assertEqual(24, plan["cache_drops"])
        self.assertEqual(0, plan["write_bytes"])
        self.assertFalse(plan["restore_mode"])
        for bad in (["--batches", "0"], ["--batches", "31"], ["--volume-count", "1"],
                    ["--start-mode", "root", "--all-volumes"]):
            with self.assertRaises(SystemExit):
                bld_bench.parse_args(["plan", *bad])

    def test_repeat_volume_label_selects_exact_subset_and_counts_offline(self):
        labels = ["--volume-label", "NX", "--volume-label", "NC"]
        args = bld_bench.parse_args(["run", *labels])
        rows = [volume("NX", "cd"), volume("EC", "ef"), volume()]
        self.assertEqual(["NC", "NX"], [v["label"] for v in ev.select_volumes(rows, args)])
        args = bld_bench.parse_args(["plan", *labels, "--start-mode", "root", "--mode", "both",
                                     "--batches", "3"])
        plan = ev.preview_plan(args)
        self.assertEqual(["NC", "NX"], plan["labels"])
        self.assertEqual((2, 12), (plan["volume_count"], plan["groups"]))

    def test_repeat_volume_label_rejects_duplicate_missing_or_ambiguous(self):
        for command in ("plan", "run"):
            for invalid in ("NC", " "):
                with self.assertRaises(SystemExit):
                    bld_bench.parse_args([command, "--volume-label", "NC", "--volume-label", invalid])
        args = bld_bench.parse_args(["run", "--volume-label", "NC", "--volume-label", "NX"])
        with self.assertRaisesRegex(CliError, "No matching unlocked volume"):
            ev.select_volumes([volume(), dict(volume("NX", "cd"), unlocked=False)], args)
        with self.assertRaisesRegex(CliError, "Ambiguous"):
            ev.select_volumes([volume(), volume("NX", "cd"), volume("NX", "ef")], args)

    def test_batches_alternate_without_unnecessary_mode_switches(self):
        report = self.evaluate("--mode", "both", "--batches", "2", "--compare-crypto", "--windows", "repeat")
        self.assertEqual(["non-root", "root"], self.client.switches)
        self.assertEqual([(1, "root"), (1, "non-root"), (2, "non-root"), (2, "root")],
                         [(g["batch"], g["mode"]) for g in report["groups"][::2]])
        self.assertEqual([True, False, True, False, False, True, False, True],
                         [g["crypto"]["aes_enabled"] for g in report["groups"]])
        self.assertTrue(self.client.aes and self.client.sha)

    def test_trace_conditions_and_apk_per_experiment(self):
        self.installed_apk.return_value = {"sha256": "a" * 64}
        self.conditions.side_effect = [{"thermal_status": i} for i in range(4)]
        report = self.evaluate("--mode", "both")
        meta = report["metadata"]
        self.assertEqual(meta["apk"], meta["apk_end"])
        self.assertEqual([0, 2], [step["before"]["thermal_status"] for step in meta["conditions"]])
        self.assertEqual([1, 3], [step["after"]["thermal_status"] for step in meta["conditions"]])
        self.assertEqual(["NTFS", "NTFS"], [g["volume_info"]["filesystem"] for g in report["groups"]])

    def test_apk_change_invalidates_completed_jobs(self):
        self.installed_apk.side_effect = [{"sha256": "a" * 64}, {"sha256": "b" * 64}]
        with self.assertRaisesRegex(CliError, "APK changed"):
            self.evaluate("--mode", "both")
        self.assertEqual("failed", self.save_reports.call_args.args[1]["state"])
        self.assertEqual("root", self.client.mode)

    def test_volume_mismatch_stops_before_job(self):
        with self.assertRaisesRegex(CliError, "Volume identity"):
            ev.volume_info(self.client, volume(guid="cd"))
        self.run_benchmark.assert_not_called()

    def test_only_root_jobs_sample_partition_counters(self):
        self.snapshot.side_effect = [dict(identity="n", read_ios=i, read_bytes=i*512, read_ms=i)
                                     for i in (10, 13)]
        groups = self.evaluate("--mode", "both")["groups"]
        self.assertEqual({"read_ios": 3, "read_bytes": 1536, "read_ms": 3}, groups[0]["partition_io"])
        self.assertIsNone(groups[1]["partition_io"])
        self.assertEqual(2, self.snapshot.call_count)

    def test_rotation_rejects_tiny_volume_before_switch_or_job(self):
        with patch.object(ev, "volume_info", return_value=dict(size_bytes=2**34, volume_size_bytes=2**20, sector_size_bytes=512)):
            with self.assertRaisesRegex(CliError, "too small"):
                self.evaluate("--windows", "rotate", "--mode", "both", "--batches", "3")
        self.assertEqual([], self.client.switches)
        self.run_benchmark.assert_not_called()

    def test_avoid_uses_only_raw_volume_size(self):
        args = bld_bench.parse_args(["run", "--avoid", "old.json"])
        raw = 4096 * 2**20 + 32768
        info = dict(size_bytes=raw - 256 * 2**20, volume_size_bytes=raw, sector_size_bytes=512)
        with patch.object(ev, "volume_info", return_value=info), \
                patch.object(ev.regions, "history", return_value={"ab": []}), \
                patch.object(ev.regions, "allocate", wraps=ev.regions.allocate) as allocate:
            ev.prepare(self.client, args)
            self.assertEqual({"ab": (raw, 512)}, allocate.call_args.args[4])
            info["volume_size_bytes"] = None
            with self.assertRaisesRegex(CliError, "without volume"):
                ev.prepare(self.client, args)

    def test_crypto_batches(self):
        report = self.evaluate("--crypto-only", "--batches", "2")
        self.assertEqual([(1, True), (1, False), (2, False), (2, True)],
                         [(g["batch"], g["hardware"]) for g in report["crypto_microbenchmark"]])
        self.assertEqual(0, report["metadata"]["plan"]["read_bytes"])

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

    def test_non_default_acceleration_survives_mode_changes(self):
        self.client.aes = False
        result = self.evaluate("--mode", "both")
        self.assertEqual([(False, True)] * 2,
                         [(g["crypto"]["aes_enabled"], g["crypto"]["sha2_enabled"]) for g in result["groups"]])
        self.assertEqual(("root", False, True), (self.client.mode, self.client.aes, self.client.sha))
        self.client.sha = False
        self.evaluate("--mode", "non-root", "--compare-crypto")
        self.assertEqual(("root", False, False), (self.client.mode, self.client.aes, self.client.sha))

    def test_ignored_acceleration_change_stops_before_sampling(self):
        self.client.sha = False
        with patch.object(ev, "set_switch"), self.assertRaisesRegex(CliError, "not restored"):
            self.evaluate("--mode", "non-root")
        self.run_benchmark.assert_not_called()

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

    def test_finally_hardware_restore_does_not_require_reunlocking_volumes(self):
        self.client.aes = False
        orig_cmd = self.client.command

        def cmd(name, extras=(), **kwargs):
            if name == "volume.list" and self.client.switches and self.client.switches[-1] == "root":
                return {"volumes": []}
            return orig_cmd(name, extras, **kwargs)

        with patch.object(self.client, "command", side_effect=cmd):
            report = self.evaluate("--mode", "both")
        self.assertEqual("completed", report["state"])
        self.assertFalse(self.client.aes)


class ConditionsTest(unittest.TestCase):
    def test_android_units_and_unknowns(self):
        with patch("tools.bld.evaluation.AdbClient") as client:
            client.shell.side_effect = ["  level: 70\n  temperature: 325", "Thermal Status: 2", "0",
                                        "", "", "1"]
            values = ev.conditions(client)
            self.assertEqual((70, 32.5, 2), (values["battery_percent"], values["battery_temperature_c"],
                                            values["thermal_status"]))
            self.assertIsNone(ev.conditions(client)["thermal_status"])
