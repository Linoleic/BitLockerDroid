"""Compare two completed schema 3 experiments after validating their storage exports."""

from itertools import product
import re
from statistics import mean, median

from .benchmark import verify_rotation
from .client import CliError, PROFILE_ROUNDS
from .report import _TESTS, _label, _rate, apk_digest, partition_note, usb_link_speed


def _require(condition, reason):
    if not condition:
        raise CliError(f"无法比较：{reason}")


def index_experiment(data):
    meta = data["metadata"]
    app, settings = meta["app"], meta["settings"]
    _require(data["schema_version"] == 3 and data["state"] == "completed", "需要两份已完成的格式 3 报告")
    _require(app["benchmark_version"] == 2 and app["build_type"] in ("release", "debug"), "引擎或构建类型未知")
    batches = settings.get("batches", 1)
    _require(type(batches) is int and 1 <= batches <= 30, "批次数无效")
    profile = settings["profile"]
    warmup, samples = (default if settings[k] is None else settings[k]
                       for k, default in zip(("warmup", "samples"), PROFILE_ROUNDS[profile]))
    _require(type(warmup) is int and 0 <= warmup <= 8 and type(samples) is int and 1 <= samples <= 30,
             "轮数无效")
    crypto = settings["crypto_only"]
    _require(all(type(settings[k]) is bool for k in ("crypto_only", "compare_crypto", "write", "drop_page_cache")),
             "测试选项无效")
    _require(bool(data["groups"]) == (not crypto) and bool(data["crypto_microbenchmark"]) == crypto,
             "缺少测试组或混入了其他类型的测试")
    windows = settings.get("windows", "repeat")
    _require(windows in ("repeat", "rotate") and not (windows == "rotate" and
             (crypto or settings["drop_page_cache"])), "读取窗口策略无效")
    signature = (app["build_type"], batches, profile, warmup, samples, crypto, settings["compare_crypto"],
                 settings["write"], settings["drop_page_cache"], windows, settings["seed"])
    rows = data["crypto_microbenchmark"] if crypto else data["groups"]
    plan = meta.get("plan", {})
    _require(plan.get("groups", len(rows)) == len(rows), "实际组数与计划不一致")
    modes = {"root", "non-root"} if settings["mode"] == "both" else {
        app["mode"] if settings["mode"] == "auto" else settings["mode"]}
    indexed, volumes, switches = {}, set(), set()
    for group in rows:
        batch = group.get("batch", 1 if batches == 1 else None)
        _require(type(batch) is int and 1 <= batch <= batches, "批次编号无效")
        if crypto:
            key = group["hardware"]
            _require(type(key) is bool and type(group["rounds"]) is int and group["rounds"] > 0,
                     "密钥拉伸参数无效")
            for values, count in ((group["warmup_us"], warmup), (group["samples_us"], samples)):
                _require(isinstance(values, list) and len(values) == count and
                         all(type(t) is int and t > 0 for t in values), "密钥拉伸样本无效或不完整")
        else:
            verify_rotation(group["result"], settings, batch)
            guid = (group["volume"].get("guid") or "").casefold()
            _require(guid.strip(), "缺少稳定卷 GUID，不能按卷标推断配对")
            config = group["crypto"]
            pair = (config["aes_enabled"], config["sha2_enabled"])
            _require(all(type(v) is bool for v in pair) and group["mode"] in ("root", "non-root")
                     and group["mode"] == config["mode"], "访问模式或硬件加速状态未知")
            key = (guid, group["mode"], pair)
            volumes.add(guid)
            switches.add(pair)
        by_batch = indexed.setdefault(key, {})
        _require(batch not in by_batch, "同一条件在同一批次重复出现")
        by_batch[batch] = group
    _require(all(len(values) == batches for values in indexed.values()), "部分测试组缺少批次")
    if crypto:
        _require(indexed.keys() == {True, False} and len({g["rounds"] for g in rows}) == 1,
                 "硬件和软件密钥拉伸组不完整或迭代次数不同")
        signature += (rows[0]["rounds"],)
    else:
        _require(len(volumes) == plan.get("volume_count", len(volumes)) and set(plan.get("modes", modes)) == modes,
                 "实际卷数或模式与计划不一致")
        _require(switches == {(True, True), (False, False)} if settings["compare_crypto"] else len(switches) == 1,
                 "硬件加速条件不完整或发生变化")
        _require(indexed.keys() == set(product(volumes, modes, switches)), "卷、模式或加速条件缺失")
    return signature, indexed


