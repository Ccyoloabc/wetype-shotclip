#!/usr/bin/env python3
"""Non-root ADB performance benchmark and log parser for WeType + ShotClip.

Zero external dependencies (Python 3.12 stdlib only).
"""

from __future__ import annotations

import argparse
import json
import re
import statistics
import subprocess
import sys
import time
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Callable

WETYPE_PKG = "com.tencent.wetype"
WETYPE_HLD_PROC = "com.tencent.wetype:hld"
WETYPE_IME_ID = "com.tencent.wetype/.plugin.hld.WxHldService"
DEFAULT_OUT_DIR = r"D:\laoda-work\gemini-dispatch\shotclip-perf-boost\measurements"

_KV_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)=([^\s]+)")
_SUMMARY_INT_PATTERNS = {
    "java_heap_kb": re.compile(r"^\s*Java Heap:\s+(\d+)", re.MULTILINE),
    "native_heap_kb": re.compile(r"^\s*Native Heap:\s+(\d+)", re.MULTILINE),
    "code_kb": re.compile(r"^\s*Code:\s+(\d+)", re.MULTILINE),
    "stack_kb": re.compile(r"^\s*Stack:\s+(\d+)", re.MULTILINE),
    "graphics_kb": re.compile(r"^\s*Graphics:\s+(\d+)", re.MULTILINE),
    "private_other_kb": re.compile(r"^\s*Private Other:\s+(\d+)", re.MULTILINE),
    "sqlite_kb": re.compile(r"^\s*MEMORY_USED:\s+(\d+)", re.MULTILINE),
}
_TOTAL_PSS_RE = re.compile(r"TOTAL PSS:\s+(\d+)")
_TOTAL_RSS_RE = re.compile(r"TOTAL RSS:\s+(\d+)")
_TOTAL_COLON_RE = re.compile(r"^\s*TOTAL:\s+(\d+)", re.MULTILINE)
_TABLE_TOTAL_RE = re.compile(r"^\s*TOTAL\s+(\d+)(?:\s+\d+\s+\d+\s+\d+\s+(\d+))?", re.MULTILINE)


@dataclass
class MemSnapshot:
    total_pss_kb: int = 0
    total_rss_kb: int = 0
    java_heap_kb: int = 0
    native_heap_kb: int = 0
    code_kb: int = 0
    graphics_kb: int = 0
    stack_kb: int = 0
    private_other_kb: int = 0
    sqlite_kb: int = 0


def parse_meminfo(text: str) -> MemSnapshot:
    """Parse Android 10 (MIUI 12) and Android 17 (HyperOS 4) dumpsys meminfo text."""
    if not text:
        return MemSnapshot()
    values: dict[str, int] = {}
    for field, pat in _SUMMARY_INT_PATTERNS.items():
        m = pat.search(text)
        values[field] = int(m.group(1)) if m else 0

    m_pss = _TOTAL_PSS_RE.search(text)
    m_rss = _TOTAL_RSS_RE.search(text)
    total_pss = int(m_pss.group(1)) if m_pss else 0
    total_rss = int(m_rss.group(1)) if m_rss else 0

    if total_pss == 0:
        m_colon = _TOTAL_COLON_RE.search(text)
        if m_colon:
            total_pss = int(m_colon.group(1))

    m_table = _TABLE_TOTAL_RE.search(text)
    if m_table:
        if total_pss == 0:
            total_pss = int(m_table.group(1))
        if total_rss == 0 and m_table.group(2) is not None and "Rss" in text:
            total_rss = int(m_table.group(2))

    return MemSnapshot(
        total_pss_kb=total_pss,
        total_rss_kb=total_rss,
        **values,
    )


def parse_shotclip_logs(lines: list[str]) -> list[dict[str, str]]:
    """Extract ShotClip TIMING and PERF_* log entries into dicts."""
    out: list[dict[str, str]] = []
    for line in lines:
        if "ShotClip" not in line:
            continue
        marker_idx = line.find("ShotClip")
        colon_idx = line.find(":", marker_idx)
        payload = line[colon_idx + 1 :].strip() if colon_idx >= 0 else line
        if not payload:
            continue
        head = payload.split(None, 1)[0]
        if head != "TIMING" and not head.startswith("PERF_"):
            continue
        entry: dict[str, str] = {"kind": head}
        for k, v in _KV_RE.findall(payload):
            entry[k] = v
        out.append(entry)
    return out


