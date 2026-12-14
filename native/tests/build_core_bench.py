#!/usr/bin/env python3
"""Build the crypto or metadata benchmark as an arm64 Android executable with NDK r26d.

The NDK is selected from --ndk, ANDROID_NDK_HOME/ANDROID_NDK_ROOT, or
ANDROID_HOME/ANDROID_SDK_ROOT/ndk/26.3.11579264, in that order. The output
path is the required positional argument.
"""

from __future__ import annotations

import argparse
import os
import platform
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Optional


NDK_REVISION = "26.3.11579264"
ANDROID_API = 33  # Project minSdk; executable can run on all supported devices.


def host_tag() -> str:
    system = platform.system()
    if system == "Windows":
        return "windows-x86_64"
    if system == "Linux":
        return "linux-x86_64"
    if system == "Darwin":
        return "darwin-x86_64"
    raise RuntimeError(f"unsupported NDK host OS: {system}")


def find_ndk(explicit: Optional[str], repo_root: Path) -> Path:
    candidates: list[Path] = []
    if explicit:
        return Path(explicit).expanduser().resolve()
    for name in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK"):
        value = os.environ.get(name)
        if value:
            candidates.append(Path(value).expanduser())
    for name in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(name)
        if value:
            candidates.append(Path(value).expanduser() / "ndk" / NDK_REVISION)

    # Android Studio/Gradle local SDK selection, when the user has not exported
    # an SDK environment variable. Parse the simple Java properties file rather
    # than assuming the SDK's default installation path.
    local_properties = repo_root / "local.properties"
    if local_properties.is_file():
        for line in local_properties.read_text(encoding="utf-8").splitlines():
            key, sep, value = line.partition("=")
            if sep and key.strip() == "sdk.dir":
                sdk = value.strip().replace("\\:", ":").replace("\\\\", "\\")
                candidates.append(Path(sdk) / "ndk" / NDK_REVISION)

    for candidate in candidates:
        resolved = candidate.resolve()
        if (resolved / "source.properties").is_file():
            return resolved
    looked = ", ".join(str(p) for p in candidates) or "no NDK paths found"
    raise FileNotFoundError(
        f"Android NDK {NDK_REVISION} not found (checked {looked}); pass --ndk "
        "or set ANDROID_NDK_HOME"
    )


def check_revision(ndk: Path) -> None:
    props = ndk / "source.properties"
    revision = None
    for line in props.read_text(encoding="utf-8").splitlines():
        key, sep, value = line.partition("=")
        if sep and key.strip() == "Pkg.Revision":
            revision = value.strip()
            break
    if revision != NDK_REVISION:
        raise RuntimeError(
            f"expected Android NDK {NDK_REVISION} at {ndk}, found {revision or 'unknown'}"
        )


