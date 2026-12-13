import codecs
import csv
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools.bld.report import partition_note, save_reports


def sample(index, seconds, warmup=False):
    return {"round": index, "warmup": warmup, "measurements": {
        "seq_read": {"bytes": 100 * 1048576, "elapsed_ns": seconds * 10**9, "sync_ns": 0},
        "rand_4k_write": {"bytes": 50 * 4096, "operations": 50, "elapsed_ns": seconds * 10**9,
                          "sync_ns": 2000000, "latency_ns": {"p50": 300000, "max": 2500000}},
    }}


def example():
    return {
        "schema_version": 3, "state": "completed",
        "metadata": {"time": "2026-01-01", "app": {"version": "demo", "device_id": "hidden"},
                     "environment": {"serial": "not-public"}, "settings": {}},
        "groups": [{
            "mode": "root", "volume": {"label": "数据", "guid": "private-guid"},
            "crypto": {"aes_enabled": True, "sha2_enabled": False},
            "result": {"profile": "quick", "seed": 0, "warmup_rounds": 1, "samples": 2,
                       "verification": "passed", "volume_path": "/dev/block/private",
                       "rounds": [sample(0, 4, True), sample(1, 1), sample(2, 10)],
                       "summary": {"measurements": {
                           "seq_read": {"bytes": 200 * 1048576, "elapsed_ns": 11 * 10**9, "sync_ns": 0},
                           "rand_4k_write": {"operations": 100, "bytes": 100 * 4096,
                                             "elapsed_ns": 11 * 10**9, "sync_ns": 4000000,
                                             "latency_ns": {"p50": 300000, "p99": 1234000, "max": 2500000}},
                       }}},
        }],
        "crypto_microbenchmark": [],
    }


