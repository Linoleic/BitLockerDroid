"""Fingerprint the APK files installed on the selected Android device."""

import hashlib
import re
import shlex

from .client import PACKAGE, CliError


def installed_apk(client):
    """Count splits excluding the base. Never retain install paths or raw ADB errors."""
    result = {"sha256": None, "algorithm": None, "split_count": None}
    try:
        lines = client.shell(f"pm path {PACKAGE}").splitlines()
        paths = [line[len("package:"):] for line in lines if line.startswith("package:/")]
        if (not paths or len(set(paths)) != len(lines)
                or any(not path.endswith(".apk") or "\x00" in path for path in paths)):
            return result
        result["split_count"] = len(paths) - 1
        output = client.shell(shlex.join(["sha256sum", *paths])).splitlines()
    except (CliError, OSError):
        return result

    if len(output) != len(paths):
        return result
    hashes = []
    for path, line in zip(paths, output):
        fields = line.split(maxsplit=1)
        if len(fields) != 2 or fields[1] != path or not re.fullmatch(r"[0-9a-fA-F]{64}", fields[0]):
            return result
        hashes.append(bytes.fromhex(fields[0]))
    if len(hashes) == 1:
        result.update(sha256=hashes[0].hex(), algorithm="sha256")
    else:
        # Fixed-width binary digests preserve multiplicity, independent of install path or order.
        fingerprint = hashlib.sha256(b"".join(sorted(hashes))).hexdigest()
        result.update(sha256=fingerprint, algorithm="sha256-sorted-binary-digests-v1")
    return result
