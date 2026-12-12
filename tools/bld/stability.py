"""Descriptive within-build diagnostics. Never pool different test conditions."""

from statistics import median

from .client import CliError
from .comparison import check_storage_groups, condition_notes, index_experiment
from .report import _TESTS, _label, _rate, apk_digest, partition_note


def _effective(rows):
    work = "operations" if "operations" in rows[0] else "bytes"
    return _rate({k: sum(row[k] for row in rows) for k in (work, "elapsed_ns")})


def _diagnostics(group, key):
    if key == "stretch":
        warm = [v / 1000 for v in group["warmup_us"]]
        samples = [v / 1000 for v in group["samples_us"]]
        aggregate = median
        value = float
    else:
        rounds = group["result"]["rounds"]
        warm = [r["measurements"][key] for r in rounds if r["warmup"]]
        samples = [r["measurements"][key] for r in rounds if not r["warmup"]]
        aggregate = _effective
        value = _rate
    rate = aggregate(samples)
    half = len(samples) // 2
    return {
        "value": rate,
        "warm": [value(row) / rate - 1 for row in warm],
        "first": value(samples[0]) / aggregate(samples[1:]) - 1 if half else None,
        "drift": aggregate(samples[-half:]) / aggregate(samples[:half]) - 1 if half else None,
        "prefix": aggregate(samples[:half]) / rate - 1 if half else None,
    }


def _percent(value):
    return "—" if value is None else f"{value:+.1%}"


def _table(lines, groups, key, label):
    rows = [_diagnostics(group, key) for group in groups]
    values = [row["value"] for row in rows]
    center = median(values)
    spread = (max(values) - min(values)) / center
    mad = median(abs(v - center) for v in values) / center
    lines.extend([f"### {label}", "",
                  f"批次中位数 {center:.2f}，范围 {min(values):.2f}–{max(values):.2f}，"
                  f"相对极差 {spread:.1%}，相对 MAD {mad:.1%}。", "",
                  "| 批次 | 成绩 | 各预热轮相对正式成绩 | 首轮相对其余轮 | 后半相对前半 | 前半相对全程 |",
                  "| ---: | ---: | --- | ---: | ---: | ---: |"])
    for i, row in enumerate(rows, 1):
        warm = "、".join(map(_percent, row["warm"])) or "—"
        lines.append(f"| {i} | {row['value']:.2f} | {warm} | {_percent(row['first'])} | "
                     f"{_percent(row['drift'])} | {_percent(row['prefix'])} |")
    lines.append("")


def stability(data):
    """Analyze a single validated schema 3 run, keeping warmup outside all scores."""
    signature, index = index_experiment(data)
    build, batches, profile, warmup, samples, crypto = signature[:6]
    if batches < 2:
        raise CliError("波动分析至少需要两批测试，请使用 --batches 3 或更多批次")
    meta = data["metadata"]
    digest = apk_digest(meta)
    lines = ["# 同版本性能波动", "",
             f"{build} · {profile} · {batches} 批 · 预热 {warmup} 轮 · 正式 {samples} 轮",
             "", f"APK 指纹 `{digest or '未知'}`", ""]
    if not crypto:
        lines.extend([f"读取窗口 {signature[-2]} · 基础种子 {signature[-1]} · {'读写' if signature[7] else '只读'} · "
                      f"{'每组清理页缓存' if signature[8] else '保留页缓存'}", ""])
        if signature[-2] == "rotate":
            lines.extend(["各批次按计划轮换，已核对同卷同条件的顺序读与随机读窗口互不重叠。"
                          "其他任务仍可能访问这些区域。", ""])
        else:
            lines.extend(["已核对同卷、同模式、同加速条件下各批次的读窗口偏移序列一致。"
                          "后续批次可能复用已缓存的数据，不能据此区分介质速度和缓存收益。", ""])
    lines.extend(condition_notes(data))
    if batches < 3:
        lines.append("- 少于三批，仅供初步观察。")
    if samples < 4:
        lines.append("- 正式轮数少于四轮，分段结果受单轮影响较大。")
    lines.extend(["", "存储速率按总工作量除以总耗时计算，密钥拉伸取耗时中位数。预热不计入成绩。"
                  "相对极差为批次最大值与最小值之差除以中位数。相对 MAD 为绝对偏差的中位数除以批次中位数。", "",
                  "表中“A 相对 B”按 A/B − 1 计算。首轮指第一轮正式采样。前后半取相同轮数，"
                  "奇数轮时跳过中间一轮，全程仍包含该轮。缺少数据用破折号表示。"
                  "连续批次可能相关，这些结果无法单独证明预热充分或确定回归阈值。", ""])
    numbers = {}
    for key, by_batch in index.items():
        groups = [by_batch[i] for i in range(1, batches + 1)]
        if crypto:
            lines.extend([f"## {'硬件' if key else '软件'} SHA-256 · {signature[-1]:,} 次迭代", ""])
            _table(lines, groups, "stretch", "密钥拉伸 (ms)")
            continue
        guid, mode, (aes, sha) = key
        volume = groups[0]["volume"]
        number = numbers.setdefault(guid, len(numbers) + 1)
        lines.extend([f"## {number} · {_label(volume)} · {'Root' if mode == 'root' else '免 Root'}"
                      f" · AES {'开' if aes else '关'} · SHA-256 {'开' if sha else '关'}", ""])
        missing = check_storage_groups(groups, signature[-2])
        recovered = [str(g["batch"]) for g in groups if g.get("recovered")]
        if recovered:
            lines.extend([f"第 {'、'.join(recovered)} 批为续测时补导出，分区读取计数不可用。", ""])
        if any(g.get("partition_io") is not None for g in groups):
            lines.extend(["| 批次 | 种子 | 分区读 (MiB) | 读请求 | 累计读耗时 (ms) |",
                          "| ---: | ---: | ---: | ---: | ---: |"])
            for group in groups:
                stats = group.get("partition_io")
                cells = (f"{stats['read_bytes'] / 2**20:.2f} | {stats['read_ios']} | {stats['read_ms']}"
                         if stats else "— | — | —")
                lines.append(f"| {group['batch']} | {group['result']['seed']} | {cells} |")
            lines.extend(["", "分区计数包含预热、预读、并发访问及可能的校验读取。", ""])
            for group in groups:
                note = partition_note(group)
                if note:
                    lines.extend([f"**第 {group['batch']} 批**　{note}", ""])
        if missing:
            lines.extend(["部分卷信息未知，需人工核对 " + "、".join(sorted(missing)) + "。", ""])
        for metric, title in _TESTS.items():
            if metric in groups[0]["result"]["summary"]["measurements"]:
                _table(lines, groups, metric, title)
    return "\n".join(lines)
