# Rust FVE parser experiment

The standalone probes accept synthetic images. Android can opt into the same
parser through the versioned ABI in ../fve_abi.h.
The library borrows a byte slice without allocation, OS calls or unsafe code.
It decodes volume headers, locates metadata copies, verifies CRC-32 and checks
record and dataset fields. Only read, signature, length and CRC failures advance
to another copy. Once a copy passes CRC, semantic errors stop parsing.

The two host binaries use the existing C probe JSON contracts. Inputs are
limited to 4 MiB. The metadata fixture generator stores the copy index in
next_counter. That field does not identify the copy on real volumes.

Run from this directory with Python 3.10+ and stable Rust. Append .exe to the
probe paths on Windows.

    cargo test --offline --locked
    cargo build --release --offline --locked
    python ../../tests/volume_header_cases.py target/release/volume_header_probe
    python ../../tests/metadata_cases.py target/release/metadata_probe

The same suites exercise C in native/tests/run_host_tests.sh. Matching these
fixtures does not establish performance or compatibility with real media.
The experiment does not parse key protectors, unlock volumes or perform writes.

## C/Rust comparison

Run from the repository root. The default Android build and Linux host tests
require no Rust installation. For strict comparison on Linux with rustc installed:

    BLD_FVE_SHADOW=1 bash native/tests/run_host_tests.sh

An absolute path in BLD_FVE_ARCHIVE selects a prebuilt host static library
instead. The ABI checks cover borrowed, unaligned input and unchanged output on
errors. A mismatch stops the strict test executable.

For an Android comparison build with rustc on PATH:

    rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
    ./gradlew :app:assembleRelease -PbldFveShadow=true
    adb -s SERIAL logcat -s FveShadow:I

The C parser still controls I/O, copy selection, writes and error handling.
Rust checks the same in-memory header, declared size, CRC and record fields.
Vista's remaining offsets come from the C read of the first metadata block.
Android logs only the stage and match/mismatch. Size is checked on initial
read and again during validation. A comparison failure does not change the C
result. This build runs in-process, so a Rust panic would abort the process.
The unsafe adapter is isolated in ../fve_abi.rs. The parser itself is compiled
with unsafe code forbidden. Omit the Gradle property to return to C only.
