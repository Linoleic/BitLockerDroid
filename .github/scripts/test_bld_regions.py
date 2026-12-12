from contextlib import redirect_stderr
from io import StringIO
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from tools import bld_bench
from tools.bld import regions
from tools.bld.benchmark import rotation_offsets, planned_ranges, window_slot
from tools.bld.client import CliError
from tools.bld.evaluation import preview_plan
from test_bld_benchmark import example, OPTIONS, VOLUME

MIB = 2**20
SIZE = 32768 + 4096 * MIB


def trial():
    return dict(volume_guid="AB", volume_size_bytes=SIZE, random_region_bytes=16*MIB,
                rounds=[dict(warmup=True, measurements=dict(
                    seq_read=dict(offset_bytes=32768, bytes=32*MIB),
                    rand_4k_read=dict(offset_bytes=32768 + 2048*MIB, bytes=4096)))])


class RegionTests(unittest.TestCase):
    def test_default_windows(self):
        for flags, expected in (([], "repeat"), (["--batches", "2"], "rotate"),
                                (["--batches", "3", "--crypto-only"], "repeat"),
                                (["--batches", "3", "--drop-page-cache"], "repeat"),
                                (["--batches", "3", "--windows", "repeat"], "repeat"),
                                (["--avoid", "old.json"], "rotate")):
            self.assertEqual(expected, bld_bench.parse_args(["run", *flags]).windows)
        with redirect_stderr(StringIO()):
            for flags in (["--start-mode", "root"], ["--windows", "repeat"], ["--crypto-only"],
                          ["--drop-page-cache"]):
                with self.assertRaises(SystemExit):
                    bld_bench.parse_args(["plan", "--avoid", "old.json", *flags])

    def test_order_independent_mode_slots_and_legacy_pairing(self):
        expected = {"root": [42, 46, 50], "non-root": [54, 58, 62]}
        for start in expected:
            args = bld_bench.parse_args(["plan", "--start-mode", start, "--mode", "both", "--batches", "3"])
            plan = preview_plan(args)
            for mode, seeds in expected.items():
                self.assertEqual(seeds, [s["seed"] for s in plan["steps"] if s["mode"] == mode])
        self.assertEqual((1, 3), window_slot({"mode": "both", "batches": 3}, 1, "non-root"))
        with self.assertRaises(SystemExit), redirect_stderr(StringIO()):
            bld_bench.parse_args(["run", "--mode", "both", "--batches", "2", "--seed", "2147483640"])

    def test_intervals_touching_and_containment(self):
        self.assertFalse(regions.overlaps([(0, 2), (4, 6)], [(2, 4)]))
        self.assertTrue(regions.overlaps([(0, 10)], [(2, 4)]))
        self.assertTrue(regions.overlaps([(3, 4)], [(0, 5), (2, 3)]))

    def test_history_includes_warmup_full_random_regions_and_inherited_windows(self):
        data = dict(groups=[dict(volume={"guid": "AB"}, result=trial())],
                    metadata={"plan": {"excluded": {"ab": [[500, 900]]}}})
        with patch.object(regions, "load_report", return_value=data):
            path = Path("prior.json")
            prior = regions.history([path, path], ["ab", "cd"])
            self.assertEqual([], prior["cd"])
            self.assertEqual(3, len(prior["ab"]))
            self.assertIn((500, 900), prior["ab"])
            self.assertEqual(16*MIB, prior["ab"][-1][1] - prior["ab"][-1][0])
            with self.assertRaises(CliError):
                regions.history([path], ["other"])
        with self.assertRaises(CliError):
            regions.verify_history(trial(), prior)
        regions.verify_history(trial(), {"ab": [(0, 32768)]})

    def test_saved_dual_mode_manifest_and_history_revalidated(self):
        settings = dict(OPTIONS, mode="both", batches=2, split_modes=True, windows="rotate", write=False)
        plan = dict(avoid_reports=1, avoid_ranges=1, excluded={"abc": [[0, 32768]]})
        data = dict(schema_version=3, metadata=dict(settings=settings, plan=plan), groups=[])
        slots = rotation_offsets("quick", 42, 3, 4, SIZE, 512)
        for mode, slot in (("root", 0), ("non-root", 2), ("non-root", 3), ("root", 1)):
            result = example(write=False)
            result.update(seed=42 + 3 * slot, mode=mode, volume_size_bytes=SIZE, sector_bytes=512)
            for index, row in enumerate(result["rounds"]):
                for key, series in slots.items():
                    row["measurements"][key]["offset_bytes"] = series[3 * slot + index]
            data["groups"].append(dict(batch=slot % 2 + 1, mode=mode, result=result, volume=VOLUME))
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "results.json"
            path.write_text(json.dumps(data))
            history = regions.history([path], ["abc"])
            self.assertEqual(25, len(history["abc"]))
            plan["excluded"]["abc"] = [history["abc"][-1]]
            path.write_text(json.dumps(data))
            with self.assertRaisesRegex(CliError, "exclusion plan"):
                regions.load_report(path)
            plan["excluded"]["abc"] = []
            path.write_text(json.dumps(data))
            with self.assertRaisesRegex(CliError, "incomplete"):
                regions.load_report(path)

    def test_geometry_must_match_when_splitting_modes(self):
        result = trial()
        result.update(sector_bytes=512)
        layouts = {}
        regions.check_layout(result, {"split_modes": True}, layouts)
        with self.assertRaises(CliError):
            regions.check_layout(dict(result, sector_bytes=4096), {"split_modes": True}, layouts)

    def test_common_seed_across_volumes_and_profiles(self):
        sizes = {"ab": (SIZE, 512), "cd": (SIZE, 512)}
        # Two adjacent 32 MiB Quick regions also exclude the first 128 MiB Standard window.
        prior = {"ab": [(32768, 32768+64*MIB)], "cd": [(32768+128*MIB, 32768+256*MIB)]}
        seed = regions.allocate("standard", 0, 2, 2, sizes, prior)
        self.assertEqual(2, seed)
        windows = planned_ranges("standard", rotation_offsets("standard", seed, 2, 2, SIZE, 512))
        self.assertFalse(any(regions.overlaps(windows, ranges) for ranges in prior.values()))
        with self.assertRaises(CliError):
            regions.allocate("quick", 0, 1, 1, {"ab": (None, 512)}, prior)
        with self.assertRaises(CliError):
            regions.allocate("quick", 2147483647, 1, 1, {"ab": (SIZE, 512)}, {"ab": [(0, SIZE)]})
