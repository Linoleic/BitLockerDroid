"""Submit one Benchmark v2 job, wait for it and verify the unmodified export."""

import math
import time

from .client import ADB_TIMEOUT, PROFILE_ROUNDS, CliError, benchmark_extras


class BenchmarkUncertain(CliError):
    """The device may still be busy. Do not retry or change its configuration."""


_MIB = 1024 * 1024
# BenchmarkPlan v2: sequential MiB, random operations, random window MiB.
_WORKLOADS = {"quick": (32, 16, 100, 50, 16), "standard": (128, 64, 1000, 250, 128)}
_ACTIVE = ("queued", "running", "cancelling")
_TERMINAL = ("succeeded", "failed", "cancelled")


def storage_bytes(profile, rounds, write):
    """Logical payload per job, excluding verification reads and filesystem overhead."""
    read_mb, write_mb, reads, writes, region_mb = _WORKLOADS[profile]
    return {
        "read_bytes": rounds * (read_mb * _MIB + reads * 4096),
        "write_bytes": region_mb * _MIB + rounds * (write_mb * _MIB + writes * 4096) if write else 0,
    }


def window_seed(seed, policy, batch, rounds):
    if policy not in ("repeat", "rotate") or type(batch) is not int or batch < 1:
        raise CliError("Invalid read window policy or batch")
    value = seed + ((batch - 1) * rounds if policy == "rotate" else 0)
    if type(seed) is not int or not 0 <= seed <= value <= 2147483647:
        raise CliError("Batch seed would exceed the Benchmark v2 range")
    return value


def window_slot(settings, batch, mode):
    batches = settings.get("batches", 1)
    if type(batches) is not int or type(batch) is not int or not 1 <= batch <= batches <= 30:
        raise CliError("Invalid rotation batch count")
    if settings.get("split_modes"):
        if settings["mode"] != "both" or mode not in ("root", "non-root"):
            raise CliError("Invalid split-mode window plan")
        return batch + (batches if mode == "non-root" else 0), batches * 2
    return batch, batches


def verify_rotation(result, settings, batch):
    """Mirror BenchmarkPlan.window, checking the entire plan against the real volume."""
    if settings.get("windows", "repeat") != "rotate":
        return
    rounds = result["warmup_rounds"] + result["samples"]
    batch, batches = window_slot(settings, batch, result.get("mode"))
    seed = settings["seed"]
    expected = window_seed(seed, "rotate", batch, rounds)
    _expect(result, seed=expected)
    offsets = rotation_offsets(result["profile"], seed, rounds, batches,
                               result["volume_size_bytes"], result["sector_bytes"])
    for key, series in offsets.items():
        first = (batch - 1) * rounds
        for row, offset in zip(result["rounds"], series[first:first + rounds]):
            _expect(row["measurements"][key], offset_bytes=offset)


class WindowOverlap(CliError):
    """This candidate seed would reuse a window."""


def rotation_offsets(profile, seed, rounds, batches, volume_size, sector):
    start = 64 * max(sector, 512)
    read_mb, _, _, _, region_mb = _WORKLOADS[profile]
    offsets = {}
    for key, size in (("seq_read", read_mb * _MIB), ("rand_4k_read", region_mb * _MIB)):
        count = (volume_size - start) // size
        offsets[key] = []
        if count < batches * rounds:
            raise CliError("Volume too small for disjoint read windows. Reduce batches or rounds.")
        shift = count // 2 if key == "rand_4k_read" else 0
        for n in range(batches * rounds):
            offset = start + (seed + n + shift) % count * size
            offsets[key].append(offset)
    ranges = planned_ranges(profile, offsets)
    if any(end > next_start for (_, end), (next_start, _) in zip(ranges, ranges[1:])):
        raise WindowOverlap("Sequential and random read windows overlap. Change seed or reduce the workload.")
    return offsets


def planned_ranges(profile, offsets):
    read_mb, _, _, _, region_mb = _WORKLOADS[profile]
    return sorted((start, start + size * _MIB)
                  for key, size in (("seq_read", read_mb), ("rand_4k_read", region_mb))
                  for start in offsets[key])


def _require(condition, field):
    if not condition:
        raise CliError(f"Inconsistent Benchmark v2 export: {field}")


def _expect(obj, **fields):
    for key, value in fields.items():
        actual = obj.get(key)
        _require(type(actual) is type(value) and actual == value, key)


def _rate(row, key, expected):
    actual = row.get(key)
    _require(type(actual) in (int, float) and math.isclose(actual, expected), key)


