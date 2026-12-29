"""Replay process exits and partial or complete loss of unsynced writes."""
import argparse
from contextlib import ExitStack
import errno
import hashlib
import io
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
from ntfs_fixture import CLUSTER, RECORD, NtfsFixture, unexpected_tail

FORMATS = {
    "fat32": (["mkfs.fat", "-F", "32"], ["fsck.fat", "-n"]),
    "exfat": (["mkfs.exfat"], ["fsck.exfat", "-n"]),
    "ntfs": (["mkntfs", "-Q", "-F", "-s", "512"], ["ntfsfix", "-n"]),
}
OLD = b"A" * 8192
NEW = b"B" * 4096 + b"C" * 61441


def probe(image, fs, operation, arg, expected=0, allow_read_error=False, batch=None):
    with ExitStack() as stack:
        f = stack.enter_context(image.open("rb" if operation in ("read", "space", "absent") else "r+b"))
        fd = f.fileno()
        fds = (fd,)
        env = None
        if args.undo:
            log = stack.enter_context(image.with_suffix(".undo").open("r+b"))
            fds += (log.fileno(),)
            env = dict(os.environ, BLD_TEST_JOURNAL_FD=str(log.fileno()))
        command = [args.probe, str(fd), fs, operation, arg]
        if batch is not None:
            command.append(str(batch))
        result = subprocess.run(command,
                                pass_fds=fds, env=env, capture_output=True, timeout=30)
    if (arg.startswith("block-") or operation == "fault") and result.returncode == 78:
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


def inspect(image, fs, operation, cut, model, payload=NEW, acknowledged=None, prior=None,
            fixture=None):
    guard = probe(image, fs, "read", "/guard.bin")
    data = probe(image, fs, "read", "/probe.bin", allow_read_error=True)
    if guard != b"G" * 4096:
        raise RuntimeError("Unrelated guard file changed")
    final = (OLD if operation == "append" else b"") + payload
    if operation == "overwrite":
        final = NEW[:5121]
    problem = check(image, fs)
    if fixture:
        findings = fixture.check(image) + unexpected_tail(data, final)
        if findings:
            problem += "NTFS consistency: " + " ".join(findings) + "\n"
    if data is None:
        state = "unreadable"
        problem += "Adapter could not read probe.bin\n"
        if fs == "ntfs":
            # ntfscat may return zero even after a partial read. Keep stderr too.
            out = subprocess.run(["ntfscat", image, "/probe.bin"], capture_output=True, timeout=30)
            problem += f"ntfscat bytes={len(out.stdout)}: {out.stderr.decode(errors='replace')}"
            if prior:
                status = "intact" if out.stdout.startswith(prior) else "missing or changed"
                problem += f"\nPreviously acknowledged prefix: {status}\n"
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
    if prior is not None and data is not None and not data.startswith(prior):
        problem += "In-flight write damaged a previously acknowledged prefix\n"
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


def batch_cuts(seed, image, fixture, errors=False):
    outcomes = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        payload = batch_payload(batch)
        print(f"NTFS batch={batch} bytes", flush=True)
        for operation in ("append", "replace", "saf"):
            final = (OLD if operation == "append" else b"") + payload
            cuts = ["first", "second", "tail", "synced"]
            if operation == "saf":
                cuts.insert(-1, "finalized")
            if errors:
                cuts = ["data-error"]
            for cut in cuts:
                subprocess.run(["cp", "--sparse=always", seed, image], check=True)
                trace = probe(image, "ntfs", operation, cut, 77, batch=batch)
                pending, barriers = uncommitted(trace)
                durable = cut in ("finalized", "synced", "data-error")
                if durable and (pending or not barriers):
                    raise RuntimeError("Missing device barrier after finalization")
                if not durable and not pending:
                    raise RuntimeError("Expected unflushed NTFS growth")
                length = {"first": batch, "data-error": batch, "second": 2 * batch}.get(cut, len(payload))
                if operation == "append":
                    length += len(OLD)
                outcomes.append(inspect(image, "ntfs", operation, cut, "process",
                                        payload, final[:length], fixture=fixture))
                if errors:
                    continue
                rollback(image, pending)
                outcomes.append(inspect(image, "ntfs", operation, cut, "power", payload,
                                        fixture=fixture))
    return outcomes


