#!/usr/bin/env python3
"""Run the same synthetic BitLocker volume headers against any probe.

Usage: python3 volume_header_cases.py <probe-executable>

The probe takes one image path and prints a JSON result. The images contain
only the bytes needed for header parsing and metadata region discovery.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import struct
import subprocess
import tempfile


@dataclass(frozen=True)
class Case:
    name: str
    image: bytes
    expected: dict[str, object]


def make_header(signature: bytes, sector_size: int) -> bytearray:
    header = bytearray(512)
    header[0x03:0x0B] = signature
    struct.pack_into("<H", header, 0x0B, sector_size)
    header[0x0D] = 8  # Sectors per cluster.
    return header


def accepted(
    name: str, image: bytes, sector_size: int, regions: tuple[int, int, int]
) -> Case:
    return Case(
        name,
        image,
        {"result": "ok", "sector_size": sector_size, "regions": list(regions)},
    )


def classic_header(
    regions: tuple[int, int, int], sector_size: int = 512, signature: bytes = b"-FVE-FS-"
) -> bytes:
    header = make_header(signature, sector_size)
    struct.pack_into("<QQQ", header, 0xB0, *regions)
    return bytes(header)


def vista_image(first_region_field: int = 0) -> bytes:
    header = make_header(b"-FVE-FS-", 512)
    struct.pack_into("<Q", header, 0x38, 1)  # The metadata starts at cluster 1.
    struct.pack_into("<Q", header, 0xB0, first_region_field)
    metadata = bytearray(0x70)
    struct.pack_into("<QQ", metadata, 0x28, 0x5000, 0x9000)
    return bytes(header).ljust(0x1000, b"\0") + bytes(metadata)


def cases() -> list[Case]:
    regions = (0x1000, 0x2000, 0x3000)
    valid = classic_header(regions)
    wide_regions = (0x100001000, 0x200002000, 0x300003000)
    to_go_regions = (0x4000, 0x8000, 0xC000)
    to_go = make_header(b"MSWIN4.1", 512)
    struct.pack_into("<QQQ", to_go, 0x1B8, *to_go_regions)
    vista = vista_image()

    return [
        accepted("classic_512", valid, 512, regions),
        accepted("zero_sector_size", classic_header(regions, 0), 512, regions),
        *(
            accepted(f"classic_{size}", classic_header(regions, size), size, regions)
            for size in (1024, 2048, 4096)
        ),
        accepted("wide_offsets", classic_header(wide_regions), 512, wide_regions),
        accepted("bitlocker_to_go", bytes(to_go), 512, to_go_regions),
        accepted("vista", vista, 512, (0x1000, 0x5000, 0x9000)),
        accepted("vista_all_ones", vista_image(0xFFFFFFFFFFFFFFFF), 512, (0x1000, 0x5000, 0x9000)),
        Case("short_header", valid[:-1], {"result": "header_read"}),
        Case(
            "wrong_signature",
            classic_header(regions, signature=b"NTFS    "),
            {"result": "header_check"},
        ),
        Case("invalid_sector_size", classic_header(regions, 768), {"result": "header_check"}),
        Case("vista_without_offset", classic_header((0, 0, 0)), {"result": "metadata_offset"}),
        Case("vista_short_metadata", vista[:-1], {"result": "metadata_offset"}),
    ]


def run_case(probe: Path, directory: Path, case: Case) -> bool:
    image_path = directory / f"{case.name}.img"
    image_path.write_bytes(case.image)
    try:
        result = subprocess.run(
            [str(probe), str(image_path)],
            check=True,
            timeout=10,
            capture_output=True,
            text=True,
        )
        actual = json.loads(result.stdout)
    except subprocess.CalledProcessError as error:
        print(f"FAIL {case.name}: probe exited {error.returncode}: {error.stderr.strip()}")
        return False
    except (OSError, subprocess.TimeoutExpired, ValueError) as error:
        print(f"FAIL {case.name}: {error}")
        return False

    if actual != case.expected:
        print(f"FAIL {case.name}: expected {case.expected!r}, got {actual!r}")
        return False
    print(f"PASS {case.name}")
    return True


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probe", type=Path, help="executable that accepts an image path")
    probe = parser.parse_args().probe.resolve()
    inputs = cases()
    with tempfile.TemporaryDirectory(prefix="bitlocker-volume-headers-") as directory:
        passed = sum(run_case(probe, Path(directory), case) for case in inputs)
    print(f"{passed}/{len(inputs)} volume header cases passed")
    return 0 if passed == len(inputs) else 1


if __name__ == "__main__":
    raise SystemExit(main())
