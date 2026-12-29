"""Linux host only: compare pre-submitted NTFS groups and serial 4 MiB calls."""
import argparse
import csv
import os
from pathlib import Path
import shutil
from statistics import median
import subprocess
import sys
import tempfile

from ntfs_fixture import NtfsFixture
from run_ntfs_prototype import build, invoke

MIB = 1 << 20
CHUNK = 4 * MIB
LIMITS = (4, 8, 16, 32)
LOG_SIZE = 9344


def require(condition, detail):
    if not condition:
        raise RuntimeError(detail)


class Trial:
    def __init__(self, directory, binary, ranges=False):
        self.ranges = ranges
        self.binary = binary
        self.seed = directory / "seed"
        self.image = directory / "trial"
        self.log = directory / "journal"
        self.log.touch(mode=0o600, exist_ok=False)
        with self.seed.open("xb") as f:
            f.truncate(128 * MIB)
        subprocess.run(["mkntfs", "-Q", "-F", "-s", "512", self.seed], check=True,
                       capture_output=True, timeout=30)
        invoke(binary, self.seed, "seed", "-")
        self.fixture = NtfsFixture(self.seed)

    def run(self, operation, phase, limit=None):
        with self.image.open("r+b") as f, self.log.open("r+b") as journal:
            cmd = [self.binary, str(f.fileno()), "ntfs", operation, phase]
            if limit is not None:
                cmd.append(str(limit))
            result = subprocess.run(cmd, pass_fds=(f.fileno(), journal.fileno()),
                                    env=dict(os.environ, BLD_TEST_JOURNAL_FD=str(journal.fileno()),
                                             BLD_TEST_BITMAP_RANGES=str(int(self.ranges))),
                                    capture_output=True, timeout=60)
        require(result.returncode in (0, 77, 78, 83), (operation, phase, result.returncode,
                                                  result.stderr[-500:]))
        return result.returncode, result.stdout.decode().splitlines()

    def fresh(self):
        require(not self.log.stat().st_size, "Pending transaction before next case")
        shutil.copyfile(self.seed, self.image)

    def verify(self, first, second=0):
        require(not self.log.stat().st_size, "Journal not cleared")
        problems = self.fixture.check(self.image)
        require(not problems, problems)
        self.verify_content(first, second)

    def verify_content(self, first, second=0):
        require(invoke(self.binary, self.image, "read", "/guard.bin") == b"G" * 4096, "Guard")
        # Compare the full stream, including all previously acknowledged chunks.
        with subprocess.Popen(["ntfscat", self.image, "/probe.bin"], stdout=subprocess.PIPE) as p:
            require(p.stdout.read(8192) == b"A" * 8192, "Seed content")
            for base, length in ((ord("B"), first), (ord("K"), second)):
                for pos in range(0, length, CHUNK):
                    size = min(CHUNK, length - pos)
                    require(p.stdout.read(size) == bytes([base + pos // CHUNK]) * size,
                            (self.binary.name, "data mismatch", base, pos))
            require(not p.stdout.read(1) and p.wait(timeout=10) == 0, "Unexpected tail or read error")


def consistency(trial, limit):
    label = f"{trial.binary.name} {limit} MiB"
    size = limit * MIB
    staged = trial.ranges == 2
    if trial.ranges:
        label += " staged" if staged else " ranges"
    def check(phase):
        trial.fresh()
        rc, lines = trial.run("group", phase, limit)
        prefix = CHUNK if phase == "serial-cut" else size
        committed = phase in ("committed", "returned", "tail")
        tail = size - CHUNK + 37 if phase == "tail" else size
        ack = [f"ACK {prefix}"]
        if phase in ("returned", "tail") or rc == 78:
            ack.append(f"ACK {prefix + tail}")
        require(lines == ack, (label, phase, lines, ack))
        if rc == 78:
            require(phase.startswith("block-") and not trial.log.stat().st_size, "Invalid end")
            return False
        length = trial.log.stat().st_size
        if trial.ranges:
            unpublished = staged and phase in ("collected", "data-error")
            require(not length if committed or unpublished else
                    5208 <= length <= 5208 + 8 * 552 and (length - 5208) % 552 == 0,
                    (label, phase, length))
        else:
            require(length == (0 if committed else LOG_SIZE), (label, phase, length))
        require(rc == (83 if phase in ("data-error", "replay-short") else 77),
                (label, phase, rc, trial.log.stat().st_size))
        if phase == "image-synced":
            require(trial.run("remount", "during-undo")[0] == 77, "Recovery did not stop")
            require(trial.log.stat().st_size == length, "Lost journal during recovery")
        require(trial.run("remount", "-")[0] == 0, "Recovery failed")
        trial.verify(prefix, tail if committed else 0)
        return True

    phases = ("log-synced", "image-synced", "committed", "returned",
              "tail-cut", "tail", "serial-cut", "data-error")
    if trial.ranges:
        phases += ("collected", "replay-short") if staged else ("bitmap-synced",)
    for phase in phases:
        check(phase)
    for index in range(1, 129):
        if not check(f"block-{index}"):
            require(index > 1, "No physical writes")
            print(f"{label}: {index-1} block exits + {len(phases)} boundary cases passed",
                  file=sys.stderr, flush=True)
            return
    raise RuntimeError("Unexpected number of writes")


def benchmark(trials):
    report = csv.writer(sys.stdout, lineterminator="\n")
    report.writerow(["variant", "limit_MiB", "request_MiB", "round", "ms", "first_ack_ms", "image_writes",
                     "barriers", "log_bytes", "peak_log_bytes", "extra_fsyncs"])
    order = [(trial, limit, limit) for limit in LIMITS for trial in trials]
    # Even with a 32 MiB ceiling, eight independent synchronous calls must
    # still create eight separate transactions.
    order.extend((trial, 32, 4) for trial in trials)
    times = {key: [] for key in order}
    for i in range(1 + len(order)):
        start = i % len(order)
        for trial, limit, request in order[start:] + order[:start]:
            trial.fresh()
            rc, lines = trial.run("group", "bench" if limit == request else "serial", limit)
            require(rc == 0 and len(lines) == 2, (rc, lines))
            ns, first, writes, barriers = map(int, lines[0].split())
            logged, peak, syncs = map(int, lines[1].split())
            groups = 32 // request
            require((logged, peak, syncs, barriers) == (groups * LOG_SIZE, LOG_SIZE, 3 * groups, 1),
                    (trial.binary.name, limit, lines))
            trial.verify(32 * MIB)
            report.writerow([trial.binary.name, limit, request, i, ns / 1e6, first / 1e6, writes,
                             barriers, logged, peak, syncs])
            sys.stdout.flush()
            if i:
                times[trial, limit, request].append(ns / 1e6)
    for (trial, limit, request), samples in times.items():
        print(f"{trial.binary.name} limit={limit} request={request} MiB: "
              f"{median(samples):.3f} ms", file=sys.stderr)


def run(directory, probes, modes):
    trials = []
    for name, binary in probes.items():
        work = directory / (name + "-images")
        work.mkdir()
        trials.append(Trial(work, binary))
    if "benchmark" in modes:
        benchmark(trials)
    if "check" in modes:
        for trial in trials:
            for limit in LIMITS:
                consistency(trial, limit)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("modes", nargs="+", choices=("check", "benchmark"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="bld-groups-") as tmp:
        root = Path(tmp)
        run(root, build(root, groups=True), args.modes)
