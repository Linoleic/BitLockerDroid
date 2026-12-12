#!/usr/bin/env python3
"""Compatibility entry point for the old performance evaluation command."""
import sys

if __package__:
    from .bld_bench import main as bench_main
else:
    from bld_bench import main as bench_main


def main(argv=None):
    print("Use bld_bench.py run. Storage tests now default to read-only; add --write for writes.",
          file=sys.stderr)
    return bench_main(["run", *(sys.argv[1:] if argv is None else argv)])


if __name__ == "__main__":
    sys.exit(main())
