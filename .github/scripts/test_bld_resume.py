from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import bld_bench as cli
from tools.bld import checkpoint, evaluation as ev
from tools.bld.client import CliError
from tools.bld.benchmark import BenchmarkUncertain
from tools.bld.resume import resume
from test_bld_benchmark import example
from test_bld_evaluation import Tablet, volume


class Device(Tablet):
    def __init__(self):
        super().__init__()
        self.latest = {"state": "idle"}
        self.submissions = 0
        self.disconnect = 2
        self.unknown = False
        self.write = False
        self.guid = "ab"

    def command(self, name, extras=(), **kwargs):
        if name == "status":
            return dict(super().command(name), device_id="d", capabilities=["CONFIGURE_APP", "WRITE_BENCHMARK"])
        if name == "volume.list":
            return {"volumes": [dict(volume(mode=self.mode, guid=self.guid), device_id="d")]}
        if name == "bench.run":
            self.submissions += 1
            self.write = "write:b:true" in extras
            self.latest = {"state": "succeeded", "job_id": str(self.submissions)}
            if self.unknown and self.submissions == self.disconnect:
                raise CliError("lost submission reply")
            return self.latest
        if name == "bench.status":
            return self.latest
        if name == "bench.export":
            if self.submissions == self.disconnect:
                raise CliError("lost export")
            return dict(example(write=self.write, samples=3), job_id=self.latest["job_id"],
                        volume_guid="ab", mode=self.mode, volume_path=volume(mode=self.mode)["id"].split("#")[0])
        return super().command(name, extras, **kwargs)