def numbered_cuts(seed, image, operation, stage=None, batch=None):
    # Each trial starts from a fresh copy. Stop at the first absent write.
    for index in range(1, 257):
        cut = f"block-{index}" if stage is None else f"block-{stage}-{index}"
        subprocess.run(["cp", "--sparse=always", seed, image], check=True)
        if probe(image, "ntfs", operation, cut, 77, batch=batch) is None:
            if index == 1:
                raise RuntimeError(f"No writes at {operation} {cut}")
            return
        yield cut
    raise RuntimeError("Unexpected NTFS write count")


def rollback_cases(seed, image, fixture):
    """A stopped append must roll back exactly its unfinished request on remount."""
    results = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        payload = batch_payload(batch)
        for stage in range(3):
            prior = OLD + payload[:stage * batch]
            for cut in numbered_cuts(seed, image, "append", stage, batch):
                probe(image, "ntfs", "remount", "-")
                problems = fixture.check(image)
                if probe(image, "ntfs", "read", "/probe.bin", allow_read_error=True) != prior:
                    problems.append("prefix")
                if probe(image, "ntfs", "read", "/guard.bin") != b"G" * 4096:
                    problems.append("guard")
                if check(image, "ntfs"):
                    problems.append("ntfsfix")
                result = "ISSUE" if problems else "ok"
                print(f"rollback KiB={batch >> 10} {cut} result={result} {','.join(problems)}",
                      flush=True)
                results.append(result)
    return results


def undo_restarts(seed, image, fixture):
    """Only the private probe recognizes these journal-specific checkpoints."""
    def digest():
        with image.open("rb") as f:
            h = hashlib.sha256()
            for chunk in iter(lambda: f.read(1 << 20), b""):
                h.update(chunk)
            return h.digest()

    log = image.with_suffix(".undo")
    results = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        for phase in ("before-write", "before-commit", "after-commit",
                      "during-undo", "truncated", "corrupt", "wrong-image"):
            shutil.copyfile(seed, image)
            cut = phase if phase in ("before-write", "after-commit") else "before-commit"
            probe(image, "ntfs", "append", cut, 77, batch=batch)
            saved = log.read_bytes()
            if bool(saved) == (phase == "after-commit"):
                raise RuntimeError(f"Unexpected journal at {phase}")
            if phase == "during-undo":
                for _ in range(2):
                    probe(image, "ntfs", "remount", phase, 77)
                    if log.read_bytes() != saved:
                        raise RuntimeError("Interrupted recovery discarded undo records")
            if phase in ("truncated", "corrupt", "wrong-image"):
                original = image.with_suffix(".original")
                if phase == "wrong-image":
                    image.rename(original)
                    shutil.copyfile(seed, image)
                elif phase == "truncated":
                    log.write_bytes(saved[:-1])
                else:
                    log.write_bytes(saved[:-1] + bytes([saved[-1] ^ 1]))
                before = digest(), log.read_bytes()
                probe(image, "ntfs", "remount", "-", 79)
                if before != (digest(), log.read_bytes()):
                    raise RuntimeError("Rejected recovery changed the image or journal")
                if phase == "wrong-image":
                    original.replace(image)
                else:
                    log.write_bytes(saved)
            probe(image, "ntfs", "remount", "-")
            expected = OLD + (batch_payload(batch)[:batch] if phase == "after-commit" else b"")
            if (log.stat().st_size or fixture.check(image) or check(image, "ntfs")
                    or probe(image, "ntfs", "read", "/probe.bin") != expected
                    or probe(image, "ntfs", "read", "/guard.bin") != b"G" * 4096):
                raise RuntimeError(f"Failed to restore {batch} {phase}")
            print(f"restart KiB={batch >> 10} {phase} result=ok", flush=True)
            results.append("ok")
    return results


