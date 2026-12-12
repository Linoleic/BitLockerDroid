import hashlib
import shlex
import unittest
from unittest.mock import Mock, call

from tools.bld.client import CliError, PACKAGE
from tools.bld.identity import installed_apk


class InstalledApkTests(unittest.TestCase):
    def setUp(self):
        self.client = Mock()

    def identify(self, files):
        paths = "\n".join("package:" + name for name, _ in files)
        hashes = "\n".join(f"{digest}  {name}" for name, digest in files)
        self.client.shell.side_effect = [paths, hashes]
        return installed_apk(self.client)

    def test_single_file_matches_artifact_and_quotes_path(self):
        path = "/data/app/odd name's $dir/base.apk"
        result = self.identify([(path, "AB" * 32)])
        self.assertEqual(result, dict(sha256="ab" * 32, algorithm="sha256", split_count=0))
        self.assertEqual(self.client.shell.call_args_list,
                         [call("pm path " + PACKAGE), call("sha256sum " + shlex.quote(path))])

    def test_split_fingerprint_uses_all_raw_digests_in_stable_order(self):
        files = [("/private/base.apk", "FF" * 32), ("/private/split.apk", "00" * 32)]
        result = self.identify(files)
        expected = hashlib.sha256(bytes(32) + b"\xff" * 32).hexdigest()
        self.assertEqual(result, dict(sha256=expected, split_count=1,
                                      algorithm="sha256-sorted-binary-digests-v1"))
        self.assertEqual(result, self.identify([("/new/split.apk", "00" * 32), ("/new/base.apk", "ff" * 32)]))
        self.assertNotEqual(expected, self.identify([files[0], ("/private/split.apk", "01" * 32)])["sha256"])

    def test_missing_or_malformed_package_list_is_unknown(self):
        for reply in ("", "package:relative.apk", "package:/abc.apk\nunknown",
                      "package:/abc.apk\npackage:/abc.apk", CliError("unavailable")):
            self.client.shell.side_effect = [reply]
            with self.subTest(reply=reply):
                self.assertEqual(installed_apk(self.client), dict(sha256=None, split_count=None, algorithm=None))

    def test_failed_or_partial_hash_never_reports_a_build_identity(self):
        line = "1" * 64 + "  /base.apk"
        for reply in ("", "invalid /base.apk", line, line + "\n" + line, CliError("/base.apk: denied")):
            self.client.shell.side_effect = ["package:/base.apk\npackage:/split.apk", reply]
            with self.subTest(reply=reply):
                self.assertEqual(installed_apk(self.client), dict(sha256=None, split_count=1, algorithm=None))
