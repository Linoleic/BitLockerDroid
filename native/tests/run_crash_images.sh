#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
tmp=$(mktemp -d)
trap 'rm -f -- "$tmp/probe"; rmdir -- "$tmp"' EXIT
bash tests/compile_crash_probe.sh "$tmp/probe" third_party/libntfs-3g
python3 -B tests/crash_images.py "$tmp/probe" "$@"