def metadata_limits(seed, image, fixture):
    def journal_regions():
        # Independent check against the original on-image bytes. No user
        # payload or padding beyond recorded metadata may appear in the log.
        with image.open("rb") as f:
            return [(offset, os.pread(f.fileno(), length, offset))
                    for offset, length in ((fixture.bitmap, CLUSTER), (fixture.target, RECORD),
                                           (fixture.index, CLUSTER))]

    def verify_log(regions):
        data = image.with_suffix(".undo").read_bytes()
        header = struct.Struct("=QQQQII")
        pos = 8
        mode = os.environ.get("BLD_TEST_BITMAP_RANGES")
        if mode in ("1", "2"):
            if mode == "2" and not fragmented:
                if data:
                    raise RuntimeError("ENOSPC during collection published a journal")
                return
            (base, bitmap), *regions = regions
            seen = set()
            start = pos + sum(header.size + len(old) for _, old in regions)
            while start < len(data):
                _, _, off, size, _, _ = header.unpack_from(data, start)
                index = off - base
                if (index in seen or index % 512 or size != 512 or
                        not 0 <= index <= len(bitmap) - size):
                    raise RuntimeError("Invalid bitmap sector")
                seen.add(index)
                regions.append((off, bitmap[index:index+size]))
                start += header.size + size
            if fragmented and not seen:
                raise RuntimeError("Missing allocation preimages")
        for offset, original in regions:
            _, _, start, size, _, _ = header.unpack_from(data, pos)
            pos += header.size
            if (start, size, data[pos:pos+size]) != (offset, len(original), original):
                raise RuntimeError("Journal does not match original metadata")
            pos += size
        if pos != len(data) or struct.unpack_from("=Q", data)[0] != pos:
            raise RuntimeError("Unexpected metadata journal length")

    def free():
        return int(probe(image, "ntfs", "space", "-"))

    def verify(layout, expected, available):
        if (layout.check(image) or check(image, "ntfs") or free() != available or
                probe(image, "ntfs", "read", "/probe.bin") != expected or
                probe(image, "ntfs", "read", "/guard.bin") != b"G" * CLUSTER):
            raise RuntimeError("Metadata journal boundary check failed")

    results = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        payload = batch_payload(batch)
        shutil.copyfile(seed, image)
        probe(image, "ntfs", "append", "clean", batch=batch)
        available = free()
        for mode, status in (("unaligned", 81), ("overlap", 82)):
            probe(image, "ntfs", "boundary", mode, status, batch=batch)
            probe(image, "ntfs", "remount", "-")
            verify(fixture, OLD + payload, available)
            print(f"limits KiB={batch >> 10} {mode} rejected ok", flush=True)
            results.append("ok")

        for fragmented in (False, True):
            shutil.copyfile(seed, image)
            if fragmented:
                # Leave one half-batch hole, a live cluster, then a full filler
                # file and another half-batch of free space at the other end.
                probe(image, "ntfs", "gap", "create", batch=batch)
            spare = batch // 2 if fragmented else batch - CLUSTER
            probe(image, "ntfs", "fill", str(free() - spare))
            if fragmented:
                probe(image, "ntfs", "gap", "remove")
            layout = NtfsFixture(image)
            if layout.journal_layout() != fixture.journal_layout():
                raise RuntimeError("Unexpected fixture relocation")
            available = batch if fragmented else spare
            verify(layout, OLD, available)
            with image.open("rb") as f:
                before = layout.allocated(f)
            regions = journal_regions()
            probe(image, "ntfs", "append", "before-commit", 77 if fragmented else 80, batch=batch)
            verify_log(regions)
            probe(image, "ntfs", "remount", "-")
            verify(layout, OLD, available)
            if fragmented:
                probe(image, "ntfs", "append", "first", 77, batch=batch)
                probe(image, "ntfs", "remount", "-")
                verify(layout, OLD + payload[:batch], 0)
                with image.open("rb") as f:
                    added = layout.allocated(f) - before
                if (len(added) != batch // CLUSTER or max(added) - min(added) + 1 == len(added)
                        or probe(image, "ntfs", "read", "/pin.bin") != b"P" * CLUSTER):
                    raise RuntimeError("Expected disjoint allocations and intact pin")
            print(f"limits KiB={batch >> 10} {'fragmented' if fragmented else 'ENOSPC'} ok", flush=True)
            results.append("ok")
    return results


