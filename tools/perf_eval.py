#!/usr/bin/env python3
"""Run authorized BitLockerDroid benchmarks over ADB and save the measured samples."""

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import re
import shlex
import statistics
import subprocess
import sys
import time

if __package__:
    from .bitlockerdroid import CliError, PROVIDER_URI as COMMAND_URI, decode_bundle
else:
    from bitlockerdroid import CliError, PROVIDER_URI as COMMAND_URI, decode_bundle


PACKAGE = "com.bitlockerdroid"
PROVIDER_URI = f"content://{PACKAGE}.provider"
RESTART_TIMEOUT = 40
ACCESS_SETTINGS = "Settings → Advanced Options → ADB command access"
KEY_STRETCH_ROUNDS = 1_048_576
DEFAULT_OUTPUT = Path(__file__).resolve().parents[1] / "docs" / "validation" / "perf"
READ_METRICS = {
    "seq_read": ("seq_read_mbps", "peak_read_mbps"),
    "rand_4k_read": ("random_4k_read_ms", "random_4k_read_iops"),
}
WRITE_METRICS = {
    "seq_write": ("seq_write_mbps", "peak_write_mbps"),
    "rand_4k_write": ("random_4k_write_ms", "random_4k_write_iops"),
}


class BenchmarkError(RuntimeError):
    pass


def is_authorization_error(message):
    return any(marker in message for marker in (
        "AUTHORIZATION_REQUIRED",
        "Enable ADB command access",
        "ADB command authorization is no longer active",
    ))


@dataclass(frozen=True)
class Volume:
    path: str
    label: str
    guid: str

    @property
    def mode(self):
        return "non-root" if self.path.startswith("usb://") else "root"


def parse_bundle(stdout):
    bundle = re.fullmatch(r"Result: Bundle\[\{(.*)\}\]", stdout.strip(), re.DOTALL)
    if not bundle:
        raise BenchmarkError(f"Expected an Android Bundle, received {stdout.strip()!r}")

    values = {}
    for item in re.finditer(r"(\w+)=(\[[^\]]*\]|.*?)(?=, \w+=|$)", bundle[1]):
        key, raw = item.groups()
        if raw.startswith("["):
            values[key] = raw[1:-1].split(", ") if raw != "[]" else []
        elif raw in {"true", "false"}:
            values[key] = raw == "true"
        else:
            try:
                values[key] = int(raw)
            except ValueError:
                try:
                    values[key] = float(raw)
                except ValueError:
                    values[key] = raw
    return values


