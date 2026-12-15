"""Choose reproducible Benchmark v2 seeds excluding previously sampled byte ranges."""

import json

from . import checkpoint
from .benchmark import (WindowOverlap, planned_ranges, rotation_offsets, validate_report,
                        verify_rotation, window_seed, window_slot)
from .client import CliError


def load_report(path):
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(data, dict) or data.get("schema_version") != 3:
        raise CliError("Use a bld_bench results.json (schema 3), not a single bench export")
    # Older schema 3 reports predate checkpoints and have neither field.
    if "checkpoint_sha256" in data or "checkpoint_version" in data["metadata"]:
        if data.get("checkpoint_sha256") != checkpoint.digest(data):
            raise CliError("Missing or modified checkpoint digest. Use the original results.json")
    manifest = data["metadata"].get("plan", {})
    excluded = manifest.get("excluded", {})
    if manifest.get("avoid_reports"):
        if not excluded or sum(map(len, excluded.values())) != manifest["avoid_ranges"]:
            raise CliError("Missing or incomplete exclusion history")
        for ranges in excluded.values():
            if ranges != sorted(ranges) or not all(type(a) is int and type(b) is int and 0 <= a < b
                                                  for a, b in ranges):
                raise CliError("Invalid historical read ranges")
    layouts = {}
    jobs = set()
    for group in data["groups"]:
        plan = data["metadata"]["settings"]
        result = group["result"]
        job_id = result.get("job_id")
        if not isinstance(job_id, str) or not job_id.strip() or job_id in jobs:
            raise CliError("Invalid or duplicate benchmark job ID")
        jobs.add(job_id)
        batch = group.get("batch", 1)
        slot, _ = window_slot(plan, batch, group["mode"])
        seed = window_seed(plan["seed"], plan.get("windows", "repeat"), slot,
                           result["warmup_rounds"] + result["samples"])
        validate_report(result, group["volume"], job_id=job_id, mode=group["mode"],
                        profile=plan["profile"], warmup=plan["warmup"], samples=plan["samples"],
                        seed=seed, write=plan["write"])
        verify_rotation(result, plan, batch)
        check_layout(result, plan, layouts)
        if excluded:
            verify_history(result, excluded)
    return data


def check_layout(result, settings, layouts):
    """Both mode slots must refer to the same underlying volume geometry."""
    if settings.get("split_modes"):
        guid = (result.get("volume_guid") or "").casefold()
        size = result["volume_size_bytes"], result["sector_bytes"]
        if not guid or layouts.setdefault(guid, size) != size:
            raise CliError("Inconsistent volume geometry across access modes")


def read_ranges(result):
    for row in result["rounds"]:
        for key in ("seq_read", "rand_4k_read"):
            measurement = row["measurements"][key]
            start = measurement["offset_bytes"]
            size = result["random_region_bytes"] if key == "rand_4k_read" else measurement["bytes"]
            if type(start) is not int or start < 0 or start + size > result["volume_size_bytes"]:
                raise CliError("Invalid historical read window")
            yield start, start + size


def history(paths, guids):
    """Use actual offsets, including warmups and the full random region, across profiles."""
    prior = {guid: set() for guid in guids}
    for path in paths:
        data = load_report(path)
        matched = False
        for group in data["groups"]:
            guid = (group["volume"].get("guid") or "").casefold()
            if guid not in prior:
                continue
            matched = True
            prior[guid].update(read_ranges(group["result"]))
        inherited = data["metadata"].get("plan", {}).get("excluded", {})
        for guid in prior.keys() & inherited.keys():
            prior[guid].update(map(tuple, inherited[guid]))
        if not matched:
            raise CliError(f"No matching volume GUID in {path.name}")
    return {guid: sorted(ranges) for guid, ranges in prior.items()}


def overlaps(current, prior):
    """Compare two sorted sequences of half-open byte ranges."""
    i = 0
    for start, end in current:
        while i < len(prior) and prior[i][1] <= start:
            i += 1
        if i < len(prior) and prior[i][0] < end:
            return True
    return False


def allocate(profile, seed, rounds, slots, sizes, prior):
    if not all(size and sector for size, sector in sizes.values()):
        raise CliError("Cannot exclude prior reads without volume and sector sizes")
    for candidate in range(seed, seed + 4096):
        window_seed(candidate, "rotate", slots, rounds)
        try:
            for guid, (size, sector) in sizes.items():
                offsets = rotation_offsets(profile, candidate, rounds, slots, size, sector)
                if overlaps(planned_ranges(profile, offsets), prior[guid]):
                    break
            else:
                return candidate
        except WindowOverlap:
            continue
    raise CliError("No disjoint plan within 4096 seeds. Change --seed or reduce batches.")


def verify_history(result, prior):
    guid = (result.get("volume_guid") or "").casefold()
    if guid not in prior or overlaps(sorted(read_ranges(result)), prior[guid]):
        raise CliError("Exported read windows do not match the exclusion plan")
