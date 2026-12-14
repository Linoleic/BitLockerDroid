"""Run with python native/tests/test_metadata_bench.py (no Android required)."""
import unittest
import metadata_bench as bench


def batch(order, micros):
    rows = ["block_bytes,valid_copy,round,warmup,iterations,elapsed_ns"]
    cases = [(size, copy) for size in bench.BLOCKS for copy in bench.COPIES]
    if order == "reverse":
        cases.reverse()
    for size, copy in cases:
        for i in range(13):
            elapsed = (999 if i < 3 else micros) * 1024000
            rows.append(f"{size},{copy},{i},{int(i < 3)},1024,{elapsed}")
    return "\n".join(rows)


class MetadataBenchmarkTest(unittest.TestCase):
    def test_balanced_pairs(self):
        schedule = list(bench.schedule())
        self.assertEqual(len(schedule), 12)
        for impl in ("c", "rust"):
            self.assertEqual([order for _, order, who in schedule if who == impl],
                             ["forward", "reverse", "forward"] * 2)
            self.assertEqual(sum(who == impl for _, _, who in schedule[::2]), 3)

    def test_report_excludes_warmups_and_uses_batch_median(self):
        runs = []
        for pair, order, impl in bench.schedule():
            micros = 10 if impl == "c" else (50 if pair == 1 else 9)
            runs.append(dict(batch=pair, backend=order, implementation=impl,
                             cases=bench.summarize(batch(order, micros), order)))
        meta = dict(soc="test", cpu=7, android="test", sha256="c", rust_sha256="r", runs=runs)
        self.assertEqual(bench.comparison(meta).count("| 10.000 | 9.000 | -10.00% |"), 8)
        runs.pop()
        with self.assertRaises(ValueError):
            bench.comparison(meta)

    def test_reject_wrong_order_or_missing_round(self):
        text = batch("reverse", 12)
        with self.assertRaises(ValueError):
            bench.summarize(text, "forward")
        with self.assertRaises(ValueError):
            bench.summarize(text.rsplit("\n", 1)[0], "reverse")


if __name__ == "__main__":
    unittest.main()