def run(command: list[str]) -> None:
    print("+", subprocess.list2cmdline(command) if os.name == "nt" else " ".join(command), flush=True)
    subprocess.run(command, check=True)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path, help="destination path for the Android arm64 executable")
    parser.add_argument("--ndk", help="NDK root (defaults to ANDROID_NDK_HOME/SDK discovery)")
    parser.add_argument("--metadata", action="store_true", help="build the metadata parser workload")
    parser.add_argument("--parser", choices=("c", "rust"), help="metadata implementation (default c)")
    args = parser.parse_args()
    if args.parser and not args.metadata:
        parser.error("--parser requires --metadata")

    tests_dir = Path(__file__).resolve().parent
    native_dir = tests_dir.parent
    repo_root = native_dir.parent
    source = tests_dir / ("metadata_probe.c" if args.metadata else "core_bench.c")
    if not source.is_file():
        parser.error(f"benchmark source does not exist: {source}")

    ndk = find_ndk(args.ndk, repo_root)
    check_revision(ndk)
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt" / host_tag()
    compiler = prebuilt / "bin" / ("clang.exe" if os.name == "nt" else "clang")
    if not compiler.is_file():
        raise FileNotFoundError(f"NDK clang not found: {compiler}")

    dislocker = native_dir / "dislocker"
    mbedtls = native_dir / "third_party" / "mbedtls"
    include_flags = [
        f"-I{dislocker / 'include'}",
        f"-I{mbedtls / 'include'}",
    ]

    # Keep the release hardening/optimization flags from native/CMakeLists.txt.
    # ARM crypto instructions are enabled only on the two implementation files,
    # as in native/dislocker/CMakeLists.txt, so baseline code remains safe on
    # arm64 devices without the optional crypto extension.
    base_flags = [
        f"--target=aarch64-linux-android{ANDROID_API}",
        f"--sysroot={prebuilt / 'sysroot'}",
        "-std=gnu99",
        "-O3",
        "-DNDEBUG",
        "-D_FILE_OFFSET_BITS=64",
        "-D_FORTIFY_SOURCE=2",
        "-fstack-protector-strong",
        "-fPIC",
        "-ffunction-sections",
        "-fdata-sections",
        "-DHAVE_ARMV8_CE=1",
        *include_flags,
    ]
    sources = [
        (source, False),
        (dislocker / "src" / "dislocker.c", False),
        (dislocker / "src" / "access" / "access.c", False),
        (dislocker / "src" / "encryption" / "aes_xts.c", False),
        (dislocker / "src" / "encryption" / "aes_xts_armv8ce.c", True),
        (dislocker / "src" / "encryption" / "sha256_armv8ce.c", True),
        (dislocker / "src" / "crypto" / "crypto_mbedtls.c", False),
        (mbedtls / "library" / "aes.c", False),
        (mbedtls / "library" / "sha256.c", False),
        (mbedtls / "library" / "platform.c", False),
        (mbedtls / "library" / "platform_util.c", False),
        (mbedtls / "library" / "error.c", False),
    ]
    if args.metadata:
        sources = [(source, False), (dislocker / "src/dislocker.c", False),
                   (dislocker / "src/metadata/metadata.c", False),
                   (dislocker / "src/metadata/parser.c", False),
                   (dislocker / "src/crypto/crypto_mbedtls.c", False)]
        base_flags.remove("-DHAVE_ARMV8_CE=1")
        if args.parser == "rust":
            sources = [(source, False)]
            base_flags.append("-DRUST_METADATA")
    missing = [str(path) for path, _ in sources if not path.is_file()]
    if missing:
        raise FileNotFoundError("required project source file(s) missing: " + ", ".join(missing))

    output = args.output.expanduser().resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="core-bench-build-") as temp_name:
        temp = Path(temp_name)
        if args.metadata:
            import metadata_bench
            metadata_bench.write_images(temp / "metadata_images.h")
            base_flags.extend(["-DMETADATA_BENCH", f"-I{temp}"])
        objects: list[Path] = []
        for index, (src, arm_crypto) in enumerate(sources):
            obj = temp / f"{index:02d}-{src.stem}.o"
            command = [str(compiler), *base_flags]
            if arm_crypto:
                command.append("-march=armv8-a+crypto")
            command += ["-c", str(src), "-o", str(obj)]
            run(command)
            objects.append(obj)

        if args.parser == "rust":
            # Keep the benchmark ABI shim outside the safe parser crate.
            flags = ["rustc", "--edition=2021", "--target=aarch64-linux-android",
                     "-Copt-level=3", "-Cpanic=abort", "-Ccodegen-units=1"]
            library = temp / "libfve_probe.rlib"
            adapter = temp / "libfve_bench.a"
            run([*flags, "--crate-type=rlib", "--crate-name=fve_probe", "-Funsafe-code",
                 str(native_dir / "rust/fve-probe/src/lib.rs"), "-o", str(library)])
            run([*flags, "--crate-type=staticlib", "--extern", f"fve_probe={library}",
                 str(tests_dir / "metadata_adapter.rs"), "-o", str(adapter)])
            objects.append(adapter)

        run(
            [
                str(compiler),
                f"--target=aarch64-linux-android{ANDROID_API}",
                f"--sysroot={prebuilt / 'sysroot'}",
                "-fPIE",
                "-pie",
                "-Wl,--gc-sections",
                "-Wl,-z,relro",
                "-Wl,-z,now",
                "-Wl,-z,max-page-size=16384",
                *map(str, objects),
                "-llog",
                "-o",
                str(output),
            ]
        )

    print(f"BUILD OK: {output}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (FileNotFoundError, RuntimeError, subprocess.CalledProcessError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
