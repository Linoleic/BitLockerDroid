#!/usr/bin/env python3
"""Exercise the native BitLocker metadata parser with synthetic images.

Usage: python metadata_cases.py PROBE

PROBE accepts one image path and emits one JSON object. All images are built
from byte strings here; no real volume or device is read or modified.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import struct
import subprocess
import tempfile
import zlib


REGIONS = (0x1000, 0x6000, 0xB000)
VOLUME_SIZE = 1 << 30
ALGORITHMS = {
    "AES_128_DIFFUSER": 0x8000,
    "AES_256_DIFFUSER": 0x8001,
    "AES_128_NO_DIFFUSER": 0x8002,
    "AES_256_NO_DIFFUSER": 0x8003,
    "AES_XTS_128": 0x8004,
    "AES_XTS_256": 0x8005,
}


@dataclass(frozen=True)
class Case:
    name: str
    image: bytes
    expected: dict[str, object]


def _metadata(
    block_size: int = 4096,
    *,
    version: int = 2,
    state: int = 4,
    algorithm: int = ALGORITHMS["AES_XTS_128"],
    dataset: tuple[int, int, int] = (0x40, 0x30, 0x40),
    signature: bytes = b"-FVE-FS-",
) -> bytes:
    if block_size < 0x80 or block_size % 16:
        raise ValueError("metadata block size must be at least 128 and a multiple of 16")
    info = bytearray(block_size)
    info[:8] = signature
    struct.pack_into("<HHHH", info, 8, block_size // 16 if version == 2 else block_size, version, state, 4)
    struct.pack_into("<Q", info, 0x10, VOLUME_SIZE)
    # The dataset header is embedded at 0x40 and occupies 0x30 bytes.
    ds_size, ds_header, ds_copy = dataset
    struct.pack_into("<IIII", info, 0x40, ds_size, 0, ds_header, ds_copy)
    struct.pack_into("<QQQ", info, 0x20, *REGIONS)
    struct.pack_into("<H", info, 0x64, algorithm)
    return bytes(info)


def _image(
    *,
    header_signature: bytes = b"-FVE-FS-",
    sector_size: int = 512,
    regions: tuple[int, int, int] = REGIONS,
    metadata_lcn: int = 0,
    spc: int = 8,
    metadata: bytes | None = None,
    valid_copy: int = 1,
    truncate_at: int | None = None,
    vista: bool = False,
) -> bytes:
    header = bytearray(512)
    header[3:11] = header_signature
    struct.pack_into("<H", header, 0x0B, sector_size)
    header[0x0D] = spc
    if header_signature == b"MSWIN4.1":
        struct.pack_into("<QQQ", header, 0x1B8, *regions)
    else:
        struct.pack_into("<Q", header, 0x38, metadata_lcn)
        if not vista:
            struct.pack_into("<QQQ", header, 0xB0, *regions)

    block = metadata if metadata is not None else _metadata()
    image = bytearray(max(512, max(regions) + len(block) + 8))
    image[:512] = header
    for index, region in enumerate(regions, start=1):
        if not region:
            continue
        # Distinguish the selected copy even if its header otherwise matches.
        block = bytearray(block)
        struct.pack_into("<I", block, 0x60, index)
        image[region:region + len(block)] = block
        crc = zlib.crc32(block) & 0xFFFFFFFF
        if valid_copy == 0 or index < valid_copy:
            crc ^= 0xFFFFFFFF
        struct.pack_into("<HHI", image, region + len(block), 8, 1, crc)
    if truncate_at is not None:
        return bytes(image[:truncate_at])
    return bytes(image)


def benchmark_image(block_size: int, valid_copy: int) -> bytes:
    """Build a standard v2 XTS128 image for in-memory parser timing.

    ``valid_copy`` is 1, 2, or 3 for the first CRC-valid copy; 0 makes all
    three CRCs invalid. The synthetic image itself is only large enough to
    contain its three metadata records, while the reported volume is 1 GiB.
    """
    if block_size not in (4096, 16384):
        raise ValueError("block_size must be 4096 or 16384")
    if valid_copy not in (0, 1, 2, 3):
        raise ValueError("valid_copy must be 0, 1, 2, or 3")
    return _image(metadata=_metadata(block_size), valid_copy=valid_copy)


def _success(
    *,
    sector_size: int = 512,
    algorithm: int = ALGORITHMS["AES_XTS_128"],
    volume_size: int = VOLUME_SIZE,
    metadata_size: int = 4096,
    version: int = 2,
    copy: int = 1,
) -> dict[str, object]:
    return {
        "result": "DIS_RET_SUCCESS",
        "sector_size": sector_size,
        "algorithm": algorithm,
        "volume_size": volume_size,
        "metadata_size": metadata_size,
        "version": version,
        "copy": copy,
    }


def cases() -> list[Case]:
    check = "DIS_RET_ERROR_VOLUME_HEADER_CHECK"
    read = "DIS_RET_ERROR_VOLUME_HEADER_READ"
    offset = "DIS_RET_ERROR_METADATA_OFFSET"
    meta_check = "DIS_RET_ERROR_METADATA_CHECK"
    state_error = "DIS_RET_ERROR_VOLUME_STATE_NOT_SAFE"
    version_error = "DIS_RET_ERROR_METADATA_VERSION_UNSUPPORTED"
    dataset_error = "DIS_RET_ERROR_DATASET_CHECK"
    algorithm_error = "DIS_RET_ERROR_CRYPTO_ALGORITHM_UNSUPPORTED"
    out: list[Case] = []

    def add(name: str, image: bytes, expected: dict[str, object] | str) -> None:
        out.append(Case(name, image, {"result": expected} if isinstance(expected, str) else expected))

    add("standard_vista_metadata_v1", _image(metadata=_metadata(4096, version=1)), _success(version=1))
    add("standard_v2", _image(), _success())
    add("to_go", _image(header_signature=b"MSWIN4.1"), _success())
    for sector in (1024, 2048, 4096):
        add(f"sector_{sector}", _image(sector_size=sector), _success(sector_size=sector))
    add("zero_sector_fallback", _image(sector_size=0), _success(sector_size=512))
    for name, algorithm in ALGORITHMS.items():
        add(f"algorithm_{name.lower()}", _image(metadata=_metadata(algorithm=algorithm)), _success(algorithm=algorithm))
    for copy in (1, 2, 3):
        add(f"crc_fallback_copy_{copy}", _image(valid_copy=copy), _success(copy=copy))
    add("all_crc_invalid", _image(valid_copy=0), meta_check)
    add("truncated_metadata_copy", _image(truncate_at=REGIONS[0] + 80), meta_check)
    add("short_volume_header", _image(truncate_at=511), read)
    add("invalid_volume_signature", _image(header_signature=b"NTFS    "), check)
    add("invalid_sector_size", _image(sector_size=768), check)
    add("zero_metadata_regions", _image(regions=(0, 0, 0)), offset)
    add("vista_header", _image(vista=True, metadata_lcn=1, metadata=_metadata(version=1)), _success(version=1))
    add("vista_third_copy", _image(vista=True, metadata_lcn=1, metadata=_metadata(version=1),
                                   valid_copy=3), _success(version=1, copy=3))
    add("vista_metadata_unreadable", _image(regions=(0, 0, 0), metadata_lcn=1, truncate_at=512), offset)
    for state in (0, 1, 2, 3, 5):
        add(f"unsafe_state_{state}", _image(metadata=_metadata(state=state)), state_error)
    add("unsupported_version", _image(metadata=_metadata(version=3)), version_error)
    for name, fields in (("copy_under_header", (32, 48, 32)), ("size_over_copy", (65, 48, 64)),
                         ("short_datum", (55, 48, 55))):
        add(name, _image(metadata=_metadata(dataset=fields)), dataset_error)
    add("min_dataset", _image(metadata=_metadata(dataset=(56, 48, 56))), _success())
    for boundary in (112, 4095, 4096, 4103):
        add(f"short_record_{boundary}", _image(truncate_at=REGIONS[0] + boundary), meta_check)
    for declared in (0, 7, 65535):
        block = bytearray(_metadata())
        struct.pack_into("<H", block, 8, declared)
        add(f"invalid_size_{declared}", _image(metadata=block), meta_check)
    for copy in (1, 2, 3, 0):
        add(f"large_copy_{copy}", benchmark_image(16384, copy),
            _success(copy=copy, metadata_size=16384) if copy else meta_check)
    for name, address in (("outside_image", 1 << 30), ("sentinel", 2**64 - 1)):
        image = bytearray(_image())
        struct.pack_into("<Q", image, 0xB0 + 8, address)
        # First copy fails CRC, second is unreadable, third must succeed.
        image[REGIONS[0] + 512] ^= 1
        add(name, bytes(image), _success(copy=3))
    add("unsupported_algorithm", _image(metadata=_metadata(algorithm=0x1234)), algorithm_error)
    return out


def strict_cases() -> list[Case]:
    """Independent rejection targets, beyond the v1.4.0 parser's checks."""
    return [
        Case("invalid_info_signature", _image(metadata=_metadata(signature=b"INVALID!")),
             {"result": "DIS_RET_ERROR_METADATA_CHECK"}),
        Case("zero_version", _image(metadata=_metadata(version=0)),
             {"result": "DIS_RET_ERROR_METADATA_VERSION_UNSUPPORTED"}),
        Case("dataset_smaller_than_header", _image(metadata=_metadata(dataset=(32, 48, 64))),
             {"result": "DIS_RET_ERROR_DATASET_CHECK"}),
        Case("dataset_past_record", _image(metadata=_metadata(dataset=(4096, 48, 4096))),
             {"result": "DIS_RET_ERROR_DATASET_CHECK"}),
    ]


