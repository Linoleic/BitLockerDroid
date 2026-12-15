"""Orchestrate authorized v2 jobs. Storage I/O and all timing stay on Android."""
from contextlib import contextmanager
from datetime import datetime, timezone
import re
import shlex
import sys
import time

from .benchmark import (BenchmarkUncertain, rotation_offsets, run_benchmark, storage_bytes,
                        verify_rotation, window_seed, window_slot)
from .client import AdbClient, CliError, PROFILE_ROUNDS
from . import checkpoint, diskstats, regions
from .identity import installed_apk
from .report import save_reports

STRETCH_ROUNDS = checkpoint.STRETCH_ROUNDS
SWITCHES = {"hardware-aes": "aes", "hardware-sha": "sha2"}


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def conditions(client):
    battery = client.shell("dumpsys battery")
    level = re.search(r"^\s*level: (\d+)", battery, re.M)
    temperature = re.search(r"^\s*temperature: (-?\d+)", battery, re.M)
    thermal = re.search(r"Thermal Status:\s*(\d+)", client.shell("dumpsys thermalservice"))
    return {
        "time": now(),
        "battery_percent": int(level[1]) if level else None,
        "battery_temperature_c": int(temperature[1]) / 10 if temperature else None,
        "thermal_status": int(thermal[1]) if thermal else None,
        "power_save": client.shell("settings get global low_power"),
    }


def environment(client):
    return {
        "model": client.shell("getprop ro.product.model"),
        "android": client.shell("getprop ro.build.version.release"),
        "build": client.shell("getprop ro.build.version.incremental"),
        "soc": client.shell("getprop ro.soc.model"),
        "abi": client.shell("getprop ro.product.cpu.abi"),
        "kernel": client.shell("uname -r"),
        **conditions(client),
    }


def volume_info(client, volume):
    info = client.command("volume.info", ("target:s:" + volume["id"],))
    if (info["id"] != volume["id"] or info.get("unlocked") is not True
            or (info.get("guid") or "").casefold() != (volume.get("guid") or "").casefold()
            or info.get("read_only") != volume.get("read_only")):
        raise CliError("Volume identity, lock or write protection changed before benchmark")
    return {k: info.get(k) for k in ("filesystem", "cipher", "sector_size_bytes", "size_bytes",
                                     "free_bytes", "volume_size_bytes", "partition_size_bytes", "partition_offset_bytes")}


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
    if getattr(args, "resume_guids", None):
        selected = [v for v in volumes if (v.get("guid") or "").casefold() in args.resume_guids]
        by_guid = guid_map(selected)
        if set(args.resume_guids) != by_guid.keys():
            raise CliError("Original volume GUIDs are missing or locked")
        ordered = [by_guid[g] for g in args.resume_guids]
        if args.write and any(v.get("read_only") is not False for v in ordered):
            raise CliError("Original volume is no longer writable")
        return ordered
    if args.volume_label:
        selected = []
        for label in args.volume_label:
            matches = [v for v in volumes if v["label"] == label]
            if not matches:
                raise CliError(f"No matching unlocked volume for label {label!r}")
            if len(matches) != 1:
                raise CliError(f"Ambiguous volume label {label!r}")
            selected.append(matches[0])
        volumes = selected
    elif args.device_path:
        volumes = [v for v in volumes if args.device_path in (v["id"], v["id"].split("#")[0])]
    if not volumes:
        raise CliError("No matching unlocked volume")
    if len(volumes) != 1 and not args.all_volumes and not args.volume_label:
        raise CliError("Ambiguous selection. Specify a unique volume or --all-volumes")
    if len({v["id"] for v in volumes}) != len(volumes):
        raise CliError("Duplicate volume ID")
    if args.write and any(v.get("read_only") is not False for v in volumes):
        raise CliError("Selected volume is read-only or has unknown write protection")
    return sorted(volumes, key=lambda v: (v["label"], v.get("guid") or "", v["id"]))


def guid_map(volumes):
    result = {(v.get("guid") or "").casefold(): v for v in volumes}
    if "" in result or len(result) != len(volumes):
        raise CliError("A unique GUID is required for each selected volume")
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


