import unittest
from unittest.mock import Mock

from tools.bld.client import CliError
from tools.bld.diskstats import delta, snapshot


class DiskstatsTests(unittest.TestCase):
    def setUp(self):
        self.client = Mock()
        self.volume = {"id": "/dev/block/sdb1#abc", "sector_size_bytes": 4096}
        self.sample = "162\n8:17\n1\n  10 20 30 40 50 60 70 80 0 12 34"
        self.client.shell.return_value = self.sample

    def test_partition_only_512_byte_units_and_zero_activity(self):
        start = snapshot(self.client, self.volume)
        self.client.shell.assert_called_once_with(
            "cd /sys/class/block/sdb1 && stat -c %i . && cat dev partition stat", timeout=5)
        self.assertEqual(delta(start, start), dict(read_ios=0, read_bytes=0, read_ms=0))
        self.client.shell.return_value = "162\n8:17\n1\n12 99 38 47 50 60 70 80 0 12 34 0 0 0 0 0 0"
        self.assertEqual(delta(start, snapshot(self.client, self.volume)),
                         dict(read_ios=2, read_bytes=4096, read_ms=7))

    def test_unsafe_or_non_block_paths_are_never_executed(self):
        for path in ("usb://123", "/dev/block/../sdb1", "/dev/block/..", "/dev/block/sdb1;id",
                     "/dev/block/sdb1\nls", "/dev/block/$(id)", None):
            with self.subTest(path=path):
                self.assertIsNone(snapshot(self.client, {"id": path}))
        self.client.shell.assert_not_called()

    def test_missing_or_malformed_is_unknown(self):
        for response in (CliError("permission denied"), OSError(), "", "162\n8:17\n1\n1 2 3 4",
                         self.sample.replace("8:17", "invalid"), self.sample.replace("10", "-1"),
                         self.sample.replace("\n1\n", "\n"), self.sample + "\nextra"):
            self.client.shell.side_effect = [response]
            self.assertIsNone(snapshot(self.client, self.volume))
        self.assertIsNone(delta(None, None))

    def test_changed_identity_and_counter_reset(self):
        start = snapshot(self.client, self.volume)
        for token, replacement in (("162", "163"), ("8:17", "8:18"), ("\n1\n", "\n2\n"),
                                   ("10", "9"), ("30", "29"), ("40", "39")):
            self.client.shell.return_value = self.sample.replace(token, replacement)
            self.assertIsNone(delta(start, snapshot(self.client, self.volume)))
        self.client.shell.return_value = self.sample
        self.assertIsNone(delta(start, snapshot(self.client, {"id": "/dev/block/sdb1#def"})))
        self.assertIsNone(delta(start, None))
