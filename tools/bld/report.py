"""Local Benchmark v2 reports. Only results.json retains the complete device response."""

import csv
import json
from pathlib import Path
import re
from statistics import mean, median, quantiles
from tempfile import TemporaryDirectory


_TESTS = {
    "seq_read": "顺序读 (MiB/s)",
    "seq_write": "顺序写 (MiB/s)",
    "rand_4k_read": "随机读 (IOPS)",
    "rand_4k_write": "随机写 (IOPS)",
}
_LATENCIES = ("p50", "p95", "p99", "max")
_STATE = {"running": "进行中", "failed": "未完成", "completed": "已完成"}


def _label(volume):
    # Without a known label the provider can return a raw device path instead.
    name = (volume.get("label") or "").strip()
    if (not re.fullmatch(r"[\w][\w .-]{0,63}", name)
            or name in (volume.get("guid"), volume.get("id"), volume.get("device_id"))
            or re.search(r"[a-fA-F0-9]{8}-[a-fA-F0-9]{4}-", name)):
        return "未命名卷"
    return name


def _rate(measurement):
    work = (measurement["operations"] if "operations" in measurement
            else measurement["bytes"] / 1048576)
    return work * 1e9 / measurement["elapsed_ns"]


def _warmup(values):
    return "、".join(f"{v:.3f}" for v in values) or "—"


def apk_digest(meta):
    start = meta.get("apk", {}).get("sha256")
    end = meta.get("apk_end", {}).get("sha256")
    if start and start == end and re.fullmatch("[a-f0-9]{64}", start):
        return start
    return None


def _segment_history(lines, meta):
    resumes = meta.get("resumes", [])
    interruptions = meta.get("interruptions", [])
    if not resumes and not interruptions:
        return

    def time_of(record):
        stamp = record.get("time")
        return stamp if isinstance(stamp, str) and re.fullmatch(r"[0-9T:Z.+-]{10,40}", stamp) else "—"

    def completed(record):
        count = record.get("completed")
        return count if type(count) is int and count >= 0 else "—"

    if resumes:
        lines.extend([f"**非连续实验，共续测 {len(resumes)} 次。** 中断前后的缓存和温度可能不同。", ""])
    if interruptions:
        reasons = {"interrupted": "手动中断", "detected": "检测到上次进程未正常结束", "error": "运行出错", "uncertain": "任务状态未确认"}
        for entry in interruptions:
            reason = reasons.get(entry.get("reason"), "中断")
            lines.append(f"- {time_of(entry)} {reason}，已完成 {completed(entry)} 组。")
        lines.append("")
    if not resumes:
        return
    actions = {"continue": "继续下一组", "exported": "补导出原任务", "retry_cancelled": "重试已取消任务",
               "retry_read": "重试只读任务"}
    lines.extend(["| 阶段 | 开始时间 | 已完成组数 | 恢复方式 | 电量 (%) | 电池温度 (°C) | 热状态 | 省电模式 |",
                  "| --- | --- | ---: | --- | ---: | ---: | ---: | ---: |"])
    for index, entry in enumerate([meta, *resumes]):
        env = entry.get("environment", {})
        cells = []
        for field in ("battery_percent", "battery_temperature_c", "thermal_status", "power_save"):
            value = env.get(field)
            cells.append(str(value) if type(value) in (int, float) or value in ("0", "1") else "—")
        title = f"续测 {index}" if index else "首次运行"
        count = completed(entry) if index else 0
        action = actions.get(entry.get("recovery"), "—") if index else "—"
        lines.append(f"| {title} | {time_of(entry)} | {count} | {action} | " + " | ".join(cells) + " |")
    lines.append("")


