import unittest
from unittest.mock import Mock, patch

from tools.bld.benchmark import BenchmarkUncertain, recover_job, run_benchmark, validate_report
from tools.bld.client import CliError


VOLUME = {"id": "usb://123/p1#abc", "guid": "abc", "device_id": "usb://123",
          "unlocked": True, "read_only": False}
OPTIONS = {"mode": "non-root", "profile": "quick", "warmup": 1, "samples": 2, "seed": 42, "write": True}
STATUS = {"device_id": VOLUME["device_id"], "mode": "non-root", "authorized": True,
          "benchmark_version": 2, "capabilities": ["WRITE_BENCHMARK"]}


def snapshot(state, **kwargs):
    return {"job_id": "job1", "state": state, **kwargs}


def example(write=True, warmup=1, samples=2):
    """Synthetic Quick export with a faster warmup and unequal measured durations."""
    def row(count, milliseconds, peak):
        elapsed = milliseconds * 1_000_000
        data = {}
        result = {"measurements": data}
        for direction, mib, ops in [("read", 32, 100), ("write", 16, 50)]:
            if not write and direction == "write":
                continue
            common = {"elapsed_ns": elapsed, "sync_ns": 0 if direction == "read" else elapsed // 2}
            data[f"seq_{direction}"] = dict(common, bytes=count * mib * 1048576)
            result[f"sequential_{direction}_mb_s"] = count * mib * 1000 / milliseconds
            result[f"peak_{direction}_mb_s"] = peak
            n = ops * count
            latency = {"p50": 1000, "p95": 2000, "max": 20_000_000}
            if n >= 100:
                latency["p99"] = 10_000
            data[f"rand_4k_{direction}"] = dict(common, bytes=n * 4096, operations=n, latency_ns=latency)
            result[f"random_4k_{direction}_iops"] = n * 1000 / milliseconds
            result[f"random_4k_{direction}_latency_ms"] = milliseconds / n
        return result

    rounds = [dict(row(1, 100 * (i + 1), 500 - i), round=i, warmup=i < warmup)
              for i in range(warmup + samples)]
    total_ms = sum(100 * (i + 1) for i in range(warmup, warmup + samples))
    return snapshot("succeeded", schema_version=2, benchmark_version=2, volume_path="usb://123/p1",
                    volume_guid="ABC", mode="non-root", profile="quick", seed=42, write=write,
                    verification="passed" if write else "not_applicable", throughput_unit="MiB/s",
                    page_cache="preserve", read_pattern="rotating", queue_depth=1,
                    random_region_bytes=16 * 1048576, setup_write_bytes=16 * 1048576 if write else 0,
                    samples=samples, warmup_rounds=warmup, rounds=rounds, summary=row(samples, total_ms, 500 - warmup))


class BenchmarkTest(unittest.TestCase):
    def setUp(self):
        self.client = Mock()
        sleep = patch("tools.bld.benchmark.time.sleep")
        sleep.start()
        self.addCleanup(sleep.stop)

    def run_job(self, **options):
        return run_benchmark(self.client, VOLUME, timeout=60, **dict(OPTIONS, **options))

    def commands(self):
        return [cmd.args[0] for cmd in self.client.command.call_args_list]

    def test_single_submission_for_whole_plan_and_unmodified_export(self):
        data = example()
        self.client.command.side_effect = [STATUS, snapshot("queued"), snapshot("running"),
                                           snapshot("succeeded"), data]
        self.assertIs(data, self.run_job())
        self.assertEqual(self.commands(), ["status", "bench.run", "bench.status", "bench.status", "bench.export"])
        self.assertEqual(self.client.command.call_args_list[1].args[1],
                         ("target:s:" + VOLUME["id"], "write:b:true", "profile:s:quick",
                          "warmup:i:1", "samples:i:2", "seed:i:42"))
        for cmd in self.client.command.call_args_list[2:]:
            self.assertEqual(cmd.args[1], ("job_id:s:job1",))

    def test_default_profile_counts_and_read_only(self):
        data = example(write=False, samples=3)
        self.client.command.side_effect = [STATUS, snapshot("succeeded"), data]
        self.assertIs(data, self.run_job(warmup=None, samples=None, write=False))
        self.assertEqual(self.client.command.call_args_list[1].args[1],
                         ("target:s:" + VOLUME["id"], "profile:s:quick", "seed:i:42"))

    def test_start_callback_records_id_before_first_poll(self):
        saved = []
        self.client.command.side_effect = [STATUS, snapshot("queued"), snapshot("succeeded"), example()]
        self.run_job(on_start=lambda job_id: saved.append((job_id, self.commands())))
        self.assertEqual(saved, [("job1", ["status", "bench.run"])])

    def test_checkpoint_failure_cancels_and_waits_for_confirmation(self):
        cancelled = Mock()
        self.client.command.side_effect = [STATUS, snapshot("running"), snapshot("cancelling"),
                                           snapshot("cancelled")]
        with self.assertRaisesRegex(OSError, "no space"):
            self.run_job(on_start=Mock(side_effect=OSError("no space")), on_cancelled=cancelled)
        cancelled.assert_called_once_with()
        self.assertEqual(self.commands(), ["status", "bench.run", "bench.cancel", "bench.status"])

    def test_cancellation_race_never_marks_unknown_or_completed_job_cancelled(self):
        for outcome, error in [(snapshot("succeeded"), KeyboardInterrupt), (CliError("offline"), BenchmarkUncertain),
                               (snapshot("failed"), CliError), (snapshot("cancelled", job_id="other"), BenchmarkUncertain)]:
            self.client.command.reset_mock()
            self.client.command.side_effect = [STATUS, snapshot("running"), KeyboardInterrupt(), outcome]
            cancelled = Mock()
            with self.subTest(outcome=outcome), self.assertRaises(error):
                self.run_job(on_cancelled=cancelled)
            cancelled.assert_not_called()
            self.assertEqual(self.commands(), ["status", "bench.run", "bench.status", "bench.cancel"])

    def test_recovery_waits_for_exact_job_without_resubmitting(self):
        data = example()
        self.client.command.side_effect = [snapshot("queued"), snapshot("running"), snapshot("succeeded"), data]
        self.assertIs(data, recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS))
        self.assertEqual(self.commands(), ["bench.status"] * 3 + ["bench.export"])
        for cmd in self.client.command.call_args_list:
            self.assertEqual(cmd.args[1], ("job_id:s:job1",))

    def test_recovery_rejects_stale_export_or_failed_job(self):
        self.client.command.side_effect = [snapshot("succeeded"), dict(example(), seed=0)]
        with self.assertRaisesRegex(CliError, "seed"):
            recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS)
        self.client.command.side_effect = [snapshot("failed", error="cleanup_failed")]
        with self.assertRaisesRegex(CliError, "cleanup_failed"):
            recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS)
        self.assertEqual(self.commands(), ["bench.status", "bench.export", "bench.status"])

    def test_recovery_returns_none_only_for_confirmed_cancellation(self):
        self.client.command.side_effect = [snapshot("cancelling"), snapshot("cancelled")]
        self.assertIsNone(recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS))
        self.assertEqual(self.commands(), ["bench.status", "bench.status"])

    def test_recovery_never_cancels_or_retries_on_unverified_status(self):
        for status in [snapshot("idle"), snapshot("cancelled", job_id="other"), {}, None,
                       CliError("missing job"), OSError("offline"), KeyboardInterrupt()]:
            self.client.command.reset_mock()
            self.client.command.side_effect = [snapshot("running"), status]
            with self.subTest(status=status), self.assertRaisesRegex(BenchmarkUncertain, "job1"):
                recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS)
            self.assertEqual(self.commands(), ["bench.status", "bench.status"])

    def test_recovery_timeout_does_not_cancel_or_resubmit(self):
        self.client.command.side_effect = [snapshot("running")]
        with patch("tools.bld.benchmark.time.monotonic", side_effect=[0, 0, 61]):
            with self.assertRaisesRegex(BenchmarkUncertain, "timed out"):
                recover_job(self.client, "job1", VOLUME, timeout=60, **OPTIONS)
        self.assertEqual(self.commands(), ["bench.status"])

    def test_no_submission_on_stale_or_insufficient_grant_or_legacy_engine(self):
        for changes in [{"authorized": False}, {"mode": "root"}, {"capabilities": []},
                        {"device_id": "other"}, {"benchmark_version": 1}]:
            with self.subTest(changes=changes):
                self.client.command.reset_mock()
                self.client.command.return_value = dict(STATUS, **changes)
                with self.assertRaises(CliError):
                    self.run_job()
                self.assertEqual(self.commands(), ["status"])

    def test_start_timeout_never_retries_or_cancels_unrelated_job(self):
        self.client.command.side_effect = [STATUS, CliError("transport timeout")]
        with self.assertRaises(BenchmarkUncertain):
            self.run_job()
        self.assertEqual(self.commands(), ["status", "bench.run"])

    def test_interrupt_cancels_exact_job_and_waits_for_confirmation(self):
        self.client.command.side_effect = [STATUS, snapshot("running"), KeyboardInterrupt(),
                                           snapshot("cancelling"), snapshot("cancelled")]
        with self.assertRaises(KeyboardInterrupt):
            self.run_job()
        self.assertEqual(self.commands()[-2:], ["bench.cancel", "bench.status"])
        for cmd in self.client.command.call_args_list[-2:]:
            self.assertEqual(cmd.args[1], ("job_id:s:job1",))

    def test_deadline_has_independent_cleanup_grace_period(self):
        self.client.command.side_effect = [STATUS, snapshot("running"), snapshot("cancelled")]
        with patch("tools.bld.benchmark.time.monotonic", side_effect=[0, 0, 61, 61, 61]):
            with self.assertRaisesRegex(CliError, "timed out"):
                self.run_job()
        self.assertEqual(self.commands(), ["status", "bench.run", "bench.cancel"])
        self.assertEqual(self.client.command.call_args.kwargs["timeout"], 30)

    def test_ambiguous_cancellation_preserves_job_id(self):
        self.client.command.side_effect = [STATUS, snapshot("running"), CliError("offline"), CliError("offline")]
        with self.assertRaisesRegex(BenchmarkUncertain, "job1"):
            self.run_job()
        self.assertEqual(self.commands().count("bench.run"), 1)

    def test_failed_job_preserves_error_and_does_not_export(self):
        self.client.command.side_effect = [STATUS, snapshot("failed", error="cleanup_failed")]
        with self.assertRaisesRegex(CliError, "cleanup_failed"):
            self.run_job()
        self.assertEqual(self.commands(), ["status", "bench.run"])

    def test_device_side_cancellation_during_wait_invokes_on_cancelled(self):
        cancelled = []
        self.client.command.side_effect = [
            STATUS,
            snapshot("running"),
            snapshot("cancelled"),
        ]
        with self.assertRaisesRegex(CliError, "cancelled"):
            run_benchmark(self.client, VOLUME, timeout=5, on_cancelled=lambda: cancelled.append(True), **OPTIONS)
        self.assertEqual([True], cancelled)

    def test_rejects_wrong_identity_profile_and_verification(self):
        for key, value in [("job_id", "wrong"), ("volume_guid", "wrong"), ("volume_path", "wrong"),
                           ("mode", "root"), ("schema_version", 1), ("profile", "standard"), ("seed", 0),
                           ("write", False), ("verification", "failed"), ("samples", 1), ("warmup_rounds", 0)]:
            with self.subTest(key=key), self.assertRaises(CliError):
                validate_report(dict(example(), **{key: value}), VOLUME, job_id="job1", **OPTIONS)

    def test_rejects_malformed_measurements_and_wrong_totals(self):
        for path, value in [
            (("rounds", 1, "warmup"), True),
            (("rounds", 0, "round"), False),
            (("rounds", 1, "measurements", "seq_read", "elapsed_ns"), 0),
            (("rounds", 2, "measurements", "rand_4k_write", "operations"), 40),
            (("rounds", 2, "measurements", "rand_4k_write", "sync_ns"), -1),
            (("rounds", 2, "measurements", "seq_read", "bytes"), 1024),
            (("summary", "measurements", "seq_write", "sync_ns"), 1),
            (("summary", "measurements", "rand_4k_read", "latency_ns", "p95"), 0),
            (("summary", "sequential_read_mb_s"), 133.3333333333),  # arithmetic mean of rates
            (("summary", "random_4k_write_iops"), float("nan")),
            (("summary", "peak_write_mb_s"), 500),  # includes warmup
        ]:
            data = example()
            target = data
            for part in path[:-1]:
                target = target[part]
            target[path[-1]] = value
            with self.subTest(path=path), self.assertRaises(CliError):
                validate_report(data, VOLUME, job_id="job1", **OPTIONS)


if __name__ == "__main__":
    unittest.main()