def batch_block_cuts(seed, image, fixture):
    # Unlike batch_cuts, these exits can land inside a metadata update. Keep
    # this diagnostic separate from the passing acknowledgement regression.
    batch = 4 << 20
    payload = batch_payload(batch)
    outcomes = []
    for operation in ("append", "replace", "saf"):
        for stage in range(3):
            prior = (OLD if operation == "append" else b"") + payload[:stage * batch]
            for cut in numbered_cuts(seed, image, operation, stage, batch):
                outcomes.append(inspect(image, "ntfs", operation, cut, "process",
                                        payload, prior=prior, fixture=fixture))
    return outcomes


def block_cuts(seed, image, fixture):
    # Stop after each successful low-level write in the two adapter calls.
    # Each trial gets a fresh copy; never count the preceding truncate.
    outcomes = []
    for operation in ("append", "replace"):
        for cut in numbered_cuts(seed, image, operation):
            outcomes.append(inspect(image, "ntfs", operation, cut, "process", fixture=fixture))
    return outcomes


def reclaim_cycles(seed, image, fixture):
    """Repeat on the same volume. Only the first round starts from a clean copy."""
    def allocated():
        with image.open("rb") as f:
            return fixture.allocated(f)

    def free():
        return int(probe(image, "ntfs", "space", "-"))

    results = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        for phase, cut in (("synced", "synced"), ("returned", "first"),
                           ("bitmap", f"cluster-{fixture.bitmap // CLUSTER}"),
                           ("index", f"cluster-{fixture.index // CLUSTER}")):
            shutil.copyfile(seed, image)
            start_free = free()
            start_count = len(allocated())
            previous = set()
            # Finish with a fully synced append and clean unmount on the same
            # image, so a successful write has a chance to reclaim old space.
            for cycle in range(1, 7):
                recovery = cycle == 6
                if probe(image, "ntfs", "read", "/probe.bin") != OLD:
                    raise RuntimeError("Incorrect target before append")
                before = allocated()
                if recovery:
                    probe(image, "ntfs", "append", "clean", batch=batch)
                    if probe(image, "ntfs", "read", "/probe.bin") != OLD + batch_payload(batch):
                        raise RuntimeError("Clean append after repeated exits lost data")
                else:
                    probe(image, "ntfs", "append", cut, 77, batch=batch)
                after = allocated()
                probe(image, "ntfs", "remount", "-")
                remounted = allocated()
                probe(image, "ntfs", "delete", "-")
                probe(image, "ntfs", "absent", "-")
                deleted = allocated()
                if not fixture.fixed <= deleted:
                    raise RuntimeError("Deletion released unrelated clusters")
                probe(image, "ntfs", "recreate", "-")
                probe(image, "ntfs", "remount", "-")
                restored = allocated()
                lost = start_free - free()
                if lost != (len(restored) - start_count) * CLUSTER:
                    raise RuntimeError("Reported free space disagrees with the volume bitmap")
                if probe(image, "ntfs", "read", "/guard.bin") != b"G" * 4096:
                    raise RuntimeError("Unrelated guard file changed")
                if probe(image, "ntfs", "read", "/probe.bin") != OLD:
                    raise RuntimeError("Target recreation failed")
                residual = deleted - fixture.fixed
                if lost != len(residual) * CLUSTER:
                    raise RuntimeError("Recreation changed the residual allocation count")
                new = residual - previous
                if not new <= after - before or not new <= remounted:
                    raise RuntimeError("Residual clusters cannot be attributed to this append")
                if recovery and new:
                    raise RuntimeError("Clean append left new unreferenced clusters")
                outcome = "ISSUE" if residual else "ok"
                step = "clean" if recovery else str(cycle)
                print(f"reclaim KiB={batch >> 10} phase={phase} cycle={step} "
                      f"added={len(after - before)} after_mount={len(remounted - before)} "
                      f"retained={len(previous & residual)} new={len(new)} "
                      f"after_delete={len(residual)} lost_bytes={lost} result={outcome}", flush=True)
                previous = residual
                if residual and phase in ("synced", "returned"):
                    raise RuntimeError("Clean growth control leaked space")
                results.append(outcome)
    return results


