"""Linux-only sparse NTFS images. No device paths or existing images accepted."""
import argparse
import os
from pathlib import Path
from statistics import median
import subprocess
import tempfile
import zlib
from unittest.mock import patch

from ntfs_fixture import extent
from run_ntfs_groups import LIMITS, MIB, Trial, consistency, require
from run_ntfs_layouts import HEADER, discover, snapshot
from run_ntfs_prototype import build, invoke

GIB = 1024 * MIB
SECTOR = 512


class SparseTrial(Trial):
    def __init__(self, directory, binary, size):
        self.binary = binary
        self.ranges = True
        self.seed = directory / "seed"
        self.image = directory / "trial"
        self.log = directory / "journal"
        self.log.touch(mode=0o600, exist_ok=False)
        with self.seed.open("xb") as f:
            f.truncate(size)
            # A sparse-aware host filesystem is essential for the 1 TiB case.
            require(not os.fstat(f.fileno()).st_blocks, "Expected sparse file")
        subprocess.run(["mkntfs", "-Q", "-F", "-s", "512", "-c", "4096", self.seed],
                       capture_output=True, check=True, timeout=90)
        invoke(binary, self.seed, "seed", "-")
        self.base, self.length = extent(self.seed, 6, 0x80)
        require(self.length == size // 32768, "Unexpected bitmap")
        self.free = int(invoke(binary, self.seed, "space", "-"))

    def fresh(self):
        require(not self.log.stat().st_size, "Pending transaction")
        subprocess.run(["cp", "--sparse=always", self.seed, self.image], check=True, timeout=30)

    def bitmap(self):
        with self.image.open("rb") as f:
            return os.pread(f.fileno(), self.length, self.base)

    def verify_size(self, written):
        require(not self.log.stat().st_size, "Pending journal")
        require(int(invoke(self.binary, self.image, "space", "-")) == self.free - written,
                "Allocation leak")
        self.verify_content(written)


def sectors(t, old, current):
    saved = t.log.read_bytes()
    require(int.from_bytes(saved[:8], "little") == len(saved), "Length")
    pos, seen = 8, set()
    for i in range(128):
        if pos == len(saved):
            break
        _, _, offset, length, _, _ = HEADER.unpack_from(saved, pos)
        pos += HEADER.size
        if i >= 2:
            start = offset - t.base
            require(0 <= start <= t.length - SECTOR and start % SECTOR == 0 and
                    start not in seen and length == SECTOR, "Duplicate or misplaced sector")
            require(saved[pos:pos+length] == old[start:start+length], "Lost original bitmap")
            seen.add(start)
        pos += length
    changed = {start for start in range(0, len(old), SECTOR)
               if old[start:start+SECTOR] != current[start:start+SECTOR]}
    require(pos == len(saved) and len(seen) >= 2 and seen == changed, "Incorrect coverage")
    return len(seen)


def reject_invalid(t, saved):
    # A valid CRC alone cannot authorize replay outside the bitmap or
    # duplicate the first copy of a sector. Check before any restore.
    layout = discover(t.seed, 4096)
    before = list(snapshot(t.image, layout))
    size = HEADER.size + SECTOR
    dev, ino, _, length, _, magic = HEADER.unpack_from(saved, len(saved) - size)
    old = saved[-SECTOR:]
    fields = dev, ino, t.base + t.length, length
    crc = zlib.crc32(old, zlib.crc32(HEADER.pack(*fields, 0, magic)))
    for bad in (saved[:-1], saved[:-size] + saved[-2*size:-size],
                saved[:-size] + HEADER.pack(*fields, crc, magic) + old):
        t.log.write_bytes(bad)
        with t.image.open("r+b") as f, t.log.open("r+b") as j:
            rc = subprocess.run([t.binary, str(f.fileno()), "ntfs", "remount", "-"],
                                pass_fds=(f.fileno(), j.fileno()), timeout=30,
                                env=dict(os.environ, BLD_TEST_JOURNAL_FD=str(j.fileno()))).returncode
        require(rc == 79 and t.log.read_bytes() == bad and
                list(snapshot(t.image, layout)) == before, "Invalid log replayed")
    t.log.write_bytes(saved)


def publication(t):
    # Stop inside the second group. The first group must survive every cut.
    reference = None
    cases = 0
    generations = ("batch",) if t.ranges == 2 else ("initial", "first", "later")
    for generation in generations:
        for step in ("partial", "complete", "synced", "renamed", "durable"):
            phase = f"publish-{generation}-{step}"
            t.fresh()
            rc, lines = t.run("group", phase, 32)
            require(rc == 77 and lines == [f"ACK {32*MIB}"], (phase, rc, lines))
            if reference is None:
                reference = t.bitmap()
            visible = t.log.read_bytes()
            old = {"initial": 0, "first": 5208, "later": 5760, "batch": 0}[generation]
            new = 6864 if generation == "batch" else (5208 if not old else old + 552)
            require(len(visible) == (new if step in ("renamed", "durable") else old),
                    (phase, len(visible)))
            require(t.run("remount", "-")[0] == 0 and t.bitmap() == reference, phase)
            t.verify_size(32 * MIB)
            cases += 1
    print(t.binary.name, t.ranges, cases, "publication cuts passed", flush=True)


def recovery(t):
    # The first acknowledged group is the independent rollback reference.
    reference = None
    middle = ("collected",) if t.ranges == 2 else ("bitmap-synced", "next-sector")
    for phase in ("log-synced", *middle, "image-synced", "data-error"):
        t.fresh()
        rc, lines = t.run("group", phase, 32)
        require(rc == (83 if phase == "data-error" else 77) and lines == [f"ACK {32*MIB}"],
                (phase, rc, lines))
        if reference is None:
            reference = t.bitmap()
        if phase == "image-synced":
            count = sectors(t, reference, t.bitmap())
            saved = t.log.read_bytes()
            reject_invalid(t, saved)
            for _ in range(2):
                require(t.run("remount", "during-undo")[0] == 77 and t.log.read_bytes() == saved,
                        "Interrupted recovery lost log")
        require(t.run("remount", "-")[0] == 0 and t.bitmap() == reference, phase)
        t.verify_size(32 * MIB)
    print(t.binary.name, t.ranges, "1 TiB recovery passed, changed sectors", count, flush=True)


def benchmark(t):
    # Same 32 MiB request and seed. Alternate the order after one warmup.
    modes = [0, 1, 2] if t.length == 32768 else [1, 2]
    samples = {mode: [] for mode in modes}
    for round_no in range(7):
        for mode in modes:
            t.ranges = mode
            t.fresh()
            rc, lines = t.run("group", "bench", 32)
            require(rc == 0 and len(lines) == 2, lines)
            ns, first, writes, barriers = map(int, lines[0].split())
            logged, peak, syncs = map(int, lines[1].split())
            require(peak == logged and barriers == 1, lines)
            if mode == 2:
                require(peak == 6864 and syncs == 4, lines)
            elif mode:
                require(5208 < peak < 8192 and 6 <= syncs <= 20 and syncs % 2 == 0, lines)
            else:
                require(peak == 5208 + HEADER.size + t.length and syncs == 3, lines)
            t.verify_size(32 * MIB)
            if round_no:
                samples[mode].append((ns / 1e6, first / 1e6, writes, peak, syncs))
        modes.append(modes.pop(0))
    for mode, rows in samples.items():
        print(t.binary.name, t.seed.stat().st_size // GIB, "GiB", ("whole", "atomic", "staged")[mode],
              "median ms, first ms, writes, log bytes, extra syncs:",
              *(round(median(col), 3) for col in zip(*rows)), flush=True)


def run(binary, modes):
    with patch.dict(os.environ, BLD_TEST_BITMAP_RANGES="1"):
        if "check" in modes:
            with tempfile.TemporaryDirectory() as tmp:
                trial = Trial(Path(tmp), binary, True)
                for trial.ranges in (1, 2):
                    for limit in LIMITS:
                        consistency(trial, limit)
        for size in (GIB, 1024 * GIB):
            with tempfile.TemporaryDirectory(prefix="bld-sparse-") as tmp:
                trial = SparseTrial(Path(tmp), binary, size)
                if "check" in modes:
                    for trial.ranges in (1, 2):
                        (publication if size == GIB else recovery)(trial)
                if "benchmark" in modes:
                    benchmark(trial)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("modes", nargs="+", choices=("check", "benchmark"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="bld-ranges-") as tmp:
        for binary in build(Path(tmp), groups=True).values():
            run(binary, args.modes)