def reacquire_config(client, mode, args):
    print(f"Reauthorize the device in {mode} mode to restore hardware settings. "
          f"Required permission: CONFIGURE_APP", file=sys.stderr, flush=True)
    deadline = time.monotonic() + args.authorization_timeout
    reason = "waiting for authorization"
    while time.monotonic() < deadline:
        try:
            status = client.command("status", timeout=5)
            if status["mode"] == mode and status.get("authorized"):
                reason = "missing CONFIGURE_APP permission"
                if "CONFIGURE_APP" in status["capabilities"]:
                    return status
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


def restore_hardware(client, expected):
    current = checkpoint.hardware(client.command("config.get"))
    if any(current[f + "_supported"] != expected[f + "_supported"] for f in SWITCHES.values()):
        raise CliError("Hardware support changed after mode switch")
    if current == expected:
        return
    for key, field in SWITCHES.items():
        flag = field + "_enabled"
        if current[flag] != expected[flag]:
            set_switch(client, key, expected[flag])
    if checkpoint.hardware(client.command("config.get")) != expected:
        raise CliError("Hardware settings were not restored after mode switch")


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


def persist(directory, report):
    report["checkpoint_sha256"] = checkpoint.digest(report)
    save_reports(directory, report)


def storage_group(client, args, mode, volume, config, step, directory, report):
    if config.get("mode") != mode:
        raise CliError("Access mode changed before benchmark")
    info = volume_info(client, volume)
    if args.drop_page_cache:
        command = shlex.join(["su", "-c", "sync && echo 1 > /proc/sys/vm/drop_caches && echo dropped"])
        if client.shell(command) != "dropped":
            raise CliError("Page-cache drop was not confirmed")
    before = diskstats.snapshot(client, volume) if mode == "root" else None
    started = now()
    pending = dict(mode=mode, volume=volume, volume_info=info, crypto=config, started=started,
                   batch=step["batch"], seed=step["seed"], job_id=None)

    def submitting():
        report["pending"] = pending
        persist(directory, report)

    def rejected():
        report.pop("pending", None)
        persist(directory, report)

    def submitted(job_id):
        pending["job_id"] = job_id
        persist(directory, report)

    def cancelled():
        pending["cancelled"] = True
        persist(directory, report)

    result = run_benchmark(client, volume, mode=mode, profile=args.profile, warmup=args.warmup,
                           samples=args.samples, seed=step["seed"], write=args.write, timeout=args.timeout,
                           on_submit=submitting, on_start=submitted, on_cancelled=cancelled,
                           on_rejected=rejected)
    finished = now()
    counters = diskstats.delta(before, diskstats.snapshot(client, volume)) if before else None
    if client.command("config.get") != config:
        pending["invalid_config"] = True
        raise CliError("Hardware configuration or access mode changed during benchmark")
    return {"mode": mode, "volume": volume, "volume_info": info, "crypto": config, "result": result,
            "started": started, "finished": finished, "partition_io": counters}


def schedule(args, original, volume_count, *, seed=None):
    """Use the same ordered steps for preview and execution, including mode transitions."""
    modes = [original] if args.mode == "auto" else [args.mode]
    if args.mode == "both":
        modes = [original, "non-root" if original == "root" else "root"]
    targets = [True, False] if args.compare_crypto or args.crypto_only else [None]
    current = original
    steps = []
    changes = 0
    for batch in range(1, args.batches + 1):
        direction = 1 if batch % 2 else -1
        for mode in modes[::direction]:
            changes += mode != current
            current = mode
            steps.append(dict(batch=batch, mode=mode, targets=targets[::direction]))
    required = {"WRITE_BENCHMARK"} if args.write else set()
    if args.crypto_only or args.compare_crypto or changes:
        required.add("CONFIGURE_APP")
    default_warmup, default_samples = PROFILE_ROUNDS[args.profile]
    warmup = args.warmup if args.warmup is not None else default_warmup
    samples = args.samples if args.samples is not None else default_samples
    seed = args.seed if seed is None else seed
    split = args.mode == "both" and args.windows == "rotate"
    layout = dict(mode=args.mode, batches=args.batches, split_modes=split)
    for step in steps:
        slot, slots = window_slot(layout, step["batch"], step["mode"])
        step["seed"] = window_seed(seed, args.windows, slot, warmup + samples)
    groups = len(steps) * len(targets) * (1 if args.crypto_only else volume_count)
    payload = storage_bytes(args.profile, warmup + samples, args.write)
    return dict(modes=modes, steps=steps, windows=args.windows, volume_count=volume_count, groups=groups,
                seed=seed, requested_seed=args.seed, split_modes=split, window_slots=slots,
                warmup=warmup, samples=samples, required=sorted(required),
                reauthorizations=changes, restore_mode=current != original,
                cache_drops=groups if args.drop_page_cache else 0,
                **{k: v * groups if not args.crypto_only else 0 for k, v in payload.items()})