class AdbClient:
    def __init__(self, serial):
        devices = self._run(["adb", "devices"])
        online = [columns[0] for line in devices.splitlines()
                  if len(columns := line.split()) >= 2 and columns[1] == "device"]
        if serial:
            if serial not in online:
                raise BenchmarkError(f"ADB device {serial!r} is not connected and authorized")
        elif len(online) != 1:
            raise BenchmarkError("Connect one authorized ADB device or select it with --serial")
        self.serial = serial or online[0]

    @staticmethod
    def _run(command, timeout=120):
        result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8",
                                errors="replace", timeout=timeout)
        errors = [line for line in result.stderr.splitlines() if line.strip() and not line.startswith(
            ("* daemon not running", "* daemon started successfully")
        )]
        if result.returncode or errors:
            detail = "\n".join(errors) or result.stdout.strip()
            raise BenchmarkError(detail or f"ADB exited with status {result.returncode}")
        return result.stdout.strip()

    def shell(self, command, timeout=120):
        return self._run(["adb", "-s", self.serial, "shell", "-T", command], timeout)

    def call(self, method, arg=None, extras=(), timeout=120):
        command = ["content", "call", "--uri", PROVIDER_URI, "--method", method]
        if arg is not None:
            command.extend(("--arg", arg))
        for extra in extras:
            command.extend(("--extra", extra))
        try:
            return parse_bundle(self.shell(shlex.join(command), timeout))
        except BenchmarkError as error:
            detail = str(error)
            if is_authorization_error(detail) or "Unauthorized provider call" in detail:
                detail += f"\nEnable ADB command access for the test device in {ACCESS_SETTINGS}."
            raise BenchmarkError(f"{method}: {detail}") from error

    def status(self, timeout=5):
        command = ["content", "call", "--uri", COMMAND_URI, "--method", "adb_command", "--arg", "status"]
        try:
            return decode_bundle(self.shell(shlex.join(command), timeout))
        except CliError as error:
            raise BenchmarkError(f"Cannot query BitLockerDroid command status: {error}") from error

    def volumes(self, timeout=120):
        response = self.call("get_volumes_info", timeout=timeout)
        paths = response.get("unlocked_paths")
        labels = response.get("unlocked_labels")
        guids = response.get("unlocked_guids")
        count = response.get("unlocked_count")
        if count == 1 and guids == []:
            guids = [""]  # Android prints both a one-item empty string list and an empty list as [].
        if not all(isinstance(values, list) and len(values) == count for values in (paths, labels, guids)):
            raise BenchmarkError("The Provider returned inconsistent unlocked volume details")
        volumes = [Volume(path, label or path, guid) for path, label, guid in zip(paths, labels, guids)]
        if any(not volume.path for volume in volumes) or len(set(paths)) != len(paths):
            raise BenchmarkError("The Provider returned invalid or duplicate volume paths")
        return volumes

    def switch_mode(self, mode):
        try:
            response = self.call("switch_mode_and_restart", extras=(f"target_root:b:{str(mode == 'root').lower()}",))
            if response.get("success") is not True:
                raise BenchmarkError(f"Mode switch failed: {response.get('error', 'unknown reason')}")
        except BenchmarkError as error:
            if "DeadObjectException" not in str(error):
                raise
            # The Provider process may restart before it returns the result.
        deadline = time.monotonic() + RESTART_TIMEOUT
        while time.monotonic() < deadline:
            try:
                status = self.status()
            except subprocess.TimeoutExpired:
                pass
            except BenchmarkError as error:
                if "DeadObjectException" not in str(error):
                    raise
            else:
                if status.get("mode") == mode:
                    return
            time.sleep(0.5)
        raise BenchmarkError(f"Could not confirm {mode} mode after restart. Check the app on the device.")

    def wait_for_authorized_volumes(self, mode, required, timeout):
        print(
            f"After switching to {mode}, authorize the same test device again in {ACCESS_SETTINGS}, "
            "then unlock the test volume if needed.",
            file=sys.stderr,
        )
        if required:
            print(f"Enable these permissions for the remaining tests: {', '.join(sorted(required))}.", file=sys.stderr)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                status = self.status()
                if (status.get("mode") == mode and status.get("authorized") is True
                        and not missing_permissions(status, required)):
                    volumes = self.volumes(timeout=5)
                    if volumes and all(volume.mode == mode for volume in volumes):
                        return volumes
            except subprocess.TimeoutExpired:
                pass
            except BenchmarkError as error:
                # Authorization may be revoked between the status and volume calls.
                if "DeadObjectException" not in str(error) and not is_authorization_error(str(error)):
                    raise
            time.sleep(0.5)
        raise BenchmarkError(f"Timed out after {timeout}s waiting for ADB authorization and unlocked volumes in {mode} mode")


def missing_permissions(status, required):
    return required - set(status.get("capabilities", ()))


def require_access(status, required):
    if status.get("authorized") is not True:
        raise BenchmarkError(f"Enable ADB command access for the test device in {ACCESS_SETTINGS}.")
    missing = missing_permissions(status, required)
    if missing:
        raise BenchmarkError(f"Enable {', '.join(sorted(missing))} in {ACCESS_SETTINGS}.")


def numeric_metric(response, key):
    value = response.get(key)
    if type(value) not in (int, float) or not math.isfinite(value) or value <= 0:
        raise BenchmarkError(f"Missing or invalid metric {key}: {value!r}")
    return value