class ResumeTests(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.path = self.root / "results.json"
        self.device = Device()
        self.apk = {"sha256": "a" * 64}
        self.env = {"model": "tablet", "power_save": "0"}
        for obj, key, value in ((ev, "environment", self.env), (ev, "conditions", {}),
                                (ev, "installed_apk", self.apk), (ev.diskstats, "snapshot", None)):
            mock = patch.object(obj, key, return_value=value)
            mock.start()
            self.addCleanup(mock.stop)
        for context in (redirect_stderr(StringIO()), redirect_stdout(StringIO())):
            context.__enter__()
            self.addCleanup(context.__exit__, None, None, None)

    def interrupt(self, *flags):
        opts = cli.parse_args(["run", "--batches", "3", "--windows", "repeat", *flags])
        with self.assertRaises(CliError):
            ev.evaluate(self.device, opts, self.root)
        self.device.disconnect = None
        return cli.load_report(self.path)

    def restart(self, *flags):
        opts = cli.parse_args(["resume", str(self.path), *flags])
        return resume(self.device, opts, self.root)

    def test_export_pending_and_skip_saved_without_repeating_write(self):
        saved = self.interrupt("--write")
        self.assertEqual("2", saved["pending"]["job_id"])
        with self.assertRaisesRegex(CliError, "flags"):
            self.restart()
        result = self.restart("--write")
        self.assertEqual("completed", result["state"])
        self.assertEqual(saved["groups"][0], result["groups"][0])
        self.assertTrue(result["groups"][1]["recovered"])
        self.assertEqual(["1", "2", "3"], [g["result"]["job_id"] for g in result["groups"]])
        self.assertEqual(3, self.device.submissions)
        self.assertIn("非连续实验", (self.root / "report.md").read_text(encoding="utf8"))
        self.assertEqual("exported", result["metadata"]["resumes"][0]["recovery"])
        with self.assertRaisesRegex(CliError, "interrupted"):
            self.restart("--write")
        self.assertEqual(3, self.device.submissions)

    def test_explicit_refusal_is_resumable_but_unknown_failure_is_not(self):
        command = self.device.command

        def reject(name, *args, **kwargs):
            if name == "bench.run":
                raise CliError(code, {"ok": False, "error": {"code": code}})
            return command(name, *args, **kwargs)

        for code in ("VOLUME_READ_ONLY", "OPERATION_FAILED"):
            self.device.submissions = 0
            with patch.object(self.device, "command", side_effect=reject):
                saved = self.interrupt("--write")
            self.assertEqual(0, self.device.submissions)
            if code == "VOLUME_READ_ONLY":
                self.assertNotIn("pending", saved)
                self.assertEqual("completed", self.restart("--write")["state"])
                self.assertEqual(3, self.device.submissions)
            else:
                self.assertIsNone(saved["pending"]["job_id"])
                with self.assertRaises(BenchmarkUncertain):
                    self.restart("--write")
                self.assertEqual(0, self.device.submissions)

    def test_unknown_writes_and_unrelated_active_jobs_never_retried(self):
        self.device.unknown = True
        self.interrupt("--write")
        saved = self.path.read_bytes()
        for state in ("idle", "running", "succeeded", "failed", "cancelled"):
            self.device.latest = {"state": state, "job_id": "another"}
            with self.assertRaises(BenchmarkUncertain):
                self.restart("--write")
            self.assertEqual(2, self.device.submissions)
            self.assertEqual(saved, self.path.read_bytes())

    def test_second_mode_keeps_job_and_restores_original_after_export(self):
        self.interrupt("--mode", "both")
        self.assertEqual("non-root", self.device.mode)
        result = self.restart()
        self.assertEqual(["root", "non-root", "non-root", "root", "root", "non-root"],
                         [g["mode"] for g in result["groups"]])
        self.assertEqual("root", self.device.mode)
        self.assertEqual(6, self.device.submissions)

    def test_matching_failed_job_is_not_replayed(self):
        self.interrupt("--write")
        self.device.latest.update(state="failed", error="cleanup_failed")
        with self.assertRaisesRegex(CliError, "cleanup_failed"):
            self.restart("--write")
        self.assertEqual(2, self.device.submissions)

    def test_lost_write_id_after_app_restart(self):
        self.interrupt("--write")
        self.device.latest = {"state": "idle"}
        with self.assertRaises(BenchmarkUncertain):
            self.restart("--write")
        self.assertEqual(2, self.device.submissions)

    def test_lost_read_can_restart_after_idle(self):
        self.interrupt()
        self.device.latest = {"state": "idle"}
        result = self.restart()
        self.assertEqual("retry_read", result["metadata"]["resumes"][0]["recovery"])
        self.assertEqual(["1", "3", "4"], [g["result"]["job_id"] for g in result["groups"]])

    def test_cancelled_write_can_restart_with_write_flag(self):
        self.interrupt("--write")
        self.device.latest["state"] = "cancelled"
        result = self.restart("--write")
        self.assertEqual("retry_cancelled", result["metadata"]["resumes"][0]["recovery"])
        self.assertEqual(4, self.device.submissions)

    def test_resume_rejects_changed_inputs_without_overwriting_checkpoint(self):
        self.interrupt()
        original = self.path.read_bytes()
        for obj, field, value in ((self.apk, "sha256", "b"*64), (self.env, "model", "other")):
            with patch.dict(obj, {field: value}), self.assertRaises(CliError):
                self.restart()
        for field, value in (("aes", False), ("guid", "cd"), ("mode", "non-root")):
            with patch.object(self.device, field, value), self.assertRaises(CliError):
                self.restart()
        self.assertEqual(original, self.path.read_bytes())
        data = json.loads(original)
        data["metadata"]["plan"]["steps"][1]["seed"] += 1
        self.path.write_text(json.dumps(data))
        with self.assertRaisesRegex(CliError, "modified"):
            self.restart()
        data["checkpoint_sha256"] = checkpoint.digest(data)
        self.path.write_text(json.dumps(data))
        with self.assertRaisesRegex(CliError, "schedule"):
            self.restart()
        self.assertEqual(2, self.device.submissions)

    def test_crypto_only_resumes_completed_conditions(self):
        original = ev.crypto_group
        with patch.object(ev, "crypto_group", side_effect=lambda c, a, h:
                          original(c, a, h) if h else self.fail_crypto()):
            self.interrupt("--crypto-only")
        result = self.restart()
        self.assertEqual(6, len(result["crypto_microbenchmark"]))
        self.assertEqual(24, self.device.commands.count("bench.crypto"))

    def fail_crypto(self):
        raise CliError("lost connection")

    def test_exclusive_host_lock(self):
        with checkpoint.exclusive(self.root):
            with self.assertRaises(CliError), checkpoint.exclusive(self.root):
                self.fail()
        with checkpoint.exclusive(self.root):
            pass

    def test_active_compare_crypto_toggled_off_job_resumes_and_restores_hardware(self):
        self.check_compare_crypto_resume("running")

    def test_succeeded_compare_crypto_toggled_off_job_resumes_and_restores_hardware(self):
        self.check_compare_crypto_resume("succeeded")

    def check_compare_crypto_resume(self, initial_state):
        opts = cli.parse_args(["run", "--batches", "1", "--compare-crypto", "--windows", "repeat"])
        orig_run = ev.run_benchmark

        def interrupt_on_sw(client, vol, **kwargs):
            if not self.device.aes:
                kwargs["on_submit"]()
                kwargs["on_start"]("sw-job")
                self.device.latest = {"state": "running", "job_id": "sw-job"}
                raise BenchmarkUncertain("lost export reply")
            return orig_run(client, vol, **kwargs)

        with patch.object(ev, "run_benchmark", side_effect=interrupt_on_sw):
            with self.assertRaises(BenchmarkUncertain):
                ev.evaluate(self.device, opts, self.root)

        self.assertFalse(self.device.aes)
        self.device.latest = {"state": "succeeded", "job_id": "sw-job"}
        # Simulate job still active at resume status poll, then completing during recover_job
        statuses = iter([
            {"state": initial_state, "job_id": "sw-job"},
            {"state": "succeeded", "job_id": "sw-job"},
        ])
        orig_cmd = self.device.command

        def cmd(name, extras=(), **kwargs):
            if name == "bench.status":
                self.device.latest = next(statuses, {"state": "succeeded", "job_id": "sw-job"})
                return self.device.latest
            return orig_cmd(name, extras, **kwargs)

        with patch.object(self.device, "command", side_effect=cmd):
            resumed = self.restart()
        self.assertEqual("completed", resumed["state"])
        self.assertTrue(self.device.aes)
        self.assertTrue(self.device.sha)

    def test_succeeded_compare_crypto_rejects_unrelated_job_or_changed_settings(self):
        opts = cli.parse_args(["run", "--batches", "1", "--compare-crypto", "--windows", "repeat"])
        orig_run = ev.run_benchmark

        def interrupt_on_sw(client, vol, **kwargs):
            if not self.device.aes:
                kwargs["on_submit"]()
                kwargs["on_start"]("sw-job")
                self.device.latest = {"state": "succeeded", "job_id": "sw-job"}
                raise BenchmarkUncertain("lost export reply")
            return orig_run(client, vol, **kwargs)

        with patch.object(ev, "run_benchmark", side_effect=interrupt_on_sw):
            with self.assertRaises(BenchmarkUncertain):
                ev.evaluate(self.device, opts, self.root)
        original = self.path.read_bytes()
        self.device.latest["job_id"] = "other"
        with self.assertRaisesRegex(CliError, "hardware"):
            self.restart()
        self.device.latest["job_id"] = "sw-job"
        self.device.sha = True
        with self.assertRaisesRegex(CliError, "hardware"):
            self.restart()
        self.assertFalse(self.device.aes)
        self.assertTrue(self.device.sha)
        self.assertEqual(original, self.path.read_bytes())
