from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import bld_bench
from tools.bld.client import CliError
from tools.bld.stability import _diagnostics, stability
from test_bld_comparison import fixture


def storage(batches=3):
    report = fixture(batches)
    for group, scale in zip(report["groups"], [1, 2, 4]):
        result = group["result"]
        result["rounds"] = []
        for index, seconds in enumerate((100, 1, 2, 3)):
            common = dict(offset_bytes=index, elapsed_ns=scale * seconds * 10**9)
            result["rounds"].append(dict(warmup=index == 0, measurements=dict(
                seq_read=dict(common, bytes=100 * 1048576), rand_4k_read=dict(common, operations=10))))
    return report


class StabilityTests(unittest.TestCase):
    def test_effective_rate_and_odd_split(self):
        data = storage()
        row = _diagnostics(data["groups"][0], "seq_read")
        self.assertEqual(row["value"], 50)
        self.assertAlmostEqual(row["warm"][0], -0.98)
        self.assertAlmostEqual(row["first"], 1.5)
        self.assertAlmostEqual(row["drift"], -2 / 3)
        self.assertAlmostEqual(row["prefix"], 1)
        md = stability(data)
        self.assertIn("批次中位数 25.00，范围 12.50–50.00，相对极差 150.0%，相对 MAD 50.0%", md)
        self.assertIn("批次中位数 2.50", md)
        self.assertNotIn("secret-guid", md)
        self.assertIn("读窗口", md)

    def test_non_continuous_experiment_identifies_recovered_batch(self):
        data = storage()
        data["metadata"]["resumes"] = [dict(completed=1, environment={}, recovery="exported")]
        data["groups"][1]["recovered"] = True
        md = stability(data)
        self.assertIn("非连续实验，共续测 1 次", md)
        self.assertIn("第 2 批为续测时补导出", md)

    def test_even_split_and_no_warmup(self):
        row = _diagnostics(dict(warmup_us=[], samples_us=[1000, 3000, 5000, 7000]), "stretch")
        self.assertEqual(row["warm"], [])
        self.assertEqual(row["value"], 4)
        self.assertEqual(row["drift"], 2)
        self.assertEqual(row["prefix"], -0.5)

    def test_short_samples_are_not_treated_as_zero_variation(self):
        data = fixture(2, crypto=True)
        data["metadata"]["settings"].update(warmup=0, samples=1)
        for g in data["crypto_microbenchmark"]:
            g.update(warmup_us=[], samples_us=[1000])
        md = stability(data)
        self.assertIn("少于三批", md)
        self.assertIn("| 1 | 1.00 | — | — | — | — |", md)

    def test_reject_unusable_inputs(self):
        with self.assertRaises(CliError):
            stability(storage(1))
        for mutate in (
            lambda d: d.update(state="failed"),
            lambda d: d["groups"].pop(),
            lambda d: d["groups"][1]["result"].update(sector_bytes=4096),
            lambda d: d["metadata"].update(apk={"sha256": "a"*64}, apk_end={"sha256": "b"*64}),
            lambda d: d["groups"][1]["result"]["rounds"][0]["measurements"]["seq_read"].update(offset_bytes=1),
        ):
            data = storage()
            mutate(data)
            with self.assertRaises(CliError):
                stability(data)

    def test_offline_cli(self):
        with TemporaryDirectory() as tmp, patch.object(bld_bench, "AdbClient") as adb, \
                redirect_stdout(StringIO()), redirect_stderr(StringIO()):
            source = Path(tmp) / "results.json"
            source.write_text(json.dumps(fixture(3, crypto=True)))
            args = ["stability", str(source), "--output-dir", tmp]
            self.assertEqual(0, bld_bench.main(args))
            output, = Path(tmp).glob("*/stability.md")
            self.assertIn("硬件 SHA-256", output.read_text(encoding="utf-8"))
            source.write_text(json.dumps(fixture(1, crypto=True)))
            self.assertEqual(1, bld_bench.main(args))
            self.assertEqual([output], list(Path(tmp).glob("*/stability.md")))
            adb.assert_not_called()
