"""Orchestrate authorized v2 jobs. Storage I/O and all timing stay on Android."""
from contextlib import contextmanager
from datetime import datetime, timezone
import re
import shlex
import sys
import time

from .benchmark import BenchmarkUncertain, run_benchmark
from .client import CliError, PROFILE_ROUNDS
from .report import save_reports

STRETCH_ROUNDS = 1_048_576
SWITCHES = {"hardware-aes": "aes", "hardware-sha": "sha2"}


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def environment(client):
    battery = client.shell("dumpsys battery")
    level = re.search(r"^\s*level: (\d+)", battery, re.M)
    temperature = re.search(r"^\s*temperature: (-?\d+)", battery, re.M)
    thermal = re.search(r"Thermal Status:\s*(\d+)", client.shell("dumpsys thermalservice"))
    return {
        "model": client.shell("getprop ro.product.model"),
        "android": client.shell("getprop ro.build.version.release"),
        "build": client.shell("getprop ro.build.version.incremental"),
        "soc": client.shell("getprop ro.soc.model"),
        "abi": client.shell("getprop ro.product.cpu.abi"),
        "kernel": client.shell("uname -r"),
        "battery_percent": int(level[1]) if level else None,
        "battery_temperature_c": int(temperature[1]) / 10 if temperature else None,
        "thermal_status": int(thermal[1]) if thermal else None,
        "power_save": client.shell("settings get global low_power"),
    }


def check_access(status, required):
    if status.get("authorized") is not True:
        raise CliError("Enable ADB command access for the test device in Settings > Advanced Options")
    missing = required.difference(status.get("capabilities", []))
    if missing:
        raise CliError("Missing ADB permissions: " + ", ".join(sorted(missing)))
    if status.get("benchmark_version") != 2 or "config.get" not in status.get("commands", []):
        raise CliError("Install a build with Benchmark v2 and config.get. v1.3.0 is not compatible.")


def select_volumes(rows, args):
    volumes = [v for v in rows if v.get("unlocked") is True]
    if args.volume_label:
        volumes = [v for v in volumes if v["label"] == args.volume_label]
    elif args.device_path:
        volumes = [v for v in volumes if args.device_path in (v["id"], v["id"].split("#")[0])]
    if not volumes:
        raise CliError("No matching unlocked volume")
    if len(volumes) != 1 and not args.all_volumes:
        raise CliError("Ambiguous selection. Specify a unique volume or --all-volumes")
    if len({v["id"] for v in volumes}) != len(volumes):
        raise CliError("Duplicate volume ID")
    if args.write and any(v.get("read_only") is not False for v in volumes):
        raise CliError("Selected volume is read-only or has unknown write protection")
    return sorted(volumes, key=lambda v: (v["label"], v.get("guid") or "", v["id"]))


def guid_map(volumes):
    result = {(v.get("guid") or "").casefold(): v for v in volumes}
    if "" in result or len(result) != len(volumes):
        raise CliError("Mode changes require a unique GUID for each selected volume")
    return result


def switch(client, mode):
    try:
        client.command("config.set", ("key:s:mode", "value:s:" + mode))
    except CliError as exc:
        if "DeadObjectException" not in str(exc):
            raise
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        try:
            if client.command("status", timeout=5)["mode"] == mode:
                return
        except CliError as exc:
            if exc.envelope:
                raise
        time.sleep(1)
    raise CliError(f"Could not confirm the switch to {mode}")


def reacquire(client, mode, expected, args, required):
    print(f"Reauthorize the same disk in {mode} mode and unlock the selected volumes. "
          f"Required permissions: {', '.join(sorted(required))}", file=sys.stderr, flush=True)
    deadline = time.monotonic() + args.authorization_timeout
    reason = "waiting for authorization"
    while time.monotonic() < deadline:
        try:
            status = client.command("status", timeout=5)
            if status["mode"] == mode and status.get("authorized"):
                reason = "missing permissions or unlocked volumes"
                if required.issubset(status["capabilities"]):
                    rows = client.command("volume.list", timeout=10)["volumes"]
                    unlocked = [v for v in rows if v.get("unlocked")]
                    if unlocked:
                        by_guid = guid_map(unlocked)
                        reason = "volume GUIDs differ or some volumes are still locked"
                        if expected.keys() <= by_guid.keys():
                            selected = select_volumes(rows, args)
                            if guid_map(selected).keys() != expected.keys():
                                raise CliError("Volume selection changed after mode switch")
                            return [by_guid[g] for g in expected]
        except CliError as exc:
            if not any(marker in str(exc) for marker in ("AUTHORIZATION_REQUIRED", "DeadObjectException")):
                raise
        time.sleep(1)
    raise CliError(f"Timed out in {mode}: {reason}")


def set_switch(client, key, value):
    target = "on" if value else "off"
    reply = client.command("config.set", ("key:s:" + key, "value:s:" + target))
    if reply.get("enabled") is not value:
        raise CliError(f"Could not apply {key}={target}")


