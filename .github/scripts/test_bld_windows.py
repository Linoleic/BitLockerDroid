from contextlib import redirect_stderr
from copy import deepcopy
from io import StringIO
import unittest

from tools import bld_bench
from tools.bld.benchmark import verify_rotation
from tools.bld.client import CliError
from tools.bld.comparison import compare
from tools.bld.evaluation import preview_plan
from tools.bld.stability import stability
from test_bld_stability import storage


def rotating():
    report = storage()
    settings = report["metadata"]["settings"]
    settings.update(windows="rotate", seed=0)
    for group in report["groups"]:
        result = group["result"]
        seed = 4 * (group["batch"] - 1)
        result.update(volume_size_bytes=1024 * 2**20 + 32768, seed=seed,
                      profile="quick", warmup_rounds=1, samples=3)
        for i, row in enumerate(result["rounds"]):
            row["measurements"]["seq_read"]["offset_bytes"] = 32768 + (seed + i) * 32 * 2**20
            row["measurements"]["rand_4k_read"]["offset_bytes"] = 32768 + (32 + seed + i) * 16 * 2**20
    return report


class WindowTests(unittest.TestCase):
    def test_preview_separates_modes_and_includes_warmup(self):
        args = bld_bench.parse_args(["plan", "--start-mode", "root", "--mode", "both", "--batches", "3",
                                     "--profile", "standard", "--windows", "rotate"])
        steps = preview_plan(args)["steps"]
        self.assertEqual([42, 81, 94, 55, 68, 107], [s["seed"] for s in steps])
        args.windows = "repeat"
        self.assertEqual([42] * 6, [s["seed"] for s in preview_plan(args)["steps"]])

    def test_incompatible_options_and_overflow(self):
        with redirect_stderr(StringIO()):
            for flags in (["--crypto-only"], ["--drop-page-cache"], ["--batches", "2", "--seed", "2147483647"]):
                with self.assertRaises(SystemExit):
                    bld_bench.parse_args(["run", "--windows", "rotate", *flags])

    def test_rotate_reports_match_by_batch(self):
        data = rotating()
        other = deepcopy(data)
        other["groups"].reverse()
        self.assertIn("+0.00%", compare(data, other))
        self.assertIn("互不重叠", stability(data))
        other["metadata"]["settings"]["windows"] = "repeat"
        with self.assertRaises(CliError):
            compare(data, other)

    def test_bad_seed_or_offset_rejected(self):
        for field in ("seq_read", "rand_4k_read", "seed"):
            data = rotating()
            result = data["groups"][1]["result"]
            if field == "seed":
                result["seed"] += 1
            else:
                result["rounds"][0]["measurements"][field]["offset_bytes"] += 4096
            with self.assertRaises(CliError):
                stability(data)

    def test_small_volume_or_cross_workload_collision(self):
        data = rotating()
        result = data["groups"][0]["result"]
        settings = data["metadata"]["settings"]
        result["volume_size_bytes"] = 300 * 2**20
        with self.assertRaisesRegex(CliError, "too small"):
            verify_rotation(result, settings, 1)
        result["volume_size_bytes"] = 512 * 2**20 + 32768
        for i, row in enumerate(result["rounds"]):
            row["measurements"]["rand_4k_read"]["offset_bytes"] = 32768 + (16 + i) * 16 * 2**20
        with self.assertRaisesRegex(CliError, "overlap"):
            verify_rotation(result, settings, 1)