def prepare(client, args, *, preview=False):
    status = client.command("status")
    original = status["mode"]
    required = set(schedule(args, original, 1)["required"])
    check_access(status, set() if preview else required)
    volumes = [] if args.crypto_only else select_volumes(client.command("volume.list")["volumes"], args)
    plan = schedule(args, original, len(volumes))
    if args.windows == "rotate":
        rounds = plan["warmup"] + plan["samples"]
        if args.avoid:
            targets = guid_map(volumes)
            prior = regions.history(args.avoid, targets)
            sizes = {}
            for guid, volume in targets.items():
                info = volume_info(client, volume)
                sizes[guid] = (info["volume_size_bytes"], info["sector_size_bytes"])
            seed = regions.allocate(args.profile, args.seed, rounds, plan["window_slots"], sizes, prior)
            plan = schedule(args, original, len(volumes), seed=seed)
            plan["avoid_reports"] = len(args.avoid)
            plan["avoid_ranges"] = sum(map(len, prior.values()))
            if not preview:
                plan["excluded"] = prior
        else:
            for volume in volumes:
                info = volume_info(client, volume)
                if info["volume_size_bytes"] and info["sector_size_bytes"]:
                    rotation_offsets(args.profile, args.seed, rounds, plan["window_slots"],
                                     info["volume_size_bytes"], info["sector_size_bytes"])
    if plan["reauthorizations"]:
        if args.device_path:
            raise CliError("Use --volume-label instead of a device path when switching modes")
        guid_map(volumes)
    return status, volumes, plan


def preview_plan(args):
    if args.start_mode:
        count = args.volume_count or len(args.volume_label) or 1
        plan = schedule(args, args.start_mode, 0 if args.crypto_only else count)
        if args.volume_label:
            plan["labels"] = sorted(args.volume_label)
        plan["offline"] = True
    else:
        status, volumes, plan = prepare(AdbClient(args.serial), args, preview=True)
        plan["labels"] = [v["label"] for v in volumes]
        plan["missing_permissions"] = sorted(set(plan["required"]).difference(status["capabilities"]))
        plan["offline"] = False
    plan["write"] = args.write
    plan["profile"] = args.profile
    plan["workload"] = "key_stretch" if args.crypto_only else "storage"
    plan["write_gib"] = round(plan["write_bytes"] / 2**30, 6)
    plan["read_gib"] = round(plan["read_bytes"] / 2**30, 6)
    return plan


def evaluate(client, args, directory):
    status, volumes, plan = prepare(client, args)
    settings = {k: getattr(args, k) for k in ("mode", "profile", "batches", "windows", "seed", "samples", "warmup", "write",
                                               "crypto_only", "compare_crypto", "drop_page_cache")}
    settings.update(seed=plan["seed"], split_modes=plan["split_modes"])
    report = {"schema_version": 3, "state": "running", "groups": [], "crypto_microbenchmark": [],
              "metadata": {"time": now(), "app": status, "apk": installed_apk(client),
                           "environment": environment(client), "settings": settings, "plan": plan,
                           "conditions": []}}
    meta = report["metadata"]
    meta["targets"] = [(v.get("guid") or "").casefold() for v in volumes]
    meta["hardware"] = checkpoint.hardware(client.command("config.get"))
    meta["checkpoint_version"] = 1
    return execute(client, args, directory, report, status, volumes)