@contextmanager
def acceleration(client, target, *, sha_only=False):
    original = client.command("config.get")
    changed = {}
    try:
        if target is not None:
            for key, field in SWITCHES.items():
                if sha_only and field != "sha2":
                    continue
                old = original.get(field + "_enabled")
                if type(old) is not bool or original.get(field + "_supported") is not True:
                    raise CliError(f"Hardware comparison unavailable for {key}")
                if old != target:
                    changed[key] = old
                    set_switch(client, key, target)
        active = client.command("config.get") if changed else original
        for field in SWITCHES.values():
            if sha_only and field != "sha2":
                continue
            if target is not None and active.get(field + "_enabled") is not target:
                raise CliError("Wrong hardware acceleration state")
        yield active
    except BenchmarkUncertain:
        # A lost reply may leave the benchmark running with this configuration.
        if changed:
            print(f"After the task stops, restore hardware switches: {changed}", file=sys.stderr)
            changed.clear()
        raise
    finally:
        failures = []
        for key, value in reversed(list(changed.items())):
            try:
                set_switch(client, key, value)
            except CliError as exc:
                failures.append(str(exc))
        if failures:
            raise CliError("Hardware restoration failed: " + "; ".join(failures))


def crypto_group(client, args, hardware):
    # Key stretching is a single-operation command, unlike the multiround storage job.
    warmup, samples = PROFILE_ROUNDS[args.profile]
    warmup = args.warmup if args.warmup is not None else warmup
    samples = args.samples if args.samples is not None else samples
    times = []
    with acceleration(client, hardware, sha_only=True):
        for _ in range(warmup + samples):
            data = client.command("bench.crypto", (f"rounds:i:{STRETCH_ROUNDS}",))
            if (data.get("hw_enabled") is not hardware or data.get("rounds") != STRETCH_ROUNDS
                    or type(data.get("us")) is not int or data["us"] <= 0):
                raise CliError("Invalid key-stretching result or hardware state")
            times.append(data["us"])
    return {"hardware": hardware, "rounds": STRETCH_ROUNDS,
            "warmup_us": times[:warmup], "samples_us": times[warmup:]}


def storage_group(client, args, mode, volume, config):
    if config.get("mode") != mode:
        raise CliError("Access mode changed before benchmark")
    if args.drop_page_cache:
        command = shlex.join(["su", "-c", "sync && echo 1 > /proc/sys/vm/drop_caches && echo dropped"])
        if client.shell(command) != "dropped":
            raise CliError("Page-cache drop was not confirmed")
    started = now()
    result = run_benchmark(client, volume, mode=mode, profile=args.profile, warmup=args.warmup,
                           samples=args.samples, seed=args.seed, write=args.write, timeout=args.timeout)
    if client.command("config.get") != config:
        raise CliError("Hardware configuration or access mode changed during benchmark")
    return {"mode": mode, "volume": volume, "crypto": config, "result": result,
            "started": started, "finished": now()}


def evaluate(client, args, directory):
    status = client.command("status")
    original = status["mode"]
    modes = [original] if args.mode == "auto" else [args.mode]
    if args.mode == "both":
        modes = [original, "non-root" if original == "root" else "root"]
    switching = any(m != original for m in modes)
    required = {"WRITE_BENCHMARK"} if args.write else set()
    if args.crypto_only or args.compare_crypto or switching:
        required.add("CONFIGURE_APP")
    check_access(status, required)
    volumes = [] if args.crypto_only else select_volumes(client.command("volume.list")["volumes"], args)
    if args.device_path and switching:
        raise CliError("Use --volume-label instead of a device path when switching modes")
    expected = guid_map(volumes) if switching else None
    settings = {k: getattr(args, k) for k in ("mode", "profile", "seed", "samples", "warmup", "write",
                                               "crypto_only", "compare_crypto", "drop_page_cache")}
    report = {"schema_version": 3, "state": "running", "groups": [], "crypto_microbenchmark": [],
              "metadata": {"time": now(), "app": status, "environment": environment(client), "settings": settings}}
    save_reports(directory, report)
    attempted = False
    try:
        if args.crypto_only:
            for hardware in (True, False):
                report["crypto_microbenchmark"].append(crypto_group(client, args, hardware))
                save_reports(directory, report)
        else:
            for mode in modes:
                if mode != original:
                    attempted = True
                    switch(client, mode)
                    volumes = reacquire(client, mode, expected, args, required)
                for target in ([True, False] if args.compare_crypto else [None]):
                    with acceleration(client, target) as config:
                        for volume in volumes:
                            print(f"Testing {mode} / {volume['label']} / {args.profile}", flush=True)
                            report["groups"].append(storage_group(client, args, mode, volume, config))
                            save_reports(directory, report)
        report["state"] = "completed"
    except BenchmarkUncertain:
        if attempted:
            print(f"After the task stops, restore {original} mode in the app.", file=sys.stderr)
            attempted = False
        raise
    finally:
        if report["state"] == "running":
            report["state"] = "failed"
        try:
            if attempted and client.command("status")["mode"] != original:
                switch(client, original)
        except (CliError, KeyboardInterrupt) as exc:
            report["state"] = "failed"
            raise CliError(f"Could not restore {original}. Switch back in the app. {exc}") from exc
        finally:
            save_reports(directory, report)
    return report