def _metrics(group):
    if "samples_us" in group:
        values = group["samples_us"]
        return {"密钥拉伸中位数 (ms)": median(values) / 1000, "密钥拉伸平均 (ms)": mean(values) / 1000}
    totals = group["result"]["summary"]["measurements"]
    return {label: _rate(totals[k]) for k, label in _TESTS.items() if k in totals}


def _layout(group):
    result = group["result"]
    sizes = tuple(result[k] for k in ("volume_size_bytes", "volume_offset", "sector_bytes",
                                      "sequential_read_chunk_bytes", "sequential_write_chunk_bytes",
                                      "random_block_bytes"))
    offsets = tuple((r["measurements"]["seq_read"]["offset_bytes"],
                     r["measurements"]["rand_4k_read"]["offset_bytes"]) for r in result["rounds"])
    return sizes, offsets


def check_storage_groups(groups, windows):
    """Require the same volume layout and read schedule, flag unavailable metadata."""
    layout = _layout(groups[0])[0]
    schedules = {}
    for group in groups:
        sizes, offsets = _layout(group)
        batch = group["batch"] if windows == "rotate" else 1
        _require(sizes == layout and schedules.setdefault(batch, offsets) == offsets,
                 "卷布局、块大小或读窗口不一致")
    missing = set()
    for field in ("filesystem", "cipher", "sector_size_bytes"):
        values = {g.get("volume_info", {}).get(field) for g in groups}
        if None in values:
            missing.add(field)
        _require(len(values - {None}) <= 1, f"卷信息 {field} 不一致")
    return missing


def _source(data):
    meta = data["metadata"]
    version, when = meta["app"].get("version", ""), meta.get("time", "")
    version = version if re.fullmatch(r"[0-9][a-zA-Z0-9.+-]{0,39}", version) else "未知版本"
    when = when if re.fullmatch(r"[0-9T:Z.+-]{10,40}", when) else "未知时间"
    digest = apk_digest(meta)
    return f"{version}（{when}，指纹 {digest[:12] if digest else '未知'}）"


def condition_notes(data, prefix=""):
    lines = []
    meta = data["metadata"]
    first, last = (meta.get(k, {}).get("sha256") for k in ("apk", "apk_end"))
    _require(not first or not last or first == last, "同一实验首尾 APK 指纹不一致")
    if not apk_digest(meta):
        lines.append(f"- {prefix}报告缺少已核验的 APK 指纹。")
    resumes = meta.get("resumes", [])
    if resumes:
        lines.append(f"- {prefix}报告为非连续实验，共续测 {len(resumes)} 次。请核对各段环境和缓存状态。")
    steps = meta.get("conditions", [])
    snapshots = [step.get(side, {}) for step in steps for side in ("before", "after")]
    snapshots.extend(entry.get("environment", {}) for entry in resumes)
    if not steps or any(s.get("thermal_status") != 0 for s in snapshots):
        lines.append(f"- {prefix}报告的分批热状态未知或非零。")
    power = {s.get("power_save") for s in snapshots} | {meta.get("environment", {}).get("power_save")}
    _require(len(power.intersection({"0", "1"})) <= 1, "实验中途省电模式变化")
    return lines


