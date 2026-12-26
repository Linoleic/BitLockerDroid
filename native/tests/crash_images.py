"""Replay process exits and partial or complete loss of unsynced writes."""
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


def probe(image, fs, operation, arg, expected=0, allow_read_error=False):
    with image.open("rb" if operation == "read" else "r+b") as f:
        fd = f.fileno()
        result = subprocess.run([sys.argv[1], str(fd), fs, operation, arg],
                                pass_fds=(fd,), capture_output=True, timeout=30)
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


def inspect(image, fs, operation, cut, model):
    guard = probe(image, fs, "read", "/guard.bin")
    data = probe(image, fs, "read", "/probe.bin", allow_read_error=True)
    if guard != b"G" * 4096:
        raise RuntimeError("Unrelated guard file changed")
    final = (OLD if operation == "append" else b"") + NEW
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


def run(directory, fs):
    seed = directory / "seed"
    image = directory / "trial"
    with seed.open("xb") as f:
        f.truncate(128 << 20)
    subprocess.run([*FORMATS[fs][0], seed], check=True, stdout=subprocess.DEVNULL, timeout=30)
    probe(seed, fs, "seed", "-")
    if check(seed, fs) or probe(seed, fs, "read", "/probe.bin") != OLD:
        raise RuntimeError(f"{fs} invalid baseline")
    outcomes = []
    for operation in ("append", "replace", "overwrite"):
        cuts = ["partial", "written", "sync-write", "synced"]
        if operation == "replace":
            cuts.insert(0, "truncated")
        elif operation == "overwrite":
            cuts = ["partial", "written", "finalized", "synced"]
        for cut in cuts:
            subprocess.run(["cp", "--sparse=always", seed, image], check=True)
            trace = probe(image, fs, operation, cut, 77)
            pending, barriers = uncommitted(trace)
            if cut == "synced" and (pending or not barriers):
                raise RuntimeError("No final device barrier")
            outcomes.append(inspect(image, fs, operation, cut, "process"))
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
    results = []
    if not shutil.which("ntfscat"):
        sys.exit("Missing ntfscat")
    for name, commands in FORMATS.items():
        for cmd in commands:
            if not shutil.which(cmd[0]):
                sys.exit(f"Missing {cmd[0]}")
        with tempfile.TemporaryDirectory(prefix="bld-crash-") as tmp:
            results.extend(run(Path(tmp), name))
    print(f"{len(results)} snapshots, {results.count('ISSUE')} issues, "
          f"{results.count('EXPOSED')} interrupted contents")
    if "ISSUE" in results:
        sys.exit(1)
