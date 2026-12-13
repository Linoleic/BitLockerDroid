from copy import deepcopy
from contextlib import redirect_stdout, redirect_stderr
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import bld_bench

from tools.bld.client import CliError
from tools.bld.comparison import compare


def fixture(batches=1, crypto=False):
    settings = dict(mode="auto", profile="quick", warmup=None, samples=None, write=False, seed=42,
                    crypto_only=crypto, compare_crypto=False, drop_page_cache=False, batches=batches)
    metadata = dict(settings=settings, app=dict(build_type="release", mode="root", benchmark_version=2),
                    environment=dict(model="tablet"), plan=dict(modes=["root"], volume_count=1))
    report = dict(schema_version=3, state="completed", metadata=metadata, groups=[], crypto_microbenchmark=[])
    for batch in range(1, batches + 1):
        if crypto:
            for hw in (True, False):
                report["crypto_microbenchmark"].append(dict(batch=batch, hardware=hw, rounds=1024,
                                                            warmup_us=[10], samples_us=[1000, 2000, 9000]))
            continue
        result = dict(volume_size_bytes=10**10, volume_offset=0, sector_bytes=512,
                      sequential_read_chunk_bytes=524288, sequential_write_chunk_bytes=262144,
                      random_block_bytes=4096, rounds=[dict(measurements=dict(
                          seq_read=dict(offset_bytes=32768), rand_4k_read=dict(offset_bytes=65536)))],
                      summary=dict(measurements=dict(seq_read=dict(bytes=100 * 1048576, elapsed_ns=10**9),
                                                     rand_4k_read=dict(operations=100, elapsed_ns=2 * 10**9))))
        report["groups"].append(dict(batch=batch, volume=dict(label="NC", guid="secret-guid"),
                                     mode="root", result=result, crypto=dict(
                                         mode="root", aes_enabled=True, sha2_enabled=False)))
    return report


