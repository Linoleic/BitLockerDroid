"""Best-effort Linux partition read accounting over the existing ADB shell."""

import re

from .client import CliError


def snapshot(client, volume):
    """Read only the exact partition. Never elevate or substitute whole-disk counters."""
    target = volume.get("id")
    if not isinstance(target, str):
        return None
    match = re.fullmatch(r"/dev/block/([A-Za-z0-9_][A-Za-z0-9_.-]*)", target.partition("#")[0])
    if not match:
        return None
    # Keep the same sysfs directory open for all reads. The partition attribute
    # is absent on whole disks. The inode helps detect a re-created partition.
    command = f"cd /sys/class/block/{match[1]} && stat -c %i . && cat dev partition stat"
    try:
        inode, dev, partition, stats = client.shell(command, timeout=5).splitlines()
        fields = stats.split()
        if (not re.fullmatch(r"[0-9]+:[0-9]+", dev)
                or not all(re.fullmatch(r"[1-9][0-9]*", x) for x in (inode, partition))
                or len(fields) < 11 or not all(re.fullmatch(r"[0-9]+", x) for x in fields)):
            return None
        # Linux block statistics count 512-byte sectors regardless of logical sector size.
        return {"identity": (target, dev, partition, inode),
                "read_ios": int(fields[0]), "read_bytes": int(fields[2]) * 512,
                "read_ms": int(fields[3])}
    except (CliError, OSError, ValueError):
        return None


def delta(before, after):
    """Return interval totals, including readahead and concurrent activity on this partition."""
    if not before or not after or before["identity"] != after["identity"]:
        return None
    changes = {field: after[field] - before[field] for field in ("read_bytes", "read_ios", "read_ms")}
    return changes if min(changes.values()) >= 0 else None
