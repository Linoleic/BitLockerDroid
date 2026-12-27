"""Replay process exits and partial or complete loss of unsynced writes."""
import argparse
import io
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

FORMATS = {
    "fat32": (["mkfs.fat", "-F", "32"], ["fsck.fat", "-n"]),
    "exfat": (["mkfs.exfat"], ["fsck.exfat", "-n"]),
    "ntfs": (["mkntfs", "-Q", "-F", "-s", "512"], ["ntfsfix", "-n"]),
}
OLD = b"A" * 8192
NEW = b"B" * 4096 + b"C" * 61441


def probe(image, fs, operation, arg, expected=0, allow_read_error=False, batch=None):
    with image.open("rb" if operation == "read" else "r+b") as f:
        fd = f.fileno()
        command = [args.probe, str(fd), fs, operation, arg]
        if batch is not None:
            command.append(str(batch))
        result = subprocess.run(command,
                                pass_fds=(fd,), capture_output=True, timeout=30)
    if arg.startswith("block-") and result.returncode == 78:
        return None
    if allow_read_error and operation == "read" and result.returncode == 1:
        return None
    if result.returncode != expected:
        raise RuntimeError(f"{fs} {operation} {arg}: rc={result.returncode}\n"
                           + result.stderr.decode(errors="replace")[-1200:])
    return result.stdout


def uncommitted(trace):
    stream = io.BytesIO(trace)
    pending = []
    barriers = 0
    while line := stream.readline():
        if line == b"B\n":
            pending.clear()
            barriers += 1
        else:
            op, offset, length = line.split()
            data = stream.read(int(length))
            if op != b"W" or len(data) != int(length):
                raise ValueError("Invalid write trace")
            pending.append((int(offset), data))
    return pending, barriers


def check(image, fs):
    result = subprocess.run([*FORMATS[fs][1], image], capture_output=True, timeout=30)
    if result.returncode < 0 or result.returncode > 1:
        raise RuntimeError(f"{fs} checker failed: {result}")
    if result.returncode:
        return (result.stdout + result.stderr).decode(errors="replace") or "Checker returned 1"
    return ""


def inspect(image, fs, operation, cut, model, payload=NEW, acknowledged=None):
    guard = probe(image, fs, "read", "/guard.bin")
    data = probe(image, fs, "read", "/probe.bin", allow_read_error=True)
    if guard != b"G" * 4096:
        raise RuntimeError("Unrelated guard file changed")
    final = (OLD if operation == "append" else b"") + payload
    if operation == "overwrite":
        final = NEW[:5121]
    problem = check(image, fs)
    if data is None:
        state = "unreadable"
        problem += "Adapter could not read probe.bin\n"
        if fs == "ntfs":
            # ntfscat may return zero even after a partial read. Keep stderr too.
            out = subprocess.run(["ntfscat", image, "/probe.bin"], capture_output=True, timeout=30)
            problem += f"ntfscat bytes={len(out.stdout)}: {out.stderr.decode(errors='replace')}"
    elif data == final:
        state = "complete"
    elif operation != "replace" and data == OLD:
        state = "original"
    elif operation == "overwrite" and len(data) == len(OLD) and final.startswith(data.rstrip(b"A")):
        # The old suffix consists entirely of A and all new bytes are B or C.
        state = "mixed"
    elif operation == "replace" and not data:
        state = "empty"
    elif data and final.startswith(data) and (operation != "append" or len(data) >= len(OLD)):
        state = "prefix"
    else:
        state = "mismatch"
        problem += "File bytes do not match the original or expected prefix\n"
    if fs == "ntfs" and operation in ("append", "replace") and model == "process" and cut in ("partial", "written"):
        acknowledged = (OLD if operation == "append" else b"") + (NEW[:4096] if cut == "partial" else NEW)
    if acknowledged is not None and data != acknowledged:
        problem += "NTFS did not preserve the exact bytes acknowledged before process exit\n"
    length = len(data) if data is not None else -1
    outcome = "ISSUE" if problem else "EXPOSED" if state in ("mixed", "empty", "prefix") else "ok"
    print(f"{fs:5} {operation:7} {cut:10} {model:7} {state:9} {length:6} "
          f"result={outcome}", flush=True)
    if problem:
        print(problem.strip()[:600])
    if cut == "synced" and (problem or data != final):
        raise RuntimeError("Successful sync did not preserve a clean, complete file")
    committed = final if cut in ("synced", "finalized") else (b"" if operation == "replace" else OLD)
    if model == "power" and (problem or data != committed):
        raise RuntimeError("Unexpected content at the last device barrier")
    return outcome


def rollback(image, writes):
    with image.open("r+b") as f:
        for offset, data in reversed(writes):
            f.seek(offset)
            f.write(data)
        f.flush()
        os.fsync(f.fileno())


