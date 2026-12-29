"""Check host journal discovery against independent NTFS tools and raw directory keys."""
import hashlib
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import zlib

from ntfs_fixture import extent, extents, probe_keys, record, require
from run_ntfs_prototype import build, invoke

HEADER = struct.Struct("=QQQQII")
BATCH = 4 << 20
OLD = b"A" * 8192


def discover(image, cluster):
    info = subprocess.check_output(["ntfsinfo", "-F", "/probe.bin", image], text=True, timeout=30)
    inode = int(re.search(r"Dumping Inode (\d+)", info).group(1))
    mft, span = extent(image, 0, 0x80, cluster)
    require((inode + 1) * 1024 <= span, "MFT bounds")
    leaves = []
    with image.open("rb") as f:
        for base, length in extents(image, 5, 0xa0, cluster):
            require(length % 4096 == 0, "split leaf")
            for pos in range(base, base + length, 4096):
                f.seek(pos)
                if f.read(4) == b"INDX" and probe_keys(record(f, pos, 4096, b"INDX")):
                    leaves.append(pos)
    require(len(leaves) == 1, "unique directory leaf")
    return extent(image, 6, 0x80, cluster), (mft + inode * 1024, 1024), (leaves[0], 4096)


def snapshot(image, layout):
    with image.open("rb") as f:
        for offset, length in layout:
            f.seek(offset)
            yield f.read(length)


def misplaced(saved, layout, originals):
    """Verify every preimage, then move the index record with a valid new CRC."""
    require(struct.unpack_from("=Q", saved)[0] == len(saved), "log size")
    pos = 8
    for expected, old in zip(layout, originals):
        header = pos
        dev, ino, offset, size, _, magic = HEADER.unpack_from(saved, pos)
        pos += HEADER.size
        require((offset, size) == expected and saved[pos:pos+size] == old, "preimage")
        pos += size
    require(pos == len(saved), "extra records")
    fields = dev, ino, offset + size, size
    crc = zlib.crc32(old, zlib.crc32(HEADER.pack(*fields, 0, magic)))
    return saved[:header] + HEADER.pack(*fields, crc, magic) + old


def digest(image):
    with image.open("rb") as f:
        return hashlib.file_digest(f, "sha256").digest()


def trial(binary, directory, mib, cluster, padding):
    image, log = directory / "volume", directory / "journal"
    log.touch()
    with image.open("xb") as f:
        f.truncate(mib << 20)
    subprocess.run(["mkntfs", "-Q", "-F", "-s", "512", "-c", str(cluster), image],
                   check=True, stdout=subprocess.DEVNULL, timeout=30)
    for i in range(padding):
        subprocess.run(["ntfscp", image, log, f"/file{i:03}"], check=True, timeout=30)
    invoke(binary, image, "seed", "-")
    layout = discover(image, cluster)
    originals = list(snapshot(image, layout))

    def probe(op, phase, expected):
        with image.open("r+b") as f, log.open("r+b") as j:
            cmd = [binary, str(f.fileno()), "ntfs", op, phase]
            if op == "append":
                cmd.append(str(BATCH))
            rc = subprocess.run(cmd, stdout=subprocess.DEVNULL, pass_fds=(f.fileno(), j.fileno()), timeout=30,
                                env=dict(os.environ, BLD_TEST_JOURNAL_FD=str(j.fileno()))).returncode
            require(rc == expected, f"{op} {phase} returned {rc}, expected {expected}")

    def verify(content):
        require(not log.stat().st_size, "pending transaction")
        require(invoke(binary, image, "read", "/probe.bin") == content, "file content")
        require(invoke(binary, image, "read", "/guard.bin") == b"G" * 4096, "guard")
        subprocess.run(["ntfsfix", "-n", image], check=True, stdout=subprocess.DEVNULL, timeout=30)

    probe("append", "before-commit", 77)
    saved = log.read_bytes()
    bad = misplaced(saved, layout, originals)
    log.write_bytes(bad)
    before = digest(image)
    probe("remount", "-", 79)
    require(digest(image) == before and log.read_bytes() == bad, "misplaced log modified files")
    log.write_bytes(saved)
    # Force lookup to depend on the saved record rather than the current MFT.
    with image.open("r+b") as f:
        f.seek(layout[1][0])
        f.write(bytes(layout[1][1]))
    for _ in range(2):
        probe("remount", "during-undo", 77)
        require(log.read_bytes() == saved, "recovery discarded the log")
    probe("remount", "-", 0)
    verify(OLD)
    require(next(snapshot(image, layout)) == originals[0], "allocation leak")
    probe("append", "first", 77)
    data = b"".join(i.to_bytes(2, "little") + b"B" * 510 for i in range(BATCH // 512))
    verify(OLD + data)
    bitmap = next(snapshot(image, layout))
    delta = sum(x.bit_count() for x in bitmap) - sum(x.bit_count() for x in originals[0])
    require(delta * cluster == BATCH, "allocation after commit")
    print(binary.name, mib, cluster, padding, layout, "passed")


def run(binary):
    for case in [(64, 2048, 1), (128, 4096, 0), (256, 4096, 36), (512, 8192, 2)]:
        with tempfile.TemporaryDirectory(prefix="bld-layout-") as tmp:
            trial(binary, Path(tmp), *case)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="bld-probes-") as tmp:
        for probe in build(Path(tmp), groups=True).values():
            run(probe)
