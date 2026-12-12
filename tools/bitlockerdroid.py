#!/usr/bin/env python3
"""Compatibility entry point for scripts using the former bitlockerdroid name."""

if __package__:
    from .bld.client import ADB_TIMEOUT, PACKAGE, PROVIDER_URI, AdbClient, CliError, decode_bundle
    from .bld_cli import CONFIG_VALUES, dispatch, export_log, main, make_parser
else:
    from bld.client import ADB_TIMEOUT, PACKAGE, PROVIDER_URI, AdbClient, CliError, decode_bundle
    from bld_cli import CONFIG_VALUES, dispatch, export_log, main, make_parser


if __name__ == "__main__":
    raise SystemExit(main())
