# Rust FVE parser experiment

This standalone crate accepts synthetic images. It is outside the Android build.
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