class ComparisonTest(unittest.TestCase):
    def test_cli_offline_comparison_and_reject_partial_input(self):
        with TemporaryDirectory() as directory, patch.object(bld_bench, "AdbClient") as adb, \
                redirect_stdout(StringIO()), redirect_stderr(StringIO()):
            root = Path(directory)
            data = fixture(3, crypto=True)
            a, b = root / "a.json", root / "b.json"
            a.write_text(json.dumps(data))
            data["crypto_microbenchmark"][0]["samples_us"] = [1000, 4000, 9000]
            b.write_text(json.dumps(data))
            args = ["compare", str(a), str(b), "--output-dir", directory]
            self.assertEqual(0, bld_bench.main(args))
            output, = root.glob("*/comparison.md")
            self.assertIn("+100.00%、+0.00%、+0.00%", output.read_text(encoding="utf-8"))
            data["state"] = "failed"
            b.write_text(json.dumps(data))
            self.assertEqual(1, bld_bench.main(args))
            self.assertEqual([output], list(root.glob("*/comparison.md")))
            adb.assert_not_called()

    def test_resumption_notes_and_power_change(self):
        old, new = fixture(), fixture()
        new["metadata"]["environment"]["power_save"] = "0"
        env = dict(power_save="0", thermal_status=0, serial="secret-id")
        new["metadata"]["resumes"] = [dict(time="2026-01-01", completed=1, environment=env)]
        md = compare(old, new)
        self.assertIn("后一份报告为非连续实验，共续测 1 次", md)
        self.assertNotIn("前一份报告为非连续实验", md)
        self.assertNotIn("secret-id", md)
        env["power_save"] = "1"
        with self.assertRaisesRegex(CliError, "省电模式变化"):
            compare(old, new)

    def test_trace_conflicts_and_different_builds(self):
        old = fixture()
        old["groups"][0]["volume_info"] = {"filesystem": "NTFS", "cipher": "AES-128"}
        old["metadata"].update(apk={"sha256": "a" * 64}, apk_end={"sha256": "a" * 64})
        new = deepcopy(old)
        new["metadata"].update(apk={"sha256": "b" * 64}, apk_end={"sha256": "b" * 64})
        self.assertIn("b" * 12, compare(old, new))
        for change in (
            lambda d: d["groups"][0]["volume_info"].update(cipher="AES-XTS-128"),
            lambda d: d["groups"][0]["volume_info"].update(filesystem="FAT32"),
            lambda d: d["metadata"]["apk_end"].update(sha256="c" * 64),
            lambda d: d["metadata"].update(conditions=[{"before": {"power_save": "0"},
                                                        "after": {"power_save": "1"}}]),
        ):
            altered = deepcopy(new)
            change(altered)
            with self.assertRaises(CliError):
                compare(old, altered)

    def test_legacy_default_rounds_and_label_change(self):
        old, new = fixture(), fixture()
        del old["metadata"]["plan"], old["metadata"]["settings"]["batches"], old["groups"][0]["batch"]
        new["metadata"]["settings"].update(warmup=1, samples=3)
        new["groups"][0]["volume"].update(guid="SECRET-GUID", label="renamed")
        md = compare(old, new)
        self.assertIn("NC · Root", md)
        self.assertIn("随机读 (IOPS) | 50.000 | 50.000 | +0.00%", md)
        self.assertIn("少于三批", md)
        self.assertIn("未知", md)
        self.assertNotIn("secret", md.lower())

    def test_usb_speed_difference_is_advisory_and_includes_later_batches(self):
        old, new = fixture(2), fixture(2)
        old["groups"][0]["result"]["summary"]["usb_link_speed_mbps"] = 480
        last = new["groups"][1]["result"]["summary"]
        for speed in (None, 480, False, "private-id"):
            last["usb_link_speed_mbps"] = speed
            self.assertNotIn("USB 连接速度记录不一致", compare(old, new))
        last.update(usb_link_speed_mbps=5000, usb_speed_estimated=True)
        md = compare(old, new)
        self.assertIn("NC · Root 的 USB 连接速度记录不一致（480、5000 Mbps）", md)
        self.assertIn("顺序读 (MiB/s) | 100.000 | 100.000", md)

    def test_pair_by_batch_number_and_use_median_of_effective_rates(self):
        old, new = fixture(3), fixture(3)
        for group, seconds in zip(new["groups"], (2, 4, 100)):
            group["result"]["summary"]["measurements"]["seq_read"]["elapsed_ns"] *= seconds
        new["groups"].reverse()
        md = compare(old, new)
        self.assertIn("100.000 | 25.000 | -75.00% | -50.00%、-75.00%、-99.00%", md)
        self.assertNotIn("少于三批", md)

    def test_mismatched_or_incomplete_conditions_rejected(self):
        old = fixture(2)
        for mutate in (
            lambda d: d.update(state="running"),
            lambda d: d["groups"].pop(),
            lambda d: d["groups"][0].update(batch=2),
            lambda d: d["metadata"]["settings"].update(seed=1),
            lambda d: d["metadata"]["settings"].update(drop_page_cache=True),
            lambda d: d["metadata"]["app"].update(build_type="debug"),
            lambda d: d["metadata"]["environment"].update(model="phone"),
            lambda d: d["metadata"]["plan"].update(volume_count=2),
            lambda d: d["groups"][0]["result"].update(sector_bytes=4096),
            lambda d: d["groups"][0]["result"]["rounds"][0]["measurements"]["seq_read"].update(offset_bytes=1),
            lambda d: [g["volume"].update(guid="another-guid") for g in d["groups"]],
            lambda d: [g["volume"].update(guid="") for g in d["groups"]],
            lambda d: [g["crypto"].update(sha2_enabled=True) for g in d["groups"]],
        ):
            new = deepcopy(old)
            mutate(new)
            with self.subTest(mutate=mutate), self.assertRaises(CliError):
                compare(old, new)

    def test_crypto_only_validates_both_conditions_and_excludes_warmup(self):
        old, new = fixture(crypto=True), fixture(crypto=True)
        new["crypto_microbenchmark"].reverse()
        new["crypto_microbenchmark"][0]["samples_us"] = [500, 1000, 1500]
        md = compare(old, new)
        self.assertIn("软件 SHA-256 | 密钥拉伸中位数 (ms) | 2.000 | 1.000 | -50.00%", md)
        self.assertIn("硬件 SHA-256 | 密钥拉伸平均 (ms) | 4.000 | 4.000", md)
        for samples in ([0, 1, 2], [1], [True, 1, 1]):
            new["crypto_microbenchmark"][0]["samples_us"] = samples
            with self.assertRaises(CliError):
                compare(old, new)
        new["crypto_microbenchmark"].pop(0)
        with self.assertRaises(CliError):
            compare(old, new)


if __name__ == "__main__":
    unittest.main()