class ReportTest(unittest.TestCase):
    def setUp(self):
        temp = TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name) / "results"

    def render(self, data):
        save_reports(self.directory, data)
        self.assertEqual(json.loads((self.directory / "results.json").read_text(encoding="utf-8")), data)
        csv_path = self.directory / "rounds.csv"
        self.assertTrue(csv_path.read_bytes().startswith(codecs.BOM_UTF8))
        with csv_path.open(encoding="utf-8-sig", newline="") as stream:
            return (self.directory / "report.md").read_text(encoding="utf-8"), list(csv.DictReader(stream))

    def test_resume_history_and_recovered_export_are_redacted(self):
        data = example()
        meta = data["metadata"]
        meta["interruptions"] = [dict(time="2026-01-02", completed=0, reason="uncertain"),
                                 dict(time="secret-path", completed=0, reason="secret-error")]
        meta["resumes"] = [dict(time="2026-01-03", completed=0, recovery="exported",
                                environment=dict(battery_percent=73, battery_temperature_c=26.4,
                                                 thermal_status=0, power_save="0", serial="secret-serial")),
                           dict(time="2026-01-04", completed=1, recovery="secret-recovery", environment={})]
        data["groups"][0].update(recovered=True, partition_io=None)
        md, rows = self.render(data)
        self.assertIn("非连续实验，共续测 2 次", md)
        self.assertIn("2026-01-02 任务状态未确认，已完成 0 组", md)
        self.assertIn("| 续测 1 | 2026-01-03 | 0 | 补导出原任务 | 73 | 26.4 | 0 | 0 |", md)
        self.assertIn("| 续测 2 | 2026-01-04 | 1 | — |", md)
        self.assertIn("续测时补导出原任务结果，分区读取计数不可用", md)
        self.assertNotIn("secret-", md + str(rows))

    def test_context_preserves_zero_and_unknown_values(self):
        data = example()
        apk = {"sha256": "a" * 64}
        step = dict(batch=1, mode="root", before={"thermal_status": 0}, after={"thermal_status": 1})
        data["metadata"].update(apk=apk, apk_end=apk, conditions=[step])
        data["groups"][0]["volume_info"] = dict(filesystem="NTFS", cipher="AES-128",
                                               sector_size_bytes=512, size_bytes=2**30, free_bytes=None)
        md, _ = self.render(data)
        self.assertIn("a" * 64, md)
        self.assertIn("0 → 1", md)
        self.assertIn("NTFS · AES-128 · 扇区 512 B · 容量 1.00 GiB · 可用 未知", md)

    def test_usb_link_capability_and_confirmed_slow_link(self):
        data = example()
        summary = data["groups"][0]["result"]["summary"]
        summary.update(usb_link_speed_mbps=480, usb_max_speed_mbps=5000, usb_transport="BOT",
                       usb_speed_estimated=False, usb_speed_limited=True)
        md, rows = self.render(data)
        self.assertIn("USB · 当前 480 Mbps · 设备最高 5000 Mbps · BOT", md)
        self.assertIn("连接速度低于设备能力", md)
        summary.update(usb_link_speed_mbps=5000, usb_max_speed_mbps=10000, usb_transport="UAS",
                       usb_speed_estimated=True, usb_speed_limited=None)
        md, updated = self.render(data)
        self.assertIn("USB · 当前 5000 Mbps（估算） · 设备最高 10000 Mbps · UAS", md)
        self.assertNotIn("连接速度低于设备能力", md)
        self.assertEqual(rows, updated)

    def test_usb_legacy_or_untrusted_optional_fields(self):
        data = example()
        summary = data["groups"][0]["result"]["summary"]
        summary.update(usb_link_speed_mbps=480, usb_speed="private legacy description")
        md, _ = self.render(data)
        self.assertIn("USB · 当前 480 Mbps", md)
        self.assertNotIn("private", md)
        self.assertNotIn("设备最高", md)
        summary.update(usb_link_speed_mbps=False, usb_max_speed_mbps=-1, usb_transport="private-id",
                       usb_speed_limited=True)
        md, _ = self.render(data)
        self.assertNotIn("USB ·", md)
        self.assertNotIn("private", md)

    def test_warmup_excluded_and_rates_weighted_by_time(self):
        md, rows = self.render(example())
        self.assertIn("18.18 | 25.000 | 55.00 | 32.50 | 77.50 | 45.00", md)
        self.assertIn("随机写 (IOPS) | 9.09", md)
        self.assertIn("| 4.000 |", md)
        self.assertIn("110.000 | 0.300 | — | 1.234 | 2.500", md)
        self.assertEqual([r["warmup"] for r in rows], ["True", "False", "False"])
        self.assertEqual(rows[1]["label"], "数据")
        self.assertEqual(float(rows[2]["seq_read_mib_s"]), 10.0)
        self.assertEqual(rows[2]["rand_4k_write_p99_ns"], "")
        self.assertEqual(rows[2]["rand_4k_write_sync_ns"], "2000000")
        for secret in ("hidden", "not-public", "private-guid", "/dev/block/private"):
            self.assertNotIn(secret, md + str(rows))

    def test_single_read_only_sample_and_label_fallback(self):
        data = example()
        data["metadata"]["settings"]["drop_page_cache"] = True
        data["metadata"]["environment"].update(model="M", soc="S", thermal_status=0)
        group = data["groups"][0]
        row = sample(0, 1)
        del row["measurements"]["rand_4k_write"]
        group["result"].update(rounds=[row], samples=1, warmup_rounds=0, verification="not_applicable",
                               summary={"measurements": row["measurements"]})
        for name in ("usb://2001/p4", "=1+2", "+test", "@test", "-test", "private-guid"):
            group["volume"]["label"] = name
            md, rows = self.render(data)
            self.assertNotIn(name, md + str(rows))
            self.assertIn("机型 M · SoC S · 热状态 0", md)
            self.assertIn("每组启动前清理一次 Linux 页缓存", md)
            self.assertIn("100.00 | — | 100.00", md)
            self.assertNotIn("随机写", md)
            self.assertEqual(rows[0]["seq_write_bytes"], "")

    def test_root_partition_notes_include_warmup_and_leave_scores_intact(self):
        data = example()
        group = data["groups"][0]
        result = group["result"]
        result.update(write=False, verification="not_applicable")
        del result["summary"]["measurements"]["rand_4k_write"]
        for row in result["rounds"]:
            del row["measurements"]["rand_4k_write"]
        _, original = self.render(data)
        total = 300 * 2**20
        for ios, size, expected in ((0, 0, "分区读请求为零"), (1, total - 1, "分区读取量低于逻辑读取量"),
                                    (1, total, ""), (1, total + 1, "")):
            with self.subTest(ios=ios, size=size):
                group["partition_io"] = dict(read_ios=ios, read_bytes=size, read_ms=0)
                md, rows = self.render(data)
                self.assertEqual(original, rows)
                note = partition_note(group)
                if expected:
                    self.assertIn(expected, note)
                    self.assertIn(note, md)
                    self.assertNotIn("%", note)
                else:
                    self.assertEqual("", note)

    def test_partition_notes_skip_write_non_root_and_missing_counters(self):
        group = example()["groups"][0]
        group["partition_io"] = dict(read_ios=0, read_bytes=0, read_ms=0)
        self.assertEqual("", partition_note(group))
        group["result"].update(write=False, verification="not_applicable")
        self.assertEqual("", partition_note(dict(group, mode="non-root")))
        self.assertEqual("", partition_note(dict(group, partition_io=None)))
        del group["partition_io"]
        self.assertEqual("", partition_note(group))

    def test_crypto_only_reports_separate_warmup_and_microsecond_values(self):
        data = example()
        data.update(groups=[], crypto_microbenchmark=[
            {"hardware": False, "warmup_us": [10000], "samples_us": [500, 2500], "rounds": 1024}])
        md, rows = self.render(data)
        self.assertIn("软件 | 1024 | 10.000 | 2 | 1.500 | 1.500 | 0.500–2.500", md)
        self.assertEqual([r["stretch_us"] for r in rows], ["10000", "500", "2500"])

    def test_staging_failure_leaves_previous_checkpoint_intact(self):
        data = example()
        data.update(groups=[], state="running")
        self.assertIn("不能作为完整基线", self.render(data)[0])
        original = {p: p.read_bytes() for p in self.directory.iterdir()}
        with patch("tools.bld.report._write_csv", side_effect=OSError("disk full")):
            with self.assertRaises(OSError):
                save_reports(self.directory, example())
        self.assertEqual(original, {p: p.read_bytes() for p in self.directory.iterdir()})


if __name__ == "__main__":
    unittest.main()