def compute_median(samples: list[float], min_count: int) -> float:
    """Compute median only when len(samples) >= min_count; otherwise raise ValueError."""
    if len(samples) < min_count:
        raise ValueError(
            f"Insufficient samples: got {len(samples)}, required at least {min_count}"
        )
    return float(statistics.median(samples))


def _default_run_cmd(cmd: list[str]) -> tuple[int, str, str]:
    proc = subprocess.run(cmd, capture_output=True, text=True, timeout=60, check=False)
    return proc.returncode, proc.stdout, proc.stderr


def ensure_wetype_default_ime(
    serial: str,
    run_cmd: Callable[[list[str]], tuple[int, str, str]] = _default_run_cmd,
) -> bool:
    """Verify and restore short-form WeType IME id after force-stop."""
    rc, out, _ = run_cmd(
        ["adb", "-s", serial, "shell", "settings", "get", "secure", "default_input_method"]
    )
    if rc == 0 and out.strip() == WETYPE_IME_ID:
        return True
    rc_en, _, _ = run_cmd(["adb", "-s", serial, "shell", "ime", "enable", WETYPE_IME_ID])
    rc_set, _, _ = run_cmd(["adb", "-s", serial, "shell", "ime", "set", WETYPE_IME_ID])
    return rc_en == 0 and rc_set == 0


def _write_result(out_dir: Path, name: str, payload: dict) -> Path:
    out_dir.mkdir(parents=True, exist_ok=True)
    ts = time.strftime("%Y%m%d-%H%M%S")
    path = out_dir / f"{name}-{ts}.json"
    path.write_text(json.dumps(payload, indent=2, ensure_ascii=False), encoding="utf-8")
    return path


def _adb_shell(serial: str, *args: str) -> tuple[int, str, str]:
    return _default_run_cmd(["adb", "-s", serial, "shell", *args])