def execute(client, args, directory, report, status, volumes):
    meta = report["metadata"]
    settings, plan = meta["settings"], meta["plan"]
    original, current = meta["app"]["mode"], status["mode"]
    required = set(plan["required"])
    expected = guid_map(volumes) if plan["reauthorizations"] else None
    attempted = current != original
    layouts = {}
    for prior in report["groups"]:
        regions.check_layout(prior["result"], settings, layouts)
    report["state"] = "running"
    persist(directory, report)
    skip = checkpoint.completed(report)
    width = len(volumes) or 1
    try:
        for step in plan["steps"]:
            count = len(step["targets"]) * width
            if skip >= count:
                skip -= count
                continue
            batch, mode = step["batch"], step["mode"]
            if mode != current:
                attempted = True
                switch(client, mode)
                current = mode
                volumes = reacquire(client, mode, expected, args, required)
                restore_hardware(client, meta["hardware"])
            sample = {"batch": batch, "mode": mode, "before": conditions(client)}
            meta["conditions"].append(sample)
            for target in step["targets"]:
                if skip >= width:
                    skip -= width
                    continue
                if args.crypto_only:
                    group = crypto_group(client, args, target)
                    report["crypto_microbenchmark"].append(dict(group, batch=batch))
                    persist(directory, report)
                    continue
                with acceleration(client, target) as config:
                    if target is None and checkpoint.hardware(config) != meta["hardware"]:
                        raise CliError("Hardware acceleration changed since the experiment started")
                    for volume in volumes:
                        if skip:
                            skip -= 1
                            continue
                        print(f"Batch {batch}/{args.batches}: {mode} / {volume['label']} / {args.profile}", flush=True)
                        group = storage_group(client, args, mode, volume, config, step, directory, report)
                        verify_rotation(group["result"], settings, batch)
                        regions.check_layout(group["result"], settings, layouts)
                        if "excluded" in plan:
                            regions.verify_history(group["result"], plan["excluded"])
                        report["groups"].append(dict(group, batch=batch))
                        report.pop("pending", None)
                        persist(directory, report)
            sample["after"] = conditions(client)
            persist(directory, report)
        if checkpoint.completed(report) != plan["groups"]:
            raise CliError("Incomplete experiment group sequence")
        meta["apk_end"] = installed_apk(client)
        if (meta["apk"].get("sha256") and meta["apk_end"].get("sha256")
                and meta["apk"] != meta["apk_end"]):
            raise CliError("Installed APK changed during the experiment")
        report["state"] = "completed"
    except (Exception, KeyboardInterrupt) as exc:
        reason = ("uncertain" if isinstance(exc, BenchmarkUncertain) else
                  "interrupted" if isinstance(exc, KeyboardInterrupt) else "error")
        meta.setdefault("interruptions", []).append(dict(time=now(), completed=checkpoint.completed(report),
                                                       reason=reason))
        pending = report.get("pending", {})
        keep_session = pending.get("job_id") and not pending.get("cancelled")
        if attempted and (isinstance(exc, BenchmarkUncertain) or keep_session):
            print(f"Preserving the job session. Resume before returning to {original} mode.", file=sys.stderr)
            attempted = False
        raise
    finally:
        if report["state"] == "running":
            report["state"] = "failed"
        try:
            if attempted and client.command("status")["mode"] != original:
                switch(client, original)
                # Android defaults to all supported accelerators after restart.
                hw = meta["hardware"]
                if any(hw[f + "_supported"] != hw[f + "_enabled"] for f in SWITCHES.values()):
                    reacquire_config(client, original, args)
                    restore_hardware(client, hw)
        except (CliError, KeyboardInterrupt) as exc:
            if report["state"] == "completed":
                meta.setdefault("interruptions", []).append(dict(time=now(), completed=checkpoint.completed(report),
                                                               reason="error"))
            report["state"] = "failed"
            raise CliError(f"Could not restore {original}. Check mode and hardware settings in the app. {exc}") from exc
        finally:
            persist(directory, report)
    return report