def calculate_stats(samples):
    mean = statistics.mean(samples)
    deviation = statistics.stdev(samples) if len(samples) > 1 else 0.0
    return {
        "samples_count": len(samples),
        "mean": mean,
        "median": statistics.median(samples),
        "min": min(samples),
        "max": max(samples),
        "stddev": deviation,
        "rsd_percent": 100 * deviation / mean if mean else 0.0,
        "raw_samples": samples,
    }


def select_volumes(volumes, *, path=None, label=None, all_volumes=False):
    if path:
        matches = [volume for volume in volumes if volume.path == path]
    elif label:
        matches = [volume for volume in volumes if volume.label == label]
    else:
        matches = volumes
    if not matches:
        raise BenchmarkError(f"No unlocked volume matches {path or label or 'the current mode'}")
    if len(matches) > 1 and not all_volumes:
        raise BenchmarkError("Select exactly one unlocked volume with --device-path or --volume-label, or use --all-volumes")
    return matches


class PerfEvaluator:
    def __init__(self, adb, args):
        self.adb = adb
        self.args = args
        self.results = {}

    def collect_environment_metadata(self, status):
        thermal = self.adb.shell("dumpsys battery")
        level = re.search(r"^\s*level: (\d+)", thermal, re.MULTILINE)
        temperature = re.search(r"^\s*temperature: (-?\d+)", thermal, re.MULTILINE)
        return {
            "timestamp": datetime.now(timezone.utc).isoformat(timespec="seconds"),
            "device": {
                "model": self.adb.shell("getprop ro.product.model"),
                "android": self.adb.shell("getprop ro.build.version.release"),
                "build": self.adb.shell("getprop ro.build.version.incremental"),
                "kernel": self.adb.shell("uname -r"),
            },
            "app": {
                "version_name": status["version"],
                "version_code": status["version_code"],
                "variant": status["build_type"],
            },
            "battery_percent": int(level[1]) if level else None,
            "battery_temperature_c": int(temperature[1]) / 10 if temperature else None,
            "samples": self.args.samples,
            "warmup_rounds": 0 if self.args.skip_warmup else 1,
            "page_cache": "drop-before-read" if self.args.drop_page_cache else "preserve",
            "read_only": self.args.read_only,
            "throughput_unit": "MiB/s",
        }

    @contextmanager
    def hardware_crypto(self, enabled):
        components = [(name, self.adb.call(f"get_hardware_{name}")) for name in ("aes", "sha2")]
        if any(type(state.get("pref")) is not bool for _, state in components):
            raise BenchmarkError("Cannot determine the current hardware crypto preferences")
        if enabled and any(state.get("supported") is not True for _, state in components):
            raise BenchmarkError("Hardware crypto comparison requires hardware AES and SHA-256 support")
        changed = []
        try:
            for name, state in components:
                if state["pref"] != enabled:
                    changed.append((name, state["pref"]))
                    response = self.adb.call(f"set_hardware_{name}", str(enabled).lower())
                    if response.get("pref") is not enabled:
                        raise BenchmarkError(f"Could not set hardware {name} preference")
            active = self.adb.call("get_hardware_accel")
            if any(active.get(f"{name}_enabled") is not enabled for name, _ in components):
                raise BenchmarkError("Active hardware crypto settings disagree with the requested mode")
            yield
        finally:
            failures = []
            for name, original in reversed(changed):
                try:
                    response = self.adb.call(f"set_hardware_{name}", str(original).lower())
                    if response.get("pref") is not original:
                        raise BenchmarkError(f"Could not restore hardware {name} preference")
                except (BenchmarkError, subprocess.TimeoutExpired) as error:
                    failures.append(str(error))
            if failures:
                raise BenchmarkError("Hardware crypto restoration failed: " + "; ".join(failures))

    def run_crypto_microbenchmark(self):
        results = {}
        for name, enabled in (("hardware", True), ("software", False)):
            with self.hardware_crypto(enabled):
                samples = []
                for include in self.sample_rounds():
                    response = self.adb.call("benchmark_key_stretching", str(KEY_STRETCH_ROUNDS))
                    if response.get("rounds") != KEY_STRETCH_ROUNDS or response.get("hw_enabled") is not enabled:
                        raise BenchmarkError("The key-stretching workload or crypto mode was not applied")
                    value = numeric_metric(response, "ms")
                    if include:
                        samples.append(value)
                results[name] = calculate_stats(samples)
        self.results["crypto_microbenchmark"] = results

    def sample_rounds(self):
        if not self.args.skip_warmup:
            yield False
        for _ in range(self.args.samples):
            yield True

    def drop_caches(self):
        command = shlex.join(["su", "-c", "sync && echo 1 > /proc/sys/vm/drop_caches && echo page-cache-dropped"])
        if self.adb.shell(command) != "page-cache-dropped":
            raise BenchmarkError("The device did not confirm the requested page cache drop")

    def benchmark(self, volume, test_type):
        if volume not in self.adb.volumes():
            raise BenchmarkError(f"The selected volume is no longer unlocked: {volume.path}")
        if self.args.drop_page_cache and test_type in READ_METRICS:
            self.drop_caches()
        response = self.adb.call("run_benchmark", volume.path, (f"test_type:s:{test_type}",))
        if response.get("success") is not True:
            raise BenchmarkError(f"Benchmark failed for {volume.label} ({test_type})")
        if volume not in self.adb.volumes():
            raise BenchmarkError(f"The selected volume changed during benchmarking: {volume.path}")
        return response

    def run_volume(self, volume):
        print(f"Testing {volume.label} ({volume.mode}, {volume.path})", flush=True)
        metrics = READ_METRICS if self.args.read_only else {
            "seq_read": READ_METRICS["seq_read"],
            "seq_write": WRITE_METRICS["seq_write"],
            "rand_4k_read": READ_METRICS["rand_4k_read"],
            "rand_4k_write": WRITE_METRICS["rand_4k_write"],
        }
        samples = {key: [] for keys in metrics.values() for key in keys}
        rounds = []
        for include in self.sample_rounds():
            if self.args.drop_page_cache:
                measured = [(metrics[test], self.benchmark(volume, test)) for test in metrics]
            else:
                response = self.benchmark(volume, "read_only" if self.args.read_only else "all")
                measured = [(tuple(samples), response)]
            values = {}
            for keys, response in measured:
                for key in keys:
                    if key not in response and any(key in fields for fields in WRITE_METRICS.values()):
                        raise BenchmarkError(f"{volume.label} returned no {key}. Check volume write support or use --read-only.")
                    values[key] = numeric_metric(response, key)
                for key in ("usb_speed_mbps", "usb_speed_desc"):
                    if response.get(key):
                        values[key] = response[key]
            if include:
                rounds.append(values)
                for key in samples:
                    samples[key].append(values[key])
        return {
            "volume": {"label": volume.label, "path": volume.path, "guid": volume.guid, "mode": volume.mode},
            "metrics": {key: calculate_stats(values) for key, values in samples.items()},
            "rounds": rounds,
        }

    def run_volume_suite(self, volumes):
        if not self.args.compare_crypto:
            self.results["current_hardware_crypto"] = self.adb.call("get_hardware_accel")
            return {"current": [self.run_volume(volume) for volume in volumes]}
        configs = {}
        for name, enabled in (("hardware", True), ("software", False)):
            with self.hardware_crypto(enabled):
                configs[name] = [self.run_volume(volume) for volume in volumes]
        return configs

    def run(self):
        args = self.args
        status = self.adb.status()
        original_mode = status.get("mode")
        required = set()
        if args.crypto_only or args.compare_crypto:
            required.add("CONFIGURE_APP")
        if not args.crypto_only:
            if not args.read_only:
                required.add("WRITE_BENCHMARK")
            if args.mode not in ("auto", original_mode):
                required.add("CONFIGURE_APP")
        require_access(status, required)
        self.metadata = self.collect_environment_metadata(status)
        if args.crypto_only:
            self.run_crypto_microbenchmark()
            return
        volumes = self.adb.volumes()
        if not volumes or {volume.mode for volume in volumes} != {original_mode}:
            raise BenchmarkError("Open the test volume in the app before selecting a benchmark mode")
        current_mode = original_mode
        modes = ("root", "non-root") if args.mode == "both" else (original_mode if args.mode == "auto" else args.mode,)
        matching_guids = None
        switch_attempted = False
        benchmark_error = None
        try:
            for mode in modes:
                if mode != current_mode:
                    switch_attempted = True
                    self.adb.switch_mode(mode)
                    current_mode = mode
                    volumes = self.adb.wait_for_authorized_volumes(mode, required, args.authorization_timeout)
                selected = select_volumes(volumes, path=args.device_path, label=args.volume_label, all_volumes=args.all_volumes)
                if args.mode == "both":
                    guids = {volume.guid.casefold() for volume in selected}
                    if "" in guids or len(guids) != len(selected):
                        raise BenchmarkError("Dual-mode comparison requires a unique GUID for every selected volume")
                    if matching_guids is not None and guids != matching_guids:
                        raise BenchmarkError("The selected volume GUIDs differ between Root and non-root modes")
                    matching_guids = guids
                self.results[mode] = self.run_volume_suite(selected)
        except (BenchmarkError, subprocess.TimeoutExpired, OSError) as error:
            benchmark_error = error
            raise
        finally:
            if switch_attempted:
                try:
                    current = self.adb.status()
                    if current.get("mode") != original_mode:
                        require_access(current, {"CONFIGURE_APP"})
                        self.adb.switch_mode(original_mode)
                except (BenchmarkError, subprocess.TimeoutExpired, OSError) as error:
                    detail = f"Could not restore {original_mode} mode. Switch it back in the app. {error}"
                    if benchmark_error is not None:
                        detail = f"{benchmark_error}\n{detail}"
                    raise BenchmarkError(detail) from error

    def save_reports(self):
        timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S_%fZ")
        self.args.output_dir.mkdir(parents=True, exist_ok=True)
        data_path = self.args.output_dir / f"perf_report_{timestamp}.json"
        report_path = data_path.with_suffix(".md")
        payload = {"schema_version": 2, "metadata": self.metadata, "results": self.results}
        report = self.generate_markdown_report()
        data_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
        report_path.write_text(report, encoding="utf-8")
        print(f"Saved {data_path}\nSaved {report_path}")

    def generate_markdown_report(self):
        meta = self.metadata
        app, device = meta["app"], meta["device"]
        report = [
            "# BitLockerDroid 性能测试", "",
            f"- 设备 {device['model']}，Android {device['android']}，系统构建 `{device['build']}`",
            f"- 应用 {app['variant'].capitalize()} {app['version_name']}（{app['version_code']}）",
            f"- 预热 {meta['warmup_rounds']} 轮，保留 {meta['samples']} 轮样本",
            f"- 页缓存 {'读取前清理干净页缓存' if meta['page_cache'] == 'drop-before-read' else '保留'}", "",
        ]
        if "crypto_microbenchmark" in self.results:
            report.extend(["## BitLocker 密钥拉伸", "", "| 实现 | 中位数 (ms) | 最低–最高 (ms) |", "| --- | ---: | ---: |"])
            for name, stats in self.results["crypto_microbenchmark"].items():
                report.append(f"| {name} | {stats['median']:.2f} | {stats['min']:.2f}–{stats['max']:.2f} |")
        else:
            titles = {
                "seq_read_mbps": "顺序读 (MiB/s)", "peak_read_mbps": "顺序读峰值 (MiB/s)",
                "seq_write_mbps": "顺序写 (MiB/s)", "peak_write_mbps": "顺序写峰值 (MiB/s)",
                "random_4k_read_ms": "4 KiB 随机读 (ms)", "random_4k_read_iops": "4 KiB 随机读 (IOPS)",
                "random_4k_write_ms": "4 KiB 随机写 (ms)", "random_4k_write_iops": "4 KiB 随机写 (IOPS)",
            }
            for mode in ("root", "non-root"):
                if mode not in self.results:
                    continue
                report.extend([f"## {'Root' if mode == 'root' else '免 Root'}", "",
                               "| 卷 | 加密加速 | 指标 | 中位数 | 最低–最高 |",
                               "| --- | --- | --- | ---: | ---: |"])
                for config, volumes in self.results[mode].items():
                    for volume in volumes:
                        for key, stats in volume["metrics"].items():
                            report.append(f"| {volume['volume']['label']} | {config} | {titles[key]} | "
                                          f"{stats['median']:.2f} | {stats['min']:.2f}–{stats['max']:.2f} |")
                report.append("")
            report.append("应用测速包含同步调用的耗时。文件持久性应通过独立的写入、重插与校验值回读测试确认。")
        return "\n".join(report) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB serial, required when multiple devices are connected")
    parser.add_argument("--mode", choices=("auto", "root", "non-root", "both"), default="auto")
    parser.add_argument("--authorization-timeout", type=int, default=90, metavar="SECONDS",
                        help="wait for reauthorization and unlocked volumes after each mode switch (default: 90s)")
    parser.add_argument("--samples", type=int, default=10, help="measured rounds per condition (default: 10)")
    parser.add_argument("--skip-warmup", action="store_true")
    cache = parser.add_mutually_exclusive_group()
    cache.add_argument("--drop-page-cache", action="store_true", help="clear the device's clean page cache before each read test (requires su)")
    cache.add_argument("--skip-cache-drop", action="store_false", dest="drop_page_cache", help=argparse.SUPPRESS)
    parser.set_defaults(drop_page_cache=False)
    parser.add_argument("--read-only", action="store_true", help="run sequential and random read tests only")
    parser.add_argument("--crypto-only", action="store_true", help="compare hardware and software BitLocker key stretching")
    crypto = parser.add_mutually_exclusive_group()
    crypto.add_argument("--compare-crypto", action="store_true", help="measure disk I/O with hardware and software crypto separately")
    crypto.add_argument("--no-compare-crypto", action="store_false", dest="compare_crypto", help=argparse.SUPPRESS)
    parser.set_defaults(compare_crypto=False)
    parser.add_argument("--no-compare-pipeline", action="store_true", help=argparse.SUPPRESS)
    volume = parser.add_mutually_exclusive_group()
    volume.add_argument("--device-path", help="exact device path of an unlocked volume (single mode)")
    volume.add_argument("--volume-label", help="exact label of an unlocked test volume")
    volume.add_argument("--all-volumes", action="store_true", help="test all unlocked volumes on a dedicated test device")
    parser.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args()
    if args.samples < 1:
        parser.error("--samples must be at least 1")
    if args.authorization_timeout < 1:
        parser.error("--authorization-timeout must be at least 1")
    if args.mode == "both" and args.device_path:
        parser.error("use --volume-label or --all-volumes with --mode both because device paths change")
    if args.crypto_only and args.drop_page_cache:
        parser.error("--drop-page-cache applies to volume read benchmarks")
    if args.no_compare_pipeline:
        print("The current Provider fixes the write pipeline configuration; --no-compare-pipeline is deprecated.", file=sys.stderr)
    try:
        evaluator = PerfEvaluator(AdbClient(args.serial), args)
        evaluator.run()
        evaluator.save_reports()
    except (BenchmarkError, subprocess.TimeoutExpired, OSError) as error:
        print(f"Benchmark failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