def _cmd_cold_start(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    samples: list[float] = []
    raw_trials: list[dict] = []
    for i in range(args.trials):
        _adb_shell(args.serial, "am", "force-stop", WETYPE_PKG)
        if not ensure_wetype_default_ime(args.serial):
            print(f"[trial {i + 1}] failed to restore default IME", file=sys.stderr)
            return 2
        _adb_shell(args.serial, "logcat", "-c")
        t0 = time.monotonic()
        input(f"[trial {i + 1}/{args.trials}] Click a text input field to show WeType, then press Enter...")
        _, log_out, _ = _adb_shell(args.serial, "logcat", "-d", "-s", "ShotClip")
        entries = parse_shotclip_logs(log_out.splitlines())
        first_draw = [e for e in entries if e.get("kind") == "PERF_START" and e.get("phase") == "firstPreDraw"]
        if not first_draw:
            print(f"[trial {i + 1}] missing PERF_START phase=firstPreDraw", file=sys.stderr)
            return 3
        val = float(first_draw[0].get("offset_ms", "0"))
        samples.append(val)
        raw_trials.append({"trial": i + 1, "first_predraw_ms": val, "wall_s": round(time.monotonic() - t0, 2), "entries": entries})
    median = compute_median(samples, args.trials)
    p = _write_result(out_dir, "cold-start", {"serial": args.serial, "trials": args.trials, "median_ms": median, "samples_ms": samples, "raw": raw_trials})
    print(f"cold-start median={median:.1f}ms -> {p}")
    return 0


def _cmd_meminfo(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    combined_list: list[float] = []
    dual_pss_list: list[float] = []
    raw_trials: list[dict] = []
    for i in range(args.trials):
        _adb_shell(args.serial, "am", "force-stop", WETYPE_PKG)
        if not ensure_wetype_default_ime(args.serial):
            print(f"[trial {i + 1}] failed to restore default IME", file=sys.stderr)
            return 2
        input(f"[trial {i + 1}/{args.trials}] Cold start keyboard, hide it, wait 10s, then press Enter for B1 (main idle)...")
        _, b1_txt, _ = _adb_shell(args.serial, "dumpsys", "meminfo", WETYPE_PKG)
        b1 = parse_meminfo(b1_txt)
        input(f"[trial {i + 1}/{args.trials}] Show keyboard, wait 2s, then press Enter for B2 (:hld shown)...")
        _, b2_txt, _ = _adb_shell(args.serial, "dumpsys", "meminfo", WETYPE_HLD_PROC)
        b2 = parse_meminfo(b2_txt)
        input(f"[trial {i + 1}/{args.trials}] Hide keyboard, wait 10s, then press Enter for B3 (:hld hidden)...")
        _, b3_txt, _ = _adb_shell(args.serial, "dumpsys", "meminfo", WETYPE_HLD_PROC)
        b3 = parse_meminfo(b3_txt)
        combined = float(b1.total_pss_kb + b2.total_rss_kb)
        dual_pss = float(b1.total_pss_kb + b2.total_pss_kb)
        combined_list.append(combined)
        dual_pss_list.append(dual_pss)
        raw_trials.append({"trial": i + 1, "b1_main_idle": asdict(b1), "b2_hld_shown": asdict(b2), "b3_hld_hidden": asdict(b3)})
    p = _write_result(
        out_dir,
        "meminfo",
        {
            "serial": args.serial,
            "trials": args.trials,
            "combined_median_kb": compute_median(combined_list, args.trials),
            "dual_pss_median_kb": compute_median(dual_pss_list, args.trials),
            "combined_samples_kb": combined_list,
            "dual_pss_samples_kb": dual_pss_list,
            "raw": raw_trials,
        },
    )
    print(f"meminfo combined_median={compute_median(combined_list, args.trials):.0f}KB -> {p}")
    return 0


def _cmd_screenshot(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    samples: list[float] = []
    raw_trials: list[dict] = []
    for i in range(args.trials):
        _adb_shell(args.serial, "logcat", "-c")
        input(f"[trial {i + 1}/{args.trials}] Take a screenshot and wait until G15 receives it, then press Enter...")
        _, log_out, _ = _adb_shell(args.serial, "logcat", "-d", "-s", "ShotClip")
        entries = parse_shotclip_logs(log_out.splitlines())
        timings = [e for e in entries if e.get("kind") == "TIMING"]
        if not timings:
            print(f"[trial {i + 1}] missing TIMING log", file=sys.stderr)
            return 3
        val = float(timings[-1].get("total_ms", "0"))
        samples.append(val)
        raw_trials.append({"trial": i + 1, "total_ms": val, "entries": entries})
    median = compute_median(samples, args.trials)
    p = _write_result(out_dir, "screenshot", {"serial": args.serial, "trials": args.trials, "median_ms": median, "samples_ms": samples, "raw": raw_trials})
    print(f"screenshot median={median:.1f}ms -> {p}")
    return 0


def _cmd_typing(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    samples: list[float] = []
    raw_trials: list[dict] = []
    for i in range(args.trials):
        _adb_shell(args.serial, "logcat", "-c")
        input(f"[trial {i + 1}/{args.trials}] Press one letter key in Pinyin mode (then backspace), then press Enter...")
        _, log_out, _ = _adb_shell(args.serial, "logcat", "-d", "-s", "ShotClip")
        entries = parse_shotclip_logs(log_out.splitlines())
        typed = [e for e in entries if e.get("kind") == "PERF_TYPE"]
        if not typed:
            print(f"[trial {i + 1}] missing PERF_TYPE log", file=sys.stderr)
            return 3
        val = float(typed[-1].get("total_ms", "0"))
        samples.append(val)
        raw_trials.append({"trial": i + 1, "total_ms": val, "entries": entries})
    median = compute_median(samples, args.trials)
    p = _write_result(out_dir, "typing", {"serial": args.serial, "trials": args.trials, "median_ms": median, "samples_ms": samples, "raw": raw_trials})
    print(f"typing median={median:.1f}ms -> {p}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Non-root ADB perf benchmark for WeType + ShotClip")
    sub = parser.add_subparsers(dest="cmd", required=True)
    for name, fn, default_trials in (
        ("cold-start", _cmd_cold_start, 3),
        ("meminfo", _cmd_meminfo, 3),
        ("screenshot", _cmd_screenshot, 3),
        ("typing", _cmd_typing, 10),
    ):
        sp = sub.add_parser(name)
        sp.add_argument("--serial", required=True)
        sp.add_argument("--trials", type=int, default=default_trials)
        sp.add_argument("--out-dir", default=DEFAULT_OUT_DIR)
        sp.set_defaults(func=fn)
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
