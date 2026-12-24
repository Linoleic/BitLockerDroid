"""Check the actual parser linked into every supported Android ABI."""
import argparse
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("apk")
parser.add_argument("expected", choices=("on", "off"))
args = parser.parse_args()
with zipfile.ZipFile(args.apk) as apk:
    for abi in ("arm64-v8a", "armeabi-v7a", "x86_64"):
        for library in ("libdislocker.so", "libbitlocker_fuse.so"):
            path = f"lib/{abi}/{library}"
            enabled = b"FveShadow" in apk.read(path)
            if enabled != (args.expected == "on"):
                raise SystemExit(f"{path}: expected Rust comparison {args.expected}, got enabled={enabled}")
            print(f"{path}: Rust comparison {args.expected}")