def _compare(before, after):
    signature, left = index_experiment(before)
    other, right = index_experiment(after)
    _require(signature == other, "构建类型、批次数或测试参数不一致")
    _require(left.keys() == right.keys(), "卷 GUID、访问模式或加速条件不一致")
    build, batches, profile, warmup, samples, crypto = signature[:6]
    lines = ["# BitLockerDroid 性能对比", "",
             f"前 {_source(before)} → 后 {_source(after)}", "",
             f"{build} · {profile} · {batches} 批 · 每批预热 {warmup} 轮，正式 {samples} 轮。",
             "", "按批次编号配对，预热不计入统计。前后两列分别取各批结果的中位数，"
             "变化按（后 − 前）/ 前计算，末列依次列出每批相对变化。", ""]
    if crypto:
        lines.append(f"每次密钥拉伸 {signature[-1]:,} 次迭代。耗时越低越好。")
    else:
        lines.append(f"读取窗口 {signature[-2]} · 基础种子 {signature[-1]} · {'读写' if signature[7] else '只读'} · "
                     f"{'每组清理页缓存' if signature[8] else '保留页缓存'}。")
        lines.append("每批速率按正式轮总工作量除以总计时计算，越高越好。卷编号按前一份报告的出现顺序分配。")
    envs = [data["metadata"].get("environment", {}) for data in (before, after)]
    for field in ("model", "soc", "abi", "android", "build", "kernel", "power_save"):
        a, b = (env.get(field) for env in envs)
        if a in (None, "", "null", "unknown") or b in (None, "", "null", "unknown"):
            lines.append(f"- 环境字段 `{field}` 未知，需人工核对。")
        else:
            _require(a == b, f"运行环境 {field} 不一致")
    if any(env.get("thermal_status") != 0 for env in envs):
        lines.append("- 起始热状态未知或非零，需排查热节流。")
    for name, data in (("前", before), ("后", after)):
        lines.extend(condition_notes(data, name + "一份"))
    if not crypto:
        missing = set()
        for key in left:
            groups = [*left[key].values(), *right[key].values()]
            missing.update(check_storage_groups(groups, signature[-2]))
            speeds = {usb_link_speed(g["result"]["summary"]) for g in groups} - {None}
            if len(speeds) > 1:
                mode = "Root" if groups[0]["mode"] == "root" else "免 Root"
                rates = "、".join(str(speed) for speed in sorted(speeds))
                lines.append(f"- {_label(groups[0]['volume'])} · {mode} 的 USB 连接速度记录不一致（{rates} Mbps），"
                             "请核对链路及估算值，不能将性能差异直接归因于版本变化。")
        for name, data in (("前", before), ("后", after)):
            suspect = sum(bool(partition_note(g)) for g in data["groups"])
            if suspect:
                lines.append(f"- {name}一份报告有 {suspect} 组分区读请求为零或读取量偏低，请核对缓存影响。")
        if missing:
            lines.append("- 部分卷信息未知，需人工核对 " + "、".join(sorted(missing)) + "。")
    if batches < 3:
        lines.append("- 少于三批，仅供初步观察。")
    lines.extend(["- 尚未核实构建来源、实际设备、传输路径、批次独立性与全程温控。单次对比不能判定版本回归。",
                  "", "| 条件 | 项目 | 前 | 后 | 变化 | 各批变化 |", "| --- | --- | ---: | ---: | ---: | --- |"])
    numbers = {}
    for key, baseline in left.items():
        candidate = right[key]
        if crypto:
            title = "硬件 SHA-256" if key else "软件 SHA-256"
        else:
            guid, mode, (aes, sha) = key
            number = numbers.setdefault(guid, len(numbers) + 1)
            title = (f"{number} · {_label(baseline[1]['volume'])} · {'Root' if mode == 'root' else '免 Root'}"
                     f" · AES {'开' if aes else '关'} · SHA-256 {'开' if sha else '关'}")
        a, b = ([_metrics(side[i]) for i in range(1, batches + 1)] for side in (baseline, candidate))
        for metric in a[0]:
            x, y = (median(row[metric] for row in side) for side in (a, b))
            changes = "、".join(f"{new[metric] / old[metric] - 1:+.2%}" for old, new in zip(a, b))
            lines.append(f"| {title} | {metric} | {x:.3f} | {y:.3f} | {y / x - 1:+.2%} | {changes} |")
    return "\n".join(lines) + "\n"


def compare(before, after):
    """Return Markdown or fail closed if the reports cannot be paired."""
    try:
        return _compare(before, after)
    except (KeyError, TypeError, ValueError, AttributeError, OverflowError, ZeroDivisionError) as exc:
        raise CliError(f"无法比较：报告字段缺失或格式错误 ({exc})") from exc
