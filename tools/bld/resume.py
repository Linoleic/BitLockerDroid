"""Resume a trusted local run in place without guessing the outcome of a write."""
from argparse import Namespace

from . import checkpoint, evaluation as ev, regions
from .benchmark import BenchmarkUncertain, recover_job, verify_rotation
from .client import CliError, benchmark_extras


def restore_args(report, options):
    meta = report["metadata"]
    if report.get("state") not in ("failed", "running"):
        raise CliError("Only an interrupted experiment can be resumed")
    if meta.get("checkpoint_version") != 1 or report.get("checkpoint_sha256") != checkpoint.digest(report):
        raise CliError("Missing or modified checkpoint. Use an original resumable results.json")
    settings = meta["settings"]
    if (settings["mode"] not in ("auto", "both", "root", "non-root")
            or settings["windows"] not in ("repeat", "rotate")
            or type(settings["batches"]) is not int or not 1 <= settings["batches"] <= 30
            or (settings["drop_page_cache"] and (settings["write"] or settings["warmup"] != 0
                or settings["samples"] != 1 or settings["windows"] != "repeat"))):
        raise CliError("Invalid saved benchmark settings")
    if settings["write"] is not options.write or settings["drop_page_cache"] is not options.drop_page_cache:
        raise CliError("Repeat exactly the original --write and --drop-page-cache flags when resuming")
    if options.timeout <= 0 or options.authorization_timeout <= 0:
        raise CliError("Timeouts must be positive")
    args = Namespace(**settings, authorization_timeout=options.authorization_timeout, timeout=options.timeout,
                     resume_guids=meta["targets"])
    benchmark_extras("validation", warmup=args.warmup, samples=args.samples, seed=args.seed)
    plan = meta["plan"]
    expected = ev.schedule(args, meta["app"]["mode"], len(meta["targets"]))
    if any(plan[k] != value for k, value in expected.items() if k != "requested_seed"):
        raise CliError("Checkpoint no longer matches the benchmark schedule")
    checkpoint.validate_prefix(report)
    return args


def reconcile(client, report, args, latest, config):
    pending = report.get("pending")
    state = latest.get("state")
    if state not in ("idle", "queued", "running", "cancelling", "succeeded", "failed", "cancelled"):
        raise BenchmarkUncertain("Unexpected device job state")
    active = state in ("queued", "running", "cancelling")
    job_id = pending and pending.get("job_id")
    matches = bool(job_id and job_id == latest.get("job_id"))
    if active and not matches:
        raise BenchmarkUncertain("Another benchmark is active. No jobs were submitted or cancelled")
    if not pending:
        return "continue"
    if pending.get("cancelled") and not matches:
        return "retry_cancelled"
    if not matches:
        if args.write:
            raise BenchmarkUncertain("Cannot verify the pending write. Refusing to repeat it")
        return "retry_read"
    if active and config != pending["crypto"]:
        raise BenchmarkUncertain("Pending job configuration changed. Check bench status")
    result = recover_job(client, job_id, pending["volume"], mode=pending["mode"], profile=args.profile,
                         warmup=args.warmup, samples=args.samples, seed=pending["seed"], write=args.write,
                         timeout=args.timeout)
    if result is None:
        return "retry_cancelled"
    meta = report["metadata"]
    verify_rotation(result, meta["settings"], pending["batch"])
    if "excluded" in meta["plan"]:
        regions.verify_history(result, meta["plan"]["excluded"])
    group = {k: pending[k] for k in ("volume", "volume_info", "crypto", "mode", "started", "batch")}
    group.update(result=result, finished=ev.now(), partition_io=None, recovered=True)
    report["groups"].append(group)
    return "exported"


def resume(client, options, directory):
    report = regions.load_report(directory / "results.json")
    args = restore_args(report, options)
    meta = report["metadata"]
    status = client.command("status")
    ev.check_access(status, set(meta["plan"]["required"]))
    if status["mode"] != meta["app"]["mode"] and not meta["plan"]["reauthorizations"]:
        raise CliError("Restore the original access mode before resuming")
    if (not meta["apk"].get("sha256") or ev.installed_apk(client) != meta["apk"]
            or meta.get("apk_end", {}).get("sha256") not in (None, meta["apk"]["sha256"])):
        raise CliError("Cannot verify the original APK fingerprint")
    env = ev.environment(client)
    for field in ("model", "soc", "abi", "android", "build", "kernel", "power_save"):
        if env.get(field) != meta["environment"].get(field):
            raise CliError(f"Device environment changed: {field}")
    config = client.command("config.get")
    if config["mode"] != status["mode"]:
        raise CliError("Restore the original access mode before resuming")
    latest = client.command("bench.status")
    pending = report.get("pending")
    active_match = bool(
        pending and pending.get("job_id")
        and pending.get("job_id") == latest.get("job_id")
        and latest.get("state") in ("queued", "running", "cancelling")
    )
    completed_match = bool(
        args.compare_crypto and pending and pending.get("job_id")
        and pending["job_id"] == latest.get("job_id")
        and latest.get("state") == "succeeded"
        and config == pending["crypto"]
    )
    if not active_match and not completed_match and checkpoint.hardware(config) != meta["hardware"]:
        raise CliError("Restore the original hardware acceleration settings before resuming")
    volumes = [] if args.crypto_only else ev.select_volumes(client.command("volume.list")["volumes"], args)
    saved = checkpoint.completed(report)
    recovery = reconcile(client, report, args, latest, config)
    if (active_match or completed_match) and checkpoint.hardware(config) != meta["hardware"]:
        ev.restore_hardware(client, meta["hardware"])
    report.pop("pending", None)
    if report["state"] == "running":
        meta.setdefault("interruptions", []).append(dict(time=ev.now(), completed=saved, reason="detected"))
    meta.setdefault("resumes", []).append(dict(time=ev.now(), completed=saved, environment=env, recovery=recovery))
    print(f"Resume: {saved} saved groups, {recovery}, {meta['plan']['groups'] - checkpoint.completed(report)} remaining",
          flush=True)
    return ev.execute(client, args, directory, report, status, volumes)
