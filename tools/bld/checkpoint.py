"""Local experiment checkpoints. A digest catches edits, not malicious replacement."""
from contextlib import contextmanager
import hashlib
import json
import os

from .client import CliError

STRETCH_ROUNDS = 1_048_576


@contextmanager
def exclusive(directory):
    """OS lock is released even if the host process dies during a job."""
    directory.mkdir(parents=True, exist_ok=True)
    with (directory / ".bench.lock").open("a+b") as stream:
        try:
            if os.name == "nt":
                import msvcrt
                stream.seek(0)
                msvcrt.locking(stream.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl
                fcntl.flock(stream, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise CliError("Experiment directory already in use or unavailable") from exc
        yield


def digest(report):
    content = {k: v for k, v in report.items() if k != "checkpoint_sha256"}
    raw = json.dumps(content, sort_keys=True, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def hardware(config):
    return {k: config[k] for k in ("aes_enabled", "sha2_enabled", "aes_supported", "sha2_supported")}


def completed(report):
    return len(report["groups"]) + len(report["crypto_microbenchmark"])


def validate_prefix(report):
    meta = report["metadata"]
    settings = meta["settings"]
    plan = meta["plan"]
    crypto = settings["crypto_only"]
    targets = meta["targets"]
    if (len(targets) != plan["volume_count"] or len(set(targets)) != len(targets)
            or not all(targets) or (bool(targets) == crypto)):
        raise CliError("Missing or ambiguous saved volume GUIDs")
    rows = report["crypto_microbenchmark"] if crypto else report["groups"]
    pending = report.get("pending")
    if pending and pending.get("invalid_config"):
        raise CliError("Cannot resume a job measured while configuration changed")
    expected = [(step, target, guid) for step in plan["steps"] for target in step["targets"]
                for guid in (targets or [None])]
    if (len(expected) != plan["groups"] or completed(report) != len(rows)
            or len(rows) + int(bool(pending)) > len(expected) or (pending and crypto)):
        raise CliError("Checkpoint group count is inconsistent")
    jobs = set()
    for index, group in enumerate(rows + ([pending] if pending else [])):
        step, target, guid = expected[index]
        if group["batch"] != step["batch"]:
            raise CliError("Checkpoint batch order changed")
        if crypto:
            if (group["hardware"] is not target or group["rounds"] != STRETCH_ROUNDS
                    or len(group["warmup_us"]) != plan["warmup"] or len(group["samples_us"]) != plan["samples"]
                    or any(type(t) is not int or t <= 0 for t in group["warmup_us"] + group["samples_us"])):
                raise CliError("Invalid crypto checkpoint")
            continue
        config = group["crypto"]
        active = dict(meta["hardware"])
        if target is not None:
            active.update(aes_enabled=target, sha2_enabled=target)
        if (group["mode"] != step["mode"] or config["mode"] != step["mode"]
                or group["volume"]["guid"].casefold() != guid or hardware(config) != active):
            raise CliError("Checkpoint mode, volume or hardware mismatch")
        record = group if group is pending else group["result"]
        job = record.get("job_id")
        if record["seed"] != step["seed"] or (not job and group is not pending) or job in jobs:
            raise CliError("Invalid checkpoint job identity or seed")
        jobs.add(job)