def _check_measurement(row, test, size, operations):
    measurement = row["measurements"][test]
    _expect(measurement, bytes=size)
    elapsed = measurement.get("elapsed_ns")
    sync = measurement.get("sync_ns")
    _require(type(elapsed) is int and elapsed > 0, f"{test}.elapsed_ns")
    _require(type(sync) is int and 0 <= sync <= elapsed, f"{test}.sync_ns")
    direction = "write" if test.endswith("_write") else "read"
    _require((sync > 0) == (direction == "write"), f"{test}.sync_ns")
    if operations:
        _expect(measurement, operations=operations)
        _rate(row, f"random_4k_{direction}_iops", operations * 1e9 / elapsed)
        _rate(row, f"random_4k_{direction}_latency_ms", elapsed / 1e6 / operations)
        # Device reports percentiles, not raw operation latencies. Never average percentiles.
        latency = measurement["latency_ns"]
        keys = ["p50", "p95"] + (["p99"] if operations >= 100 else []) + ["max"]
        values = [latency[k] for k in keys]
        _require(all(type(v) is int and 0 <= v <= elapsed for v in values)
                 and values == sorted(values) and values[-1] * operations >= elapsed, f"{test}.latency_ns")
    else:
        _require("operations" not in measurement, f"{test}.operations")
        _rate(row, f"sequential_{direction}_mb_s", size * 1e9 / elapsed / _MIB)
    return measurement


def validate_report(report, volume, *, job_id, mode, profile, warmup, samples, seed, write):
    """Check identity, plan, round membership and aggregates without changing raw data."""
    try:
        default_warmup, default_samples = PROFILE_ROUNDS[profile]
        warmup = default_warmup if warmup is None else warmup
        samples = default_samples if samples is None else samples
        read_mb, write_mb, reads, writes, region_mb = _WORKLOADS[profile]
        _expect(report, schema_version=2, benchmark_version=2, state="succeeded", job_id=job_id,
                mode=mode, profile=profile, write=write, seed=seed, samples=samples, warmup_rounds=warmup,
                verification="passed" if write else "not_applicable", throughput_unit="MiB/s",
                page_cache="preserve", read_pattern="rotating", queue_depth=1,
                random_region_bytes=region_mb * _MIB, setup_write_bytes=region_mb * _MIB if write else 0)
        _require((report["volume_guid"] or "").casefold() == (volume.get("guid") or "").casefold(),
                 "volume_guid")
        _expect(report, volume_path=volume["id"].split("#", 1)[0])
        rounds = report["rounds"]
        _require(isinstance(rounds, list) and len(rounds) == warmup + samples, "round count")
        tests = {"seq_read": (read_mb * _MIB, 0), "rand_4k_read": (reads * 4096, reads)}
        if write:
            tests.update(seq_write=(write_mb * _MIB, 0), rand_4k_write=(writes * 4096, writes))
        for index, row in enumerate(rounds):
            _expect(row, round=index, warmup=index < warmup)
            _require(row["measurements"].keys() == tests.keys(), f"round {index} tests")
        summary = report["summary"]
        _require(summary["measurements"].keys() == tests.keys(), "summary tests")
        for test, (size, ops) in tests.items():
            measured = [_check_measurement(row, test, size, ops) for row in rounds][warmup:]
            total = _check_measurement(summary, test, size * samples, ops * samples)
            for field in ("elapsed_ns", "sync_ns"):
                _expect(total, **{field: sum(m[field] for m in measured)})
            if ops:
                _expect(total["latency_ns"], max=max(m["latency_ns"]["max"] for m in measured))
            else:
                peak = "peak_write_mb_s" if test == "seq_write" else "peak_read_mb_s"
                peaks = [row[peak] for row in rounds]
                _require(all(type(v) in (int, float) and math.isfinite(v) and v > 0 for v in peaks), peak)
                _rate(summary, peak, max(peaks[warmup:]))
    except (KeyError, AttributeError, TypeError, OverflowError, ValueError, ZeroDivisionError) as exc:
        raise CliError(f"Malformed Benchmark v2 export: {exc}") from exc
    return report


def _remaining(deadline):
    left = deadline - time.monotonic()
    if left <= 0:
        raise CliError("Benchmark timed out")
    return min(left, ADB_TIMEOUT)


def _wait(client, job_id, status, deadline):
    while True:
        if (not isinstance(status, dict) or status.get("job_id") != job_id
                or status.get("state") not in _ACTIVE + _TERMINAL):
            raise CliError(f"Unexpected benchmark status for {job_id}")
        if status["state"] in _TERMINAL:
            return status
        time.sleep(min(1.0, _remaining(deadline)))
        status = client.command("bench.status", (f"job_id:s:{job_id}",), timeout=_remaining(deadline))