def run_case(probe: Path, directory: Path, case: Case, known_gap: bool = False) -> str:
    image_path = directory / f"{case.name}.img"
    image_path.write_bytes(case.image)
    try:
        result = subprocess.run(
            [str(probe), str(image_path)],
            check=True,
            timeout=15,
            capture_output=True,
            text=True,
        )
        actual = json.loads(result.stdout)
    except subprocess.CalledProcessError as error:
        print(f"FAIL {case.name}: probe exited {error.returncode}: {error.stderr.strip()}")
        return "fail"
    except (OSError, subprocess.TimeoutExpired, ValueError) as error:
        print(f"FAIL {case.name}: {error}")
        return "fail"
    if known_gap and isinstance(actual, dict) and actual.get("result") == "DIS_RET_SUCCESS":
        print(f"XFAIL {case.name}: parser accepted an inconsistent record")
        return "xfail"
    if actual != case.expected:
        print(f"FAIL {case.name}: expected {case.expected!r}, got {actual!r}")
        return "fail"
    print(f"PASS {case.name}")
    return "pass"


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probe", type=Path, help="native probe executable accepting an image path")
    parser.add_argument("--strict", action="store_true",
                        help="also require rejection of internally inconsistent CRC-valid records")
    args = parser.parse_args()
    probe = args.probe.resolve()
    inputs = cases()
    gaps = strict_cases()
    with tempfile.TemporaryDirectory(prefix="bitlocker-metadata-") as directory:
        results = [run_case(probe, Path(directory), case) for case in inputs]
        results.extend(run_case(probe, Path(directory), case, known_gap=not args.strict)
                       for case in gaps)
    print(f"Metadata: {results.count('pass')} passed, {results.count('xfail')} known gaps, "
          f"{results.count('fail')} failed")
    return int("fail" in results)


if __name__ == "__main__":
    raise SystemExit(main())