def batch_payload(batch):
    # Independent byte oracle for two full requests and a non-sector-aligned tail.
    sectors = batch // 512
    return b"".join(i.to_bytes(2, "little") + bytes([ord("B") + i // sectors]) * 510
                    for i in range(2 * sectors + 1))[:2 * batch + 37]


def batch_cuts(seed, image):
    outcomes = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        payload = batch_payload(batch)
        print(f"NTFS batch={batch} bytes", flush=True)
        for operation in ("append", "replace", "saf"):
            final = (OLD if operation == "append" else b"") + payload
            cuts = ["first", "second", "tail", "synced"]
            if operation == "saf":
                cuts.insert(-1, "finalized")
            for cut in cuts:
                subprocess.run(["cp", "--sparse=always", seed, image], check=True)
                trace = probe(image, "ntfs", operation, cut, 77, batch=batch)
                pending, barriers = uncommitted(trace)
                durable = cut in ("finalized", "synced")
                if durable and (pending or not barriers):
                    raise RuntimeError("Missing device barrier after finalization")
                if not durable and not pending:
                    raise RuntimeError("Expected unflushed NTFS growth")
                length = {"first": batch, "second": 2 * batch}.get(cut, len(payload))
                if operation == "append":
                    length += len(OLD)
                outcomes.append(inspect(image, "ntfs", operation, cut, "process",
                                        payload, final[:length]))
                rollback(image, pending)
                outcomes.append(inspect(image, "ntfs", operation, cut, "power", payload))
    return outcomes


def block_cuts(seed, image):
    # Stop after each successful low-level write in the two adapter calls.
    # Each trial gets a fresh copy; never count the preceding truncate.
    outcomes = []
    for operation in ("append", "replace"):
        for index in range(1, 257):
            cut = f"block-{index}"
            subprocess.run(["cp", "--sparse=always", seed, image], check=True)
            trace = probe(image, "ntfs", operation, cut, 77)
            if trace is None:
                if index == 1:
                    raise RuntimeError("NTFS emitted no writes")
                break
            outcomes.append(inspect(image, "ntfs", operation, cut, "process"))
        else:
            raise RuntimeError("Unexpected NTFS write count")
    return outcomes


def run(directory, fs, mode):
    seed = directory / "seed"
    image = directory / "trial"
    with seed.open("xb") as f:
        f.truncate(128 << 20)
    subprocess.run([*FORMATS[fs][0], seed], check=True, stdout=subprocess.DEVNULL, timeout=30)
    probe(seed, fs, "seed", "-")
    if check(seed, fs) or probe(seed, fs, "read", "/probe.bin") != OLD:
        raise RuntimeError(f"{fs} invalid baseline")
    if mode == "blocks":
        return block_cuts(seed, image)
    if mode == "batches":
        return batch_cuts(seed, image)
    outcomes = []
    for operation in ("append", "replace", "overwrite"):
        if mode == "growth" and operation == "overwrite":
            continue
        cuts = ["partial", "written", "sync-write", "synced"]
        if operation == "replace":
            cuts.insert(0, "truncated")
        elif operation == "overwrite":
            cuts = ["partial", "written", "finalized", "synced"]
        if mode == "growth":
            cuts = ["partial", "written", "synced"]
        for cut in cuts:
            subprocess.run(["cp", "--sparse=always", seed, image], check=True)
            trace = probe(image, fs, operation, cut, 77)
            pending, barriers = uncommitted(trace)
            if cut == "synced" and (pending or not barriers):
                raise RuntimeError("No final device barrier")
            outcomes.append(inspect(image, fs, operation, cut, "process"))
            if mode == "growth":
                continue
            if len(pending) > 1:
                # Also retain a prefix of unflushed requests. Losing everything
                # can hide inconsistencies between metadata and file data.
                rollback(image, [pending.pop()])
                outcomes.append(inspect(image, fs, operation, cut, "last"))
            rollback(image, pending)
            outcomes.append(inspect(image, fs, operation, cut, "power"))
            image.unlink()
    print(f"{fs}: {len(outcomes)} snapshots, {outcomes.count('ISSUE')} issues, "
          f"{outcomes.count('EXPOSED')} interrupted contents")
    return outcomes


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probe")
    scopes = parser.add_mutually_exclusive_group()
    scopes.add_argument("--ntfs-blocks", dest="mode", action="store_const", const="blocks")
    scopes.add_argument("--ntfs-growth", dest="mode", action="store_const", const="growth")
    scopes.add_argument("--ntfs-batches", dest="mode", action="store_const", const="batches")
    args = parser.parse_args()
    results = []
    if not shutil.which("ntfscat"):
        sys.exit("Missing ntfscat")
    for name, commands in FORMATS.items():
        if args.mode and name != "ntfs":
            continue
        for cmd in commands:
            if not shutil.which(cmd[0]):
                sys.exit(f"Missing {cmd[0]}")
        with tempfile.TemporaryDirectory(prefix="bld-crash-") as tmp:
            results.extend(run(Path(tmp), name, args.mode))
    print(f"{len(results)} snapshots, {results.count('ISSUE')} issues, "
          f"{results.count('EXPOSED')} interrupted contents")
    if "ISSUE" in results:
        sys.exit(1)
