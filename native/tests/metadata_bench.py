"""Metadata-only workload for the native benchmark build and runner."""

import csv
import io
import statistics


BLOCKS = (4096, 16384)
COPIES = (1, 2, 3, 0)  # zero means all CRCs are invalid


def write_images(path):
    """Compile the same deterministic synthetic inputs into the test program."""
    from metadata_cases import benchmark_image

    entries = []
    with path.open("w", encoding="ascii") as out:
        for size in BLOCKS:
            for copy in COPIES:
                data = benchmark_image(size, copy)
                symbol = f"image_{size}_{copy}"
                out.write(f"static const uint8_t {symbol}[{len(data)}] = {{\n")
                # Sparse initializers avoid emitting padding for the volume gaps.
                for i, value in enumerate(data):
                    if value:
                        out.write(f"    [{i}] = {value},\n")
                out.write("};\n")
                entries.append(f"    {{ {symbol}, sizeof({symbol}), {size}, {copy} }},")
        out.write("static const struct { const uint8_t *data; size_t length, block; "
                  "unsigned copy; } images[] = {\n" + "\n".join(entries) + "\n};\n")


def summarize(text, order):
    rows = list(csv.DictReader(io.StringIO(text)))
    cases = [(size, copy) for size in BLOCKS for copy in COPIES]
    if order == "reverse":
        cases.reverse()
    if len(rows) != len(cases) * 13:
        raise ValueError("Incomplete or duplicated metadata measurements")
    results = []
    for index, (size, copy) in enumerate(cases):
        times = []
        for i, row in enumerate(rows[index * 13:(index + 1) * 13]):
            expected = (size, copy, i, int(i < 3), 1024)
            actual = tuple(int(row[k]) for k in ("block_bytes", "valid_copy", "round",
                                                  "warmup", "iterations"))
            ns = int(row["elapsed_ns"])
            if actual != expected or ns <= 0:
                raise ValueError(f"Invalid metadata measurement: {row}")
            if i >= 3:
                times.append(ns / 1024 / 1000)
        results.append(dict(block_bytes=size, valid_copy=copy, mean_us=statistics.mean(times),
                            median_us=statistics.median(times)))
    return sorted(results, key=cases_key)


def cases_key(item):
    return item["block_bytes"], COPIES.index(item["valid_copy"])


def report(meta):
    lines = [
        "# Native metadata parsing v1", "",
        f"{meta['soc']} · Android {meta['android']} · CPU {meta['cpu']}",
        f"Binary SHA-256: {meta['sha256']}", "",
        "Microseconds per parse including context initialization, CRC, result checks and cleanup.",
        "Three warmups and ten measured rounds of 1024 parses each. Each batch shows its mean.",
        "Range is (max − min) / median across batches. No disk I/O or key recovery.", "",
        "| Bytes | First valid copy | B1 | B2 | B3 | Median | Range |",
        "| ---: | --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for case in zip(*meta["batches"]):
        times = [c["mean_us"] for c in case]
        median = statistics.median(times)
        spread = (max(times) - min(times)) / median
        cells = " | ".join(f"{t:.3f}" for t in times)
        lines.append(f"| {case[0]['block_bytes']} | {case[0]['valid_copy'] or 'none'} | "
                     f"{cells} | {median:.3f} | {spread:.1%} |")
    return "\n".join(lines) + "\n"


def schedule():
    """Repeat the three-batch baseline with the opposite implementation first."""
    for pair in range(1, 7):
        order = "reverse" if pair in (2, 5) else "forward"
        for impl in (("c", "rust") if pair % 2 else ("rust", "c")):
            yield pair, order, impl


def comparison(meta):
    runs = meta["runs"]
    if [(r["batch"], r["backend"], r["implementation"]) for r in runs] != list(schedule()):
        raise ValueError("Incomplete or reordered comparison")
    lines = [
        "# ARM64 metadata comparison", "",
        f"{meta['soc']} · Android {meta['android']} · CPU {meta['cpu']}",
        f"C SHA-256: {meta['sha256']}", f"Rust SHA-256: {meta['rust_sha256']}", "",
        "Median of six batch means in microseconds per parse. Negative delta favors Rust.",
        "Range is (max − min) / median. Each pair alternates which binary runs first.", "",
        "| Bytes | Copy | C | Rust | Rust / C − 1 | C range | Rust range |",
        "| ---: | --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for index, (size, copy) in enumerate((s, c) for s in BLOCKS for c in COPIES):
        def stats(impl):
            samples = [run["cases"][index]["mean_us"] for run in runs if run["implementation"] == impl]
            med = statistics.median(samples)
            return med, (max(samples) - min(samples)) / med
        c, cs = stats("c")
        rust, rs = stats("rust")
        lines.append(f"| {size} | {copy or 'none'} | {c:.3f} | {rust:.3f} | "
                     f"{rust/c-1:+.2%} | {cs:.1%} | {rs:.1%} |")
    return "\n".join(lines) + "\n"
