"""Compare vendored filesystem sources with pinned local upstream archives."""
import argparse
import hashlib
import re
import subprocess
import tarfile
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
NTFS_VERSION = "2026.12.17"
NTFS_ARCHIVE = f"ntfs-3g_ntfsprogs-{NTFS_VERSION}.tgz"
SHA256 = {
    "ff16.zip": "99f7dc1f7e095356e4a9e3dbe29959090d8b948afe2bbc5441e52fdf4b85449e",
    "ff16p1.diff": "7996ddc3135f3d534a8153f7d75d587030e5c8551b003c3b7ee823ffb7fc64bf",
    "ff16p2.diff": "5cd39f1fc299f0f1dec9fa1ce544dc0bc048b2f6eb3b8161476ed20f9cf1e290",
    NTFS_ARCHIVE: "dc40c20fbfc559629155980c58e71e3565a127775129715e765e6ec940f5b774",
}
FAT_OPTIONS = {
    "FF_PRINT_LLI": 1, "FF_PRINT_FLOAT": 1, "FF_STRF_ENCODE": 3,
    "FF_CODE_PAGE": 0, "FF_USE_LFN": 3, "FF_LFN_UNICODE": 2,
    "FF_VOLUMES": 10, "FF_MAX_SS": 4096, "FF_LBA64": 1, "FF_FS_EXFAT": 1,
    "FF_NORTC_YEAR": 2022, "FF_FS_REENTRANT": 1, "FF_FS_TIMEOUT": 10000,
}


def lf(data):
    return data.replace(b"\r\n", b"\n")


def fatfs(directory):
    names = ("diskio.h", "ff.c", "ff.h", "ffconf.h", "ffunicode.c")
    with zipfile.ZipFile(directory / "ff16.zip") as archive:
        files = {name: lf(archive.read("source/" + name)) for name in names}
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp) / "ff.c"
        source.write_bytes(files["ff.c"])
        for patch in ("ff16p1.diff", "ff16p2.diff"):
            subprocess.run(["patch", "--batch", "--fuzz=0", "ff.c"], cwd=tmp,
                           input=lf((directory / patch).read_bytes()), check=True)
        for patch in sorted((ROOT / "patches/fatfs").glob("*.patch")):
            subprocess.run(["patch", "--batch", "--forward", "--fuzz=0", "ff.c"],
                           cwd=tmp, input=lf(patch.read_bytes()), check=True)
        files["ff.c"] = source.read_bytes()
    config = files["ffconf.h"].decode()
    for key, value in FAT_OPTIONS.items():
        config, count = re.subn(rf"^(#define {key}[ \t]+)\d+$", rf"\g<1>{value}",
                                config, flags=re.M)
        if count != 1:
            raise SystemExit(f"Unexpected upstream definition for {key}")
    files["ffconf.h"] = config.replace(" \n", "\n").encode()
    return files


def ntfs(directory):
    files = {}
    with tarfile.open(directory / NTFS_ARCHIVE) as archive:
        for item in archive:
            name = item.name.partition("/")[2]
            if item.isfile() and re.fullmatch(r"libntfs-3g/[^/]+\.c|include/ntfs-3g/[^/]+\.h", name):
                files[name.replace("libntfs-3g/", "src/")] = lf(archive.extractfile(item).read())
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for name, data in files.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        for patch in sorted((ROOT / "patches/libntfs-3g").glob("*.patch")):
            subprocess.run(["patch", "--batch", "--forward", "--fuzz=0", "-p1"],
                           cwd=root, input=lf(patch.read_bytes()), check=True)
        files = {p.relative_to(root).as_posix(): lf(p.read_bytes())
                 for p in root.rglob("*") if p.suffix in (".c", ".h")}
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Directory containing the four upstream files")
    directory = parser.parse_args().directory
    for name, digest in SHA256.items():
        path = directory / name
        if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit(f"Missing file or SHA-256 mismatch: {path}")

    errors = []
    for library, expected in (("fatfs", fatfs(directory)), ("libntfs-3g", ntfs(directory))):
        root = ROOT / library
        actual = {p.relative_to(root).as_posix(): lf(p.read_bytes())
                  for p in root.rglob("*") if p.suffix in (".c", ".h")}
        if library == "libntfs-3g":
            config = actual.pop("include/config.h", b"")
            if f'#define PACKAGE_VERSION "{NTFS_VERSION}"'.encode() not in config.splitlines():
                errors.append("libntfs-3g/include/config.h: PACKAGE_VERSION")
        for name in sorted(actual.keys() | expected.keys()):
            if actual.get(name) != expected.get(name):
                errors.append(f"{library}/{name}")
        print(f"{library}: checked {len(expected)} upstream files")
    if errors:
        raise SystemExit("Source mismatch:\n" + "\n".join(errors))
    print("Filesystem sources match pinned releases and project options.")


if __name__ == "__main__":
    main()