def _cancel(client, job_id):
    # Allow cleanup its own bounded grace period, even after the main deadline.
    deadline = time.monotonic() + 30
    try:
        response = client.command("bench.cancel", (f"job_id:s:{job_id}",), timeout=_remaining(deadline))
        final = _wait(client, job_id, response, deadline)
    except (CliError, OSError, KeyboardInterrupt) as exc:
        raise BenchmarkUncertain(f"Cannot confirm cancellation. Check bench status {job_id} before retrying.") from exc
    if final["state"] == "failed":
        raise CliError(f"Benchmark {job_id} failed during cancellation ({final.get('error')}). Check cleanup.")
    return final["state"] == "cancelled"


def _export(client, job_id, final, deadline, volume, **plan):
    if final["state"] != "succeeded":
        raise CliError(f"Benchmark {job_id} {final['state']} ({final.get('error', 'no details')})")
    report = client.command("bench.export", (f"job_id:s:{job_id}",), timeout=_remaining(deadline))
    return validate_report(report, volume, job_id=job_id, **plan)


def recover_job(client, job_id, volume, *, mode, profile, warmup, samples, seed, write, timeout):
    """Observe only this recorded job. None means the device confirmed cancellation."""
    if not isinstance(job_id, str) or not job_id.strip():
        raise BenchmarkUncertain("Cannot confirm benchmark state without a job ID")
    if not math.isfinite(timeout) or timeout <= 0:
        raise CliError("Benchmark timeout must be positive and finite")
    deadline = time.monotonic() + timeout
    try:
        status = client.command("bench.status", (f"job_id:s:{job_id}",), timeout=_remaining(deadline))
        final = _wait(client, job_id, status, deadline)
    except (CliError, OSError, KeyboardInterrupt) as exc:
        raise BenchmarkUncertain(f"Cannot confirm benchmark {job_id} state ({exc}). Do not retry the job.") from exc
    if final["state"] == "cancelled":
        return None
    return _export(client, job_id, final, deadline, volume, mode=mode, profile=profile,
                   warmup=warmup, samples=samples, seed=seed, write=write)


def run_benchmark(client, volume, *, mode, profile, warmup, samples, seed, write, timeout,
                  on_start=None, on_cancelled=None, on_submit=None, on_rejected=None):
    """Submit exactly once. Only cancel a job for which we received an ID."""
    if not math.isfinite(timeout) or timeout <= 0:
        raise CliError("Benchmark timeout must be positive and finite")
    if profile not in PROFILE_ROUNDS or seed is None:
        raise CliError("A benchmark profile and seed are required")
    extras = benchmark_extras(volume["id"], profile=profile, warmup=warmup, samples=samples,
                              seed=seed, write=write)
    status = client.command("status")
    if status.get("benchmark_version") != 2:
        raise CliError("Benchmark v2 required. Upgrade BitLockerDroid before starting a job.")
    if (status.get("authorized") is not True or status.get("mode") != mode
            or status.get("device_id") != volume["device_id"] or volume.get("unlocked") is not True):
        raise CliError("Check device authorization, access mode and unlocked volume before benchmarking")
    if write and (volume.get("read_only") is not False or "WRITE_BENCHMARK" not in status.get("capabilities", ())):
        raise CliError("Write benchmark requires a writable volume and WRITE_BENCHMARK permission")

    if on_submit is not None:
        on_submit()
    deadline = time.monotonic() + timeout
    try:
        job = client.command("bench.run", extras, timeout=_remaining(deadline))
        job_id = job.get("job_id") if isinstance(job, dict) else None
        if not isinstance(job_id, str) or not job_id.strip():
            raise CliError("Missing job ID")
    except (CliError, OSError, KeyboardInterrupt) as exc:
        # Only these provider errors are guaranteed to precede creation of a job.
        # A generic failure may also come from building the reply after dispatch.
        if isinstance(exc, CliError) and exc.envelope and exc.envelope.get("ok") is False:
            code = exc.envelope.get("error", {}).get("code")
            if code in ("AUTHORIZATION_REQUIRED", "CAPABILITY_REQUIRED", "VOLUME_NOT_FOUND",
                        "VOLUME_NOT_OPEN", "VOLUME_READ_ONLY", "CALLER_NOT_ALLOWED", "UNKNOWN_COMMAND"):
                if on_rejected is not None:
                    on_rejected()
                raise
        raise BenchmarkUncertain(f"Start not confirmed ({exc}). Check bench status before retrying.") from exc

    try:
        if on_start is not None:
            on_start(job_id)
        final = _wait(client, job_id, job, deadline)
        if final.get("state") == "cancelled" and on_cancelled is not None:
            on_cancelled()
    except (Exception, KeyboardInterrupt):
        # A checkpoint failure must not strand a running write. Completion
        # can beat cancellation, in which case the ID must stay recoverable.
        if _cancel(client, job_id) and on_cancelled is not None:
            on_cancelled()
        raise
    return _export(client, job_id, final, deadline, volume, mode=mode, profile=profile,
                   warmup=warmup, samples=samples, seed=seed, write=write)
