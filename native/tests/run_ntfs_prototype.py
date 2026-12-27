"""Compare the unmodified library with an isolated, host-only experiment."""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

TESTS = Path(__file__).resolve().parent
EXPERIMENT = TESTS / "ntfs_prototype"


def build(directory):
    original = TESTS.parent / "third_party" / "libntfs-3g"
    copy = directory / "libntfs-3g"
    shutil.copytree(original, copy)
    subprocess.run(["patch", "--batch", "--forward", "--fuzz=0", "-p1",
                    "-i", EXPERIMENT / "defer-growth.patch"], cwd=copy, check=True)
    probes = {}
    for name, source in (("baseline", original), ("prototype", copy)):
        probes[name] = directory / name
        subprocess.run(["bash", TESTS / "compile_crash_probe.sh", probes[name], source],
                       check=True)
    return probes


def compare(probes, modes):
    failed = False
    for mode in modes:
        for name, binary in probes.items():
            print(f"=== {name} {mode} ===", flush=True)
            result = subprocess.run([sys.executable, "-B", TESTS / "crash_images.py",
                                     binary, "--ntfs-" + mode])
            failed |= result.returncode != 0
    return int(failed)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("modes", nargs="+", choices=("growth", "batches", "blocks", "batch-blocks", "data-error"))
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="bld-ntfs-prototype-") as tmp:
        sys.exit(compare(build(Path(tmp)), args.modes))
