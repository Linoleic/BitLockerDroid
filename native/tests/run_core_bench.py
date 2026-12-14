#!/usr/bin/env python3
"""Run the in-memory arm64 benchmark on one Android device, without root."""
import argparse
import csv
import hashlib
import io
import json
import re
import statistics
import subprocess
import uuid
from datetime import datetime, timezone
from pathlib import Path


def validate(text, backend):
    rows = list(csv.DictReader(io.StringIO(text)))
    cases = {(f"{cipher}_{op}", size) for cipher in ("cbc", "xts")
             for op in ("encrypt", "decrypt") for size in (512, 4096)}
    cases.add(("stretch", 0))
    pending = {(op, size, i) for op, size in cases for i in range(13)}
    for row in rows:
        op, size, i = row["operation"], int(row["sector"]), int(row["round"])
        if ((op, size, i) not in pending or row["backend"] != backend
                or int(row["warmup"]) != int(i < 3) or int(row["elapsed_ns"]) <= 0
                or int(row["bytes"]) != (0 if op == "stretch" else 16 * 1024**2)):
            raise ValueError(f"Invalid benchmark measurement: {row}")
        pending.remove((op, size, i))
    if pending:
        raise ValueError(f"Missing {len(pending)} measurements")
    return rows


def summarize(runs):
    timings = {}
    for backend, rows in runs:
        for row in rows:
            if row["warmup"] == "0":
                case = (row["operation"], int(row["sector"]))
                timings.setdefault(case, {}).setdefault(backend, []).append(int(row["elapsed_ns"]))
    result = []
    for (op, sector), modes in sorted(timings.items()):
        item = {"operation": op, "sector": sector, "unit": "ms" if not sector else "MiB/s"}
        for backend, times in modes.items():
            if sector:
                item[backend] = 16 * len(times) * 1e9 / sum(times)
            else:
                item[backend] = statistics.median(times) / 1e6
                item[backend + "_mean"] = statistics.mean(times) / 1e6
        result.append(item)
    return result