def persistent_cases(seed, image, fixture):
    outcomes = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        expected = OLD + b"B" * batch + b"C" * batch
        for mode in ("sync", "switch", "same", "unmount", "offline", "barrier"):
            shutil.copyfile(seed, image)
            raw = probe(image, "ntfs", "persistent", f"{mode}:{fixture.index}", batch=batch)
            write, *steps, unmount, denied, repaired = map(int, raw.split())
            problems = []
            if write != -errno.EIO:
                problems.append("write-status")
            for i in range(3):
                rc, hits = steps[2*i:2*i+2]
                if rc != -errno.EIO or not hits:
                    problems.append(f"retry-{i+1}")
            if mode in ("sync", "switch", "same"):
                rc, restored, barriers = steps[6:]
                if rc or not restored or not barriers:
                    problems.append("sync-recovery")
            metadata = fixture.check(image)
            if mode == "offline":
                # A terminal unmount cannot repair a block still refusing writes.
                if unmount >= 0 or not denied or repaired:
                    problems.append("unmount-status")
                if metadata != [f"index-size={len(OLD)+batch}/{len(expected)}"]:
                    problems.append("unexpected-offline-state")
            else:
                if (unmount >= 0 if mode == "barrier" else unmount != 0) or not repaired:
                    problems.append("unmount-recovery")
                problems.extend(metadata)
            if check(image, "ntfs"):
                problems.append("ntfsfix")
            for path, content in (("/guard.bin", b"G" * 4096), ("/probe.bin", expected)):
                if probe(image, "ntfs", "read", path, allow_read_error=True) != content:
                    problems.append(path)
            outcome = "ISSUE" if problems else "ok"
            print(f"persistent KiB={batch >> 10} {mode} write={write} steps={steps} "
                  f"unmount={unmount} denied={denied} repaired={repaired} "
                  f"result={outcome} {','.join(problems) or '-'}", flush=True)
            outcomes.append(outcome)
    return outcomes


def fault_cases(seed, image, fixture):
    def inspect(prefix, final, require_full):
        problems = fixture.check(image)
        if check(image, "ntfs"):
            problems.append("ntfsfix")
        if probe(image, "ntfs", "read", "/guard.bin") != b"G" * 4096:
            problems.append("guard")
        content = probe(image, "ntfs", "read", "/probe.bin", allow_read_error=True)
        if content == final:
            state = "full"
        elif content == prefix:
            state = "prefix"
        else:
            state = "unreadable" if content is None else f"unexpected-{len(content)}"
        if state != "full" and (require_full or state != "prefix"):
            problems.append("content")
        return state, problems

    outcomes = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        prefix = OLD + b"B" * batch
        final = prefix + batch_payload(batch)[batch:2 * batch]
        for kind, target in (("short", None), ("sync", None), ("bitmap", fixture.bitmap),
                             ("index", fixture.index), ("mft", fixture.target)):
            for nth in range(1, 33):
                shutil.copyfile(seed, image)
                span = RECORD if kind == "mft" else CLUSTER
                arg = kind if target is None else f"{target}:{span}:{nth}"
                result = probe(image, "ntfs", "fault", arg, batch=batch)
                if result is None:
                    if target is None or nth == 1:
                        raise RuntimeError(f"Missing injection point: {kind}")
                    break
                n, sync, retry, barriers = map(int, result.split())
                state, problems = inspect(prefix, final, n == batch)
                if retry or not barriers:
                    problems.append("no-successful-sync")
                if kind == "sync":
                    if n != batch or sync >= 0:
                        problems.append("sync-status")
                elif kind == "short":
                    if n != batch or sync:
                        problems.append("short-not-completed")
                elif kind == "index" and (n != -errno.EIO or sync or state != "full"):
                    problems.append("index-error-not-reported-or-recovered")
                elif n == batch and not sync:
                    problems.append("metadata-error-not-reported")
                if problems:
                    probe(image, "ntfs", "remount", "-")
                    _, reopened = inspect(prefix, final, n == batch)
                    problems.extend("remount-" + item for item in reopened)
                if n != batch or problems:
                    replay = probe(image, "ntfs", "fault", "replay", batch=batch)
                    written, rc, _, count = map(int, replay.split())
                    if written != batch or rc or not count:
                        problems.append("rewrite-status")
                    _, after = inspect(prefix, final, True)
                    problems.extend("rewrite-" + item for item in after)
                outcome = "ISSUE" if problems else "ok"
                print(f"fault KiB={batch >> 10} {kind}-{nth} write={n} sync={sync} "
                      f"retry={retry if sync else '-'} state={state} result={outcome} "
                      f"{','.join(problems) or '-'}", flush=True)
                outcomes.append(outcome)
                if target is None:
                    break
            else:
                raise RuntimeError(f"Too many {kind} writes")
    return outcomes


