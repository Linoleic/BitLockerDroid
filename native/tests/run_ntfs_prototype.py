"""Compare the shipped library with isolated host-only variants."""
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

TESTS = Path(__file__).resolve().parent
EXPERIMENT = TESTS / "ntfs_prototype"


JOURNALED = {"undo", "metadata", "metadata_growth"}


def build(directory, matrix=False, undo=False, metadata=False, groups=False):
    original = TESTS.parent / "third_party" / "libntfs-3g"
    growth = "defer-growth.patch"
    index = original.parent / "patches/libntfs-3g/0001-report-index-error.patch"
    variants = {"baseline": (), "prototype": (growth,)}
    if undo:
        variants = {"baseline": (), "undo": ()}
    if metadata:
        variants.update(undo=(), metadata=(), metadata_growth=(growth,))
    if groups:
        variants = {"metadata": (), "metadata_growth": (growth,)}
    if matrix:
        variants.update(upstream=(index,), upstream_growth=(index, growth))
    probes = {}
    for name, patches in variants.items():
        source = original
        if patches or name in JOURNALED:
            source = directory / (name + "-src")
            shutil.copytree(original, source)
            if index in patches:
                # Windows checkouts can have CRLF in the vendored header.
                for path in ("include/ntfs-3g/index.h", "src/index.c", "src/inode.c"):
                    file = source / path
                    file.write_bytes(file.read_bytes().replace(b"\r\n", b"\n"))
            for patch in patches:
                direction = "--reverse" if patch == index else "--forward"
                subprocess.run(["patch", "--silent", "--batch", direction, "--fuzz=0", "-p1",
                                "-i", EXPERIMENT / patch], cwd=source, check=True)
        probes[name] = directory / name
        command = ["bash", TESTS / "compile_crash_probe.sh", probes[name], source]
        if name == "undo":
            command.append("--undo")
        elif name in JOURNALED:
            command.append("--metadata")
        subprocess.run(command, check=True)
    return probes


def compare(probes, modes):
    failed = False
    for mode in modes:
        if mode == "benchmark":
            benchmark(probes)
            continue
        for name, binary in probes.items():
            if mode == "limits" and not name.startswith("metadata"):
                continue
            if mode == "restarts" and name not in JOURNALED:
                continue
            print(f"=== {name} {mode} ===", flush=True)
            command = [sys.executable, "-B", TESTS / "crash_images.py", binary, "--ntfs-" + mode]
            if name in JOURNALED:
                command.append("--undo")
            result = subprocess.run(command)
            failed |= result.returncode != 0
    return int(failed)


def invoke(binary, image, operation, arg, layout=""):
    with image.open("rb" if operation == "read" else "r+b") as f:
        if binary.name in JOURNALED:
            with tempfile.NamedTemporaryFile(dir=image.parent) as log:
                output = subprocess.check_output(
                    [binary, str(f.fileno()), "ntfs", operation, str(arg)],
                    pass_fds=(f.fileno(), log.fileno()), timeout=60,
                    env=dict(os.environ, BLD_TEST_JOURNAL_FD=str(log.fileno()), BLD_TEST_LAYOUT=layout))
                if os.fstat(log.fileno()).st_size:
                    raise RuntimeError("Unexpected pending transaction after benchmark")
                return output
        return subprocess.check_output([binary, str(f.fileno()), "ntfs", operation, str(arg)],
                                       pass_fds=(f.fileno(),), timeout=60)


def benchmark(probes):
    with tempfile.TemporaryDirectory(prefix="bld-ntfs-bench-") as tmp:
        seed, image = Path(tmp) / "seed", Path(tmp) / "trial"
        with seed.open("xb") as f:
            f.truncate(128 << 20)
        subprocess.run(["mkntfs", "-Q", "-F", "-s", "512", seed], check=True,
                       stdout=subprocess.DEVNULL, timeout=30)
        invoke(probes["baseline"], seed, "seed", "-")
        fixture = NtfsFixture(seed)
        report = csv.writer(sys.stdout, lineterminator="\n")
        extra = ["log_bytes", "peak_log_bytes", "extra_fsyncs"] if "undo" in probes else []
        report.writerow(["batch_KiB", "round", "variant", "ms", "writes", "barriers"] + extra)
        for batch in (512 << 10, 2 << 20, 4 << 20):
            expected = b"A" * 8192 + b"".join(
                bytes([i]) + b"B" * (batch - 1) for i in range((32 << 20) // batch))
            times = {name: [] for name in probes}
            for trial in range(9):
                order = list(probes)
                start = trial % len(order)
                for name in order[start:] + order[:start]:
                    shutil.copyfile(seed, image)
                    output = invoke(probes[name], image, "measure", batch, fixture.journal_layout())
                    ns, writes, barriers, *stats = map(int, output.split())
                    if name in JOURNALED and (len(stats) != 3 or min(stats) <= 0):
                        raise RuntimeError("Missing undo measurements")
                    data = subprocess.run(["ntfscat", image, "/probe.bin"], capture_output=True,
                                          timeout=30, check=True)
                    if (data.stderr or data.stdout != expected or fixture.check(image)
                            or invoke(probes[name], image, "read", "/guard.bin") != b"G" * 4096):
                        raise RuntimeError(f"Invalid benchmark image: {name} {batch} {trial}")
                    report.writerow([batch >> 10, trial, name, ns / 1e6, writes, barriers]
                                    + (stats or [0] * len(extra)))
                    if trial:
                        times[name].append(ns / 1e6)
            old = median(times["baseline"])
            for name in list(probes)[1:]:
                new = median(times[name])
                print(f"{batch >> 10} KiB {name}: {old:.3f} -> {new:.3f} ms ({new / old - 1:+.1%})",
                      file=sys.stderr, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    variants = parser.add_mutually_exclusive_group()
    variants.add_argument("--matrix", action="store_true", help="include controls without the index fix")
    variants.add_argument("--undo", action="store_true", help="compare the private append journal")
    variants.add_argument("--metadata", action="store_true", help="compare metadata-only and full journals")
    parser.add_argument("modes", nargs="+", choices=("growth", "batches", "blocks", "batch-blocks",
                                                    "data-error", "reclaim", "capacity", "faults",
                                                    "persistent", "rollback", "restarts", "limits", "benchmark"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="bld-ntfs-prototype-") as tmp:
        if "restarts" in args.modes and not (args.undo or args.metadata):
            parser.error("restarts requires --undo or --metadata")
        if "limits" in args.modes and not args.metadata:
            parser.error("limits requires --metadata")
        if (args.undo or args.metadata) and set(args.modes) - {"reclaim", "rollback", "restarts", "limits", "benchmark"}:
            parser.error("unsupported journal test")
        sys.exit(compare(build(Path(tmp), args.matrix, args.undo, args.metadata), args.modes))