def report(meta):
    lines = [
        "# Native core benchmark v1",
        "",
        f"{meta['soc']} · Android {meta['android']} · CPU {meta['cpu']}",
        f"Binary SHA-256: `{meta['sha256']}`",
        "",
        "Three batches, three warmups and ten measured rounds per case and batch.",
        "Sector rates use total bytes / elapsed time. Stretch uses median duration.",
        "Each column shows the median across batches. Range is (max − min) / median.",
        "",
        "| Case | Sector (B) | Unit | Hardware | Software | Speedup | Range HW / SW |",
        "| --- | ---: | --- | ---: | ---: | ---: | ---: |",
    ]
    for cases in zip(*meta["batches"]):
        first = cases[0]
        medians, ranges = [], []
        for backend in ("hardware", "software"):
            values = [c[backend] for c in cases]
            mid = statistics.median(values)
            medians.append(mid)
            ranges.append((max(values) - min(values)) / mid)
        hw, sw = medians
        ratio = hw / sw if first["sector"] else sw / hw
        lines.append(f"| {first['operation']} | {first['sector'] or '—'} | {first['unit']} | "
                     f"{hw:.2f} | {sw:.2f} | {ratio:.2f}× | {ranges[0]:.1%} / {ranges[1]:.1%} |")
    lines.extend(["", "## Conditions", "",
                  "| Batch | Backend | Battery °C before / after | Thermal status before / after |",
                  "| --- | --- | --- | --- |"])
    for run in meta["runs"]:
        temps, states = [], []
        for phase in ("before", "after"):
            value = run[phase]["battery_tenths_c"]
            temps.append("?" if value is None else f"{value / 10:.1f}")
            states.append(str(run[phase]["thermal_status"]))
        lines.append(f"| {run['batch']} | {run['backend']} | {' / '.join(temps)} | {' / '.join(states)} |")
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("binary", type=Path)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--cpu", required=True, type=int, choices=range(64), metavar="N")
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--metadata", action="store_true", help="use the metadata benchmark binary")
    parser.add_argument("--compare-rust", type=Path, metavar="RUST_BINARY",
                        help="pair the C metadata binary with the Rust implementation")
    args = parser.parse_args()
    if args.compare_rust and not args.metadata:
        parser.error("--compare-rust requires --metadata")
    if args.metadata:
        import metadata_bench
    directory = args.output_dir / datetime.now(timezone.utc).strftime("core_%Y%m%d_%H%M%S_%fZ")
    directory.mkdir(parents=True)
    print(directory, flush=True)

    def adb(*command):
        return subprocess.check_output(["adb", "-s", args.serial, *command],
                                       timeout=300, encoding="utf-8").strip()

    def snapshot():
        battery = adb("shell", "dumpsys battery")
        thermal = adb("shell", "dumpsys thermalservice | grep 'Thermal Status:' || true")
        def number(text, pattern):
            match = re.search(pattern, text)
            return int(match[1]) if match else None
        return dict(utc=datetime.now(timezone.utc).isoformat(),
                    battery_percent=number(battery, r"\blevel: (\d+)"),
                    battery_tenths_c=number(battery, r"temperature: (-?\d+)"),
                    thermal_status=number(thermal, r"Thermal Status: (\d+)"))

    mask = format(1 << args.cpu, "x")
    remote = "/data/local/tmp/bld_core_" + uuid.uuid4().hex
    meta = dict(sha256=hashlib.sha256(args.binary.read_bytes()).hexdigest(), cpu=args.cpu,
                soc=adb("shell", "getprop ro.soc.model"), android=adb("shell", "getprop ro.build.version.release"),
                kernel=adb("shell", "uname -r"), runs=[], state="running")
    if args.metadata:
        meta["workload"] = "metadata-v1"
    binaries = {"c": (args.binary, remote, meta["sha256"])}
    if args.compare_rust:
        digest = hashlib.sha256(args.compare_rust.read_bytes()).hexdigest()
        if digest == meta["sha256"]:
            parser.error("the comparison binaries must differ")
        binaries["rust"] = (args.compare_rust, remote + "_rust", digest)
        meta.update(workload="metadata-paired-v1", rust_sha256=digest)
    def save():
        (directory / "results.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
    save()
    try:
        for path, target, digest in binaries.values():
            adb("push", str(path), target)
            if adb("shell", "sha256sum", target).split()[0] != digest:
                raise ValueError("Binary digest mismatch")
            adb("shell", "chmod", "700", target)
        allowed = adb("shell", "taskset", mask, "grep Cpus_allowed_list /proc/self/status")
        if allowed.split()[-1] != str(args.cpu):
            raise ValueError(f"Unexpected CPU affinity: {allowed}")
        if args.compare_rust:
            for batch, backend, implementation in metadata_bench.schedule():
                print(f"Pair {batch}: {implementation} {backend}", flush=True)
                before = snapshot()
                text = adb("shell", "taskset", mask, binaries[implementation][1], backend)
                after = snapshot()
                rows = metadata_bench.summarize(text, backend)
                (directory / f"{batch}_{implementation}_{backend}.csv").write_bytes((text + "\n").encode())
                meta["runs"].append(dict(batch=batch, backend=backend, implementation=implementation,
                                         before=before, after=after, cases=rows))
                save()
            (directory / "report.md").write_text(metadata_bench.comparison(meta), encoding="utf-8")
            meta["state"] = "completed"
            save()
            return
        for batch in (1, 2, 3):
            runs = []
            if args.metadata:
                order = ("forward" if batch % 2 else "reverse",)
            else:
                order = ("hardware", "software") if batch % 2 else ("software", "hardware")
            for backend in order:
                print(f"Batch {batch}: {backend}", flush=True)
                before = snapshot()
                text = adb("shell", "taskset", mask, remote, backend)
                after = snapshot()
                if args.metadata:
                    runs = metadata_bench.summarize(text, backend)
                else:
                    runs.append((backend, validate(text, backend)))
                (directory / f"{batch}_{backend}.csv").write_bytes((text + "\n").encode())
                meta["runs"].append(dict(batch=batch, backend=backend, before=before, after=after))
                save()
            meta.setdefault("batches", []).append(runs if args.metadata else summarize(runs))
            save()
        render = metadata_bench.report if args.metadata else report
        (directory / "report.md").write_text(render(meta), encoding="utf-8")
        meta["state"] = "completed"
        save()
    finally:
        adb("shell", "rm", "-f", *(item[1] for item in binaries.values()))


if __name__ == "__main__":
    main()