def capacity_cases(seed, image, original):
    """Leave a precise number of real free clusters for the second append."""
    def free():
        return int(probe(image, "ntfs", "space", "-"))

    def verify(fixture, expected, available):
        actual = free()
        if actual != available:
            raise RuntimeError(f"Expected {available} free bytes, got {actual}")
        if probe(image, "ntfs", "read", "/guard.bin") != b"G" * 4096:
            raise RuntimeError("Guard file changed")
        if probe(image, "ntfs", "read", "/probe.bin") != expected:
            raise RuntimeError("Target differs from acknowledged bytes")
        problems = fixture.check(image)
        report = check(image, "ntfs")
        if report:
            problems.append(report)
        if problems:
            raise RuntimeError(f"Invalid capacity trial metadata: {problems}")

    def verify_fill(length):
        with tempfile.TemporaryFile() as output:
            subprocess.run(["ntfscat", image, "/fill.bin"], stdout=output, timeout=30, check=True)
            if output.tell() != length:
                raise RuntimeError("Filler length changed")
            output.seek(0)
            while chunk := output.read(1 << 20):
                if chunk != b"F" * len(chunk):
                    raise RuntimeError("Filler content changed")

    outcomes = []
    for batch in (512 << 10, 2 << 20, 4 << 20):
        for spare in (0, batch - CLUSTER, batch, batch + CLUSTER):
            print(f"capacity KiB={batch >> 10} spare={spare}", flush=True)
            shutil.copyfile(seed, image)
            initial = free()
            fill_size = initial - batch - spare
            probe(image, "ntfs", "fill", str(fill_size))
            filled = NtfsFixture(image)
            verify(filled, OLD, batch + spare)
            first = probe(image, "ntfs", "capacity", "first", batch=batch)
            if int(first.split()[0]) != batch:
                raise RuntimeError(f"First append failed: {first!r}")
            prefix = OLD + b"B" * batch
            verify(filled, prefix, spare)
            result = probe(image, "ntfs", "capacity", "retry", batch=batch)
            attempts = [tuple(map(int, row.split())) for row in result.splitlines()]
            final = prefix + b"C" * batch
            if spare < batch:
                if len(attempts) != 3 or any(n >= 0 or err != errno.ENOSPC for n, err in attempts):
                    raise RuntimeError(f"Expected three ENOSPC failures: {attempts}")
                verify(filled, prefix, spare)
            else:
                if len(attempts) != 1 or attempts[0][0] != batch:
                    raise RuntimeError(f"Second append failed: {attempts}")
                verify(filled, final, spare - batch)
            verify_fill(fill_size)
            probe(image, "ntfs", "release", "-")
            if spare < batch:
                verify(original, prefix, initial - batch)
                result = probe(image, "ntfs", "capacity", "second", batch=batch)
                if int(result.split()[0]) != batch:
                    raise RuntimeError(f"Retry after freeing space failed: {result!r}")
            verify(original, final, initial - 2 * batch)
            print(f"attempts={attempts} result=ok", flush=True)
            outcomes.append("ok")
    return outcomes


