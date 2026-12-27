"""Compare the shipped library with isolated host-only variants."""
import argparse
import csv
from pathlib import Path
import shutil
from statistics import median
import subprocess
import sys
import tempfile

from ntfs_fixture import NtfsFixture

TESTS = Path(__file__).resolve().parent
EXPERIMENT = TESTS / "ntfs_prototype"


def build(directory, matrix=False, retry=False):
    original = TESTS.parent / "third_party" / "libntfs-3g"
    growth = "defer-growth.patch"
    index = original.parent / "patches/libntfs-3g/0001-report-index-error.patch"
    variants = {"baseline": (), "prototype": (growth,)}
    if matrix:
        variants.update(upstream=(index,), upstream_growth=(index, growth))
    if retry:
        adapter = directory / "ntfs3g_device.c"
        original_adapter = TESTS.parent / "dislocker/src" / adapter.name
        adapter.write_bytes(original_adapter.read_bytes().replace(b"\r\n", b"\n"))
        subprocess.run(["patch", "--silent", "--batch", "--forward", "--fuzz=0", "-p1",
                        "-i", EXPERIMENT / "retry-index.patch"], cwd=directory, check=True)
        variants.update(index_retry=(), combined_retry=(growth,))
    probes = {}
    for name, patches in variants.items():
        source = original
        if patches:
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
        if name.endswith("_retry"):
            command.append(adapter)
        subprocess.run(command, check=True)
    return probes


def compare(probes, modes):
    failed = False
    for mode in modes:
        if mode == "benchmark":
            benchmark(probes)
            continue
        for name, binary in probes.items():
            print(f"=== {name} {mode} ===", flush=True)
            result = subprocess.run([sys.executable, "-B", TESTS / "crash_images.py",
                                     binary, "--ntfs-" + mode])
            failed |= result.returncode != 0
    return int(failed)


def invoke(binary, image, operation, arg):
    with image.open("rb" if operation == "read" else "r+b") as f:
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
        report.writerow(["batch_KiB", "round", "variant", "ms", "writes", "barriers"])
        for batch in (512 << 10, 2 << 20, 4 << 20):
            expected = b"A" * 8192 + b"".join(
                bytes([i]) + b"B" * (batch - 1) for i in range((32 << 20) // batch))
            times = {name: [] for name in probes}
            for trial in range(9):
                order = list(probes)
                start = trial % len(order)
                for name in order[start:] + order[:start]:
                    shutil.copyfile(seed, image)
                    ns, writes, barriers = map(int, invoke(probes[name], image, "measure", batch).split())
                    data = subprocess.run(["ntfscat", image, "/probe.bin"], capture_output=True,
                                          timeout=30, check=True)
                    if (data.stderr or data.stdout != expected or fixture.check(image)
                            or invoke(probes[name], image, "read", "/guard.bin") != b"G" * 4096):
                        raise RuntimeError(f"Invalid benchmark image: {name} {batch} {trial}")
                    report.writerow([batch >> 10, trial, name, ns / 1e6, writes, barriers])
                    if trial:
                        times[name].append(ns / 1e6)
            old = median(times["baseline"])
            for name in list(probes)[1:]:
                new = median(times[name])
                print(f"{batch >> 10} KiB {name}: {old:.3f} -> {new:.3f} ms ({new / old - 1:+.1%})",
                      file=sys.stderr, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--matrix", action="store_true", help="include index-only and combined builds")
    parser.add_argument("--retry", action="store_true", help="include isolated index retry adapter builds")
    parser.add_argument("modes", nargs="+", choices=("growth", "batches", "blocks", "batch-blocks",
                                                    "data-error", "reclaim", "capacity", "faults",
                                                    "persistent", "benchmark"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="bld-ntfs-prototype-") as tmp:
        sys.exit(compare(build(Path(tmp), args.matrix, args.retry), args.modes))