def _context(lines, meta):
    digest = apk_digest(meta)
    if digest:
        title = "分包组合指纹" if meta["apk"].get("split_count") else "APK SHA-256"
        lines.extend([f"{title} `{digest}`", ""])
    else:
        lines.extend(["APK 指纹未知或未完成首尾核验。", ""])
    _segment_history(lines, meta)
    if not meta.get("conditions"):
        return
    lines.extend(["| 批次 | 模式 | 电量 (%) | 电池温度 (°C) | 热状态 | 省电模式 |",
                  "| ---: | --- | --- | --- | --- | --- |"])
    for step in meta["conditions"]:
        cells = []
        for key in ("battery_percent", "battery_temperature_c", "thermal_status", "power_save"):
            values = [step.get(side, {}).get(key) for side in ("before", "after")]
            cells.append(" → ".join(str(v) if v is not None else "—" for v in values))
        mode = "Root" if step["mode"] == "root" else "免 Root"
        lines.append(f"| {step['batch']} | {mode} | " + " | ".join(cells) + " |")
    lines.extend(["", "每项为该模式测试前 → 测试后。热状态 0 表示采样时系统未报告热限制。", ""])


def _logical_reads(result):
    return sum(m["bytes"] for row in result["rounds"]
               for k, m in row["measurements"].items() if k.endswith("_read"))


def _usb_mbps(value):
    return value if type(value) is int and value > 0 else None


def usb_link_speed(summary):
    return _usb_mbps(summary.get("usb_link_speed_mbps"))


def _usb_note(summary):
    speed = usb_link_speed(summary)
    capability = _usb_mbps(summary.get("usb_max_speed_mbps"))
    transport = summary.get("usb_transport")
    parts = []
    if speed:
        estimate = "（估算）" if summary.get("usb_speed_estimated") is True else ""
        parts.append(f"当前 {speed} Mbps{estimate}")
    if capability:
        parts.append(f"设备最高 {capability} Mbps")
    if transport in ("BOT", "UAS"):
        parts.append(transport)
    # The device decides whether an estimate is sufficient evidence of a slower link.
    if speed and capability and speed < capability and summary.get("usb_speed_limited") is True:
        parts.append("**连接速度低于设备能力，请检查接口、线缆或转接头。**")
    return "USB · " + " · ".join(parts) if parts else ""


def partition_note(group):
    """Flag possible cache effects without inferring a hit rate from partition counters."""
    stats = group.get("partition_io")
    if group.get("mode") != "root" or stats is None:
        return ""
    result = group["result"]
    if result.get("write") or result.get("verification") != "not_applicable":
        return ""
    logical = _logical_reads(result)
    if logical and stats["read_ios"] == 0:
        return "分区读请求为零，读取可能由缓存满足。此组无法反映介质读取性能。"
    if stats["read_bytes"] < logical:
        return "分区读取量低于逻辑读取量，部分读取可能由缓存满足。"
    return ""