def run(directory, fs, mode):
    seed = directory / "seed"
    image = directory / "trial"
    if args.undo:
        for path in (seed, image):
            path.with_suffix(".undo").touch(mode=0o600, exist_ok=False)
    with seed.open("xb") as f:
        if fs == "ntfs":
            # Quick format leaves free clusters untouched. Make stale reads visible.
            chunk = b"\xa5" * (1 << 20)
            for _ in range(128):
                f.write(chunk)
        else:
            f.truncate(128 << 20)
    subprocess.run([*FORMATS[fs][0], seed], check=True, stdout=subprocess.DEVNULL, timeout=30)
    probe(seed, fs, "seed", "-")
    if check(seed, fs) or probe(seed, fs, "read", "/probe.bin") != OLD:
        raise RuntimeError(f"{fs} invalid baseline")
    fixture = NtfsFixture(seed) if fs == "ntfs" else None
    if mode == "persistent":
        return persistent_cases(seed, image, fixture)
    if mode == "faults":
        return fault_cases(seed, image, fixture)
    if mode == "capacity":
        return capacity_cases(seed, image, fixture)
    if mode == "reclaim":
        return reclaim_cycles(seed, image, fixture)
    if mode == "rollback":
        return rollback_cases(seed, image, fixture)
    if mode == "restarts":
        return undo_restarts(seed, image, fixture)
    if mode == "limits":
        return metadata_limits(seed, image, fixture)
    if mode == "blocks":
        return block_cuts(seed, image, fixture)
    if mode in ("batches", "data-error"):
        return batch_cuts(seed, image, fixture, errors=mode == "data-error")
    if mode == "batch-blocks":
        return batch_block_cuts(seed, image, fixture)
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
            outcomes.append(inspect(image, fs, operation, cut, "process", fixture=fixture))
            if mode == "growth":
                continue
            if len(pending) > 1:
                # Also retain a prefix of unflushed requests. Losing everything
                # can hide inconsistencies between metadata and file data.
                rollback(image, [pending.pop()])
                outcomes.append(inspect(image, fs, operation, cut, "last", fixture=fixture))
            rollback(image, pending)
            outcomes.append(inspect(image, fs, operation, cut, "power", fixture=fixture))
            image.unlink()
    print(f"{fs}: {len(outcomes)} snapshots, {outcomes.count('ISSUE')} issues, "
          f"{outcomes.count('EXPOSED')} interrupted contents")
    return outcomes


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("probe")
    parser.add_argument("--undo", action="store_true", help="private NTFS undo probe only")
    scopes = parser.add_mutually_exclusive_group()
    scopes.add_argument("--ntfs-blocks", dest="mode", action="store_const", const="blocks")
    scopes.add_argument("--ntfs-growth", dest="mode", action="store_const", const="growth")
    scopes.add_argument("--ntfs-batches", dest="mode", action="store_const", const="batches")
    scopes.add_argument("--ntfs-batch-blocks", dest="mode", action="store_const", const="batch-blocks")
    scopes.add_argument("--ntfs-data-error", dest="mode", action="store_const", const="data-error")
    scopes.add_argument("--ntfs-reclaim", dest="mode", action="store_const", const="reclaim")
    scopes.add_argument("--ntfs-rollback", dest="mode", action="store_const", const="rollback")
    scopes.add_argument("--ntfs-restarts", dest="mode", action="store_const", const="restarts")
    scopes.add_argument("--ntfs-limits", dest="mode", action="store_const", const="limits")
    scopes.add_argument("--ntfs-capacity", dest="mode", action="store_const", const="capacity")
    scopes.add_argument("--ntfs-faults", dest="mode", action="store_const", const="faults")
    scopes.add_argument("--ntfs-persistent", dest="mode", action="store_const", const="persistent")
    args = parser.parse_args()
    if args.mode in ("restarts", "limits") and not args.undo:
        parser.error("journal checks require --undo")
    if args.undo and args.mode not in ("reclaim", "rollback", "restarts", "limits"):
        parser.error("unsupported journal test")
    results = []
    for tool in ("ntfscat", "ntfscluster", "ntfsinfo"):
        if not shutil.which(tool):
            sys.exit(f"Missing {tool}")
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