def _storage(lines, number, group):
    result = group["result"]
    mode = "Root" if group["mode"] == "root" else "免 Root"
    config = group["crypto"]
    switches = {True: "开", False: "关", None: "未知"}
    verification = {"passed": "通过", "not_applicable": "只读"}.get(result["verification"], "未通过")
    lines.extend([
        f"## 第 {number} 组 · 批次 {group.get('batch', 1)} · {mode} · {_label(group['volume'])}", "",
        f"{result['profile']}，种子 {result['seed']}，预热 {result['warmup_rounds']} 轮，"
        f"正式 {result['samples']} 轮。AES 加速{switches[config.get('aes_enabled')]}，"
        f"SHA-256 加速{switches[config.get('sha2_enabled')]}。写入校验（{verification}）。", "",
    ])
    if "volume_info" in group:
        info = group["volume_info"]

        def gib(key):
            value = info.get(key)
            return f"{value / 2**30:.2f} GiB" if value is not None else "未知"

        lines.extend([f"{info.get('filesystem') or '未知文件系统'} · {info.get('cipher') or '未知算法'} · "
                        f"扇区 {info.get('sector_size_bytes') or '未知'} B · "
                        f"容量 {gib('size_bytes')} · 可用 {gib('free_bytes')}", ""])
    usb = _usb_note(result["summary"])
    if usb:
        lines.extend([usb, ""])
    if group.get("recovered"):
        lines.extend(["续测时补导出原任务结果，分区读取计数不可用。", ""])
    elif group["mode"] == "root" and "partition_io" in group:
        stats = group["partition_io"]
        if stats is None:
            lines.extend(["分区读取计数不可用。", ""])
        else:
            logical = _logical_reads(result)
            lines.extend([f"含预热的逻辑读 {logical / 2**20:.2f} MiB · "
                          f"分区读 {stats['read_bytes'] / 2**20:.2f} MiB · "
                          f"{stats['read_ios']} 次请求 · 累计读耗时 {stats['read_ms']} ms", ""])
            note = partition_note(group)
            if note:
                lines.extend([f"**{note}**", ""])
    lines.extend([
        "| 项目 | 有效速率 | 预热各轮 | 中位数 | P25 | P75 | 四分位距 | 最小值 | 最大值 | 同步合计 (ms) |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ])
    totals = result["summary"]["measurements"]
    latency_rows = []
    for key, title in _TESTS.items():
        if key not in totals:
            continue
        total = totals[key]
        warm, samples = [], []
        for row in result["rounds"]:
            (warm if row["warmup"] else samples).append(_rate(row["measurements"][key]))
        q1, _, q3 = quantiles(samples, n=4, method="inclusive") if len(samples) > 1 else samples * 3
        sync = f"{total['sync_ns'] / 1e6:.3f}" if key.endswith("write") else "—"
        lines.append(f"| {title} | {_rate(total):.2f} | {_warmup(warm)} | {median(samples):.2f} | "
                     f"{q1:.2f} | {q3:.2f} | {q3 - q1:.2f} | {min(samples):.2f} | {max(samples):.2f} | {sync} |")
        if "operations" in total:
            # The engine computes percentiles on pooled operations, never on round averages.
            ns = total.get("latency_ns", {})
            cells = " | ".join(f"{ns[p] / 1e6:.3f}" if p in ns else "—" for p in _LATENCIES)
            latency_rows.append(f"| {title.split()[0]} | {total['operations']} | "
                                f"{total['elapsed_ns'] / total['operations'] / 1e6:.3f} | {cells} |")
    if latency_rows:
        lines.extend(["", "| 4 KiB 延迟 (ms) | 操作次数 | 平均 | P50 | P95 | P99 | 最大值 |",
                      "| --- | ---: | ---: | ---: | ---: | ---: | ---: |", *latency_rows])
    lines.append("")


def _markdown(report):
    meta = report["metadata"]
    app = meta["app"]
    lines = ["# BitLockerDroid 性能评估", "",
             f"{meta['time']} · {_STATE[report['state']]} · "
             f"{app.get('version', '未知版本')} ({app.get('version_code', '—')}) "
             f"· {app.get('build_type', '未知构建')}", ""]
    env = meta.get("environment", {})
    fields = {"model": "机型", "soc": "SoC", "android": "Android", "kernel": "内核",
              "battery_temperature_c": "电池温度 (°C)", "thermal_status": "热状态"}
    details = [f"{label} {env[key]}" for key, label in fields.items() if env.get(key) is not None]
    if details:
        lines.extend([" · ".join(details), ""])
    _context(lines, meta)
    if report["state"] != "completed":
        lines.extend(["**仅含已记录的结果，不能作为完整基线。**", ""])
    if report["groups"]:
        windows = meta.get("settings", {}).get("windows", "repeat")
        lines.extend([f"跨批读取窗口策略 `{windows}`。每组列出实际种子。", ""])
        plan = meta.get("plan", {})
        if plan.get("split_modes"):
            lines.extend(["Root 和免 Root 分配不同的读取窗口。", ""])
        if plan.get("avoid_reports"):
            lines.extend([f"避开 {plan['avoid_reports']} 份历史报告及其继承的 {plan['avoid_ranges']} 个窗口。"
                          f"起始种子 {plan['requested_seed']} → {plan['seed']}。", ""])
        if any(g.get("partition_io") is not None for g in report["groups"]):
            lines.extend(["分区计数包括预读、并发访问和可能的校验读取，不能直接推算缓存命中率。", ""])
        if meta.get("settings", {}).get("drop_page_cache"):
            lines.extend(["每组启动前清理一次 Linux 页缓存，组内各轮及各项目之间不清理。", ""])
        else:
            lines.extend(["测试期间保留系统页缓存。", ""])
        lines.extend(["有效速率按正式轮总工作量除以总计时计算，写入计时包含同步。"
                      "轮间四分位数采用含端点线性插值，操作延迟分位数取自引擎汇总。"
                      "预热单独列出，不参与统计。", ""])
    for number, group in enumerate(report["groups"], 1):
        _storage(lines, number, group)
    if report["crypto_microbenchmark"]:
        lines.extend(["## BitLocker 密钥拉伸", "",
                      "| 批次 | SHA-256 | 迭代次数 | 预热各轮 (ms) | 正式轮数 | 中位数 (ms) | 平均 (ms) | 最小–最大 (ms) |",
                      "| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: |"])
        for row in report["crypto_microbenchmark"]:
            samples = [us / 1000 for us in row["samples_us"]]
            warm = _warmup(us / 1000 for us in row["warmup_us"])
            lines.append(f"| {row.get('batch', 1)} | {'硬件' if row['hardware'] else '软件'} | {row['rounds']} | {warm} | "
                         f"{len(samples)} | {median(samples):.3f} | {mean(samples):.3f} | "
                         f"{min(samples):.3f}–{max(samples):.3f} |")
        lines.append("")
    return "\n".join(lines)


def _write_csv(path, report):
    columns = ["group", "batch", "mode", "label", "profile", "seed", "aes_enabled", "sha2_enabled",
               "round", "warmup", "stretch_rounds", "stretch_us"]
    for name in _TESTS:
        columns.extend(f"{name}_{field}" for field in ("bytes", "elapsed_ns", "sync_ns", "offset_bytes"))
        if name.startswith("rand"):
            columns.extend([f"{name}_iops", f"{name}_operations"])
            columns.extend(f"{name}_{key}_ns" for key in _LATENCIES)
        else:
            columns.append(f"{name}_mib_s")
    with path.open("w", encoding="utf-8-sig", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=columns)
        writer.writeheader()
        for number, group in enumerate(report["groups"], 1):
            result, config = group["result"], group["crypto"]
            for sample in result["rounds"]:
                row = dict(group=number, batch=group.get("batch", 1), mode=group["mode"], label=_label(group["volume"]),
                           profile=result["profile"], seed=result["seed"], round=sample["round"],
                           warmup=sample["warmup"], aes_enabled=config.get("aes_enabled"),
                           sha2_enabled=config.get("sha2_enabled"))
                for name, measurement in sample["measurements"].items():
                    for key in ("bytes", "elapsed_ns", "sync_ns", "offset_bytes", "operations"):
                        if key in measurement:
                            row[f"{name}_{key}"] = measurement[key]
                    rate_unit = "iops" if "operations" in measurement else "mib_s"
                    row[f"{name}_{rate_unit}"] = _rate(measurement)
                    for key, ns in measurement.get("latency_ns", {}).items():
                        row[f"{name}_{key}_ns"] = ns
                writer.writerow(row)
        for number, group in enumerate(report["crypto_microbenchmark"], 1 + len(report["groups"])):
            warm = group["warmup_us"]
            for index, us in enumerate(warm + group["samples_us"]):
                writer.writerow(dict(group=number, batch=group.get("batch", 1), profile="crypto", sha2_enabled=group["hardware"],
                                     round=index, warmup=index < len(warm), stretch_rounds=group["rounds"],
                                     stretch_us=us))


def save_reports(directory: Path, report: dict) -> None:
    """Stage all files on the same filesystem and atomically replace each, publishing JSON last."""
    directory.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=str(directory)) as temp:
        stage = Path(temp)
        with (stage / "results.json").open("w", encoding="utf-8") as stream:
            json.dump(report, stream, ensure_ascii=False, allow_nan=False, indent=2)
            stream.write("\n")
        (stage / "report.md").write_text(_markdown(report), encoding="utf-8")
        _write_csv(stage / "rounds.csv", report)
        for name in ("report.md", "rounds.csv", "results.json"):
            (stage / name).replace(directory / name)
