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
_NO_PROCESS_RE = re.compile(r"No process found for:", re.IGNORECASE)


@dataclass
class MemSnapshot:
    total_pss_kb: int | None = 0
    total_rss_kb: int | None = 0
    java_heap_kb: int | None = 0
    native_heap_kb: int | None = 0
    code_kb: int | None = 0
    graphics_kb: int | None = 0
    stack_kb: int | None = 0
    private_other_kb: int | None = 0
    sqlite_kb: int | None = 0
    process_found: bool = True
    status: str = "ok"


def _missing_mem_snapshot() -> MemSnapshot:
    return MemSnapshot(
        total_pss_kb=None,
        total_rss_kb=None,
        java_heap_kb=None,
        native_heap_kb=None,
        code_kb=None,
        graphics_kb=None,
        stack_kb=None,
        private_other_kb=None,
        sqlite_kb=None,
        process_found=False,
        status="not_running",
    )


def parse_meminfo(text: str) -> MemSnapshot:
    """Parse Android 10 (MIUI 12) and Android 17 (HyperOS 4) dumpsys meminfo text.

    When the target process is not running (e.g. 'No process found for: ...' or
    no TOTAL meminfo lines), returns a missing snapshot (process_found=False,
    status='not_running', numeric fields None) instead of recording zeros.
    """
    if not text or _NO_PROCESS_RE.search(text):
        return _missing_mem_snapshot()

    values: dict[str, int] = {}
    any_matched = False
    for field, pat in _SUMMARY_INT_PATTERNS.items():
        m = pat.search(text)
        if m:
            values[field] = int(m.group(1))
            any_matched = True
        else:
            values[field] = 0

    m_pss = _TOTAL_PSS_RE.search(text)
    m_rss = _TOTAL_RSS_RE.search(text)
    total_pss = int(m_pss.group(1)) if m_pss else 0
    total_rss = int(m_rss.group(1)) if m_rss else 0
    has_total = bool(m_pss or m_rss)

    if total_pss == 0:
        m_colon = _TOTAL_COLON_RE.search(text)
        if m_colon:
            total_pss = int(m_colon.group(1))
            has_total = True

    m_table = _TABLE_TOTAL_RE.search(text)
    if m_table:
        has_total = True
        if total_pss == 0:
            total_pss = int(m_table.group(1))
        if total_rss == 0 and m_table.group(2) is not None and "Rss" in text:
            total_rss = int(m_table.group(2))

    if not has_total and not any_matched:
        return _missing_mem_snapshot()

    return MemSnapshot(
        total_pss_kb=total_pss,
        total_rss_kb=total_rss,
        process_found=True,
        status="ok",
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


def _optional_median(samples: list[float | None], min_count: int) -> float | None:
    valid = [s for s in samples if s is not None]
    if len(valid) < min_count:
        return None
    return compute_median(valid, min_count)


def compute_meminfo_trial_metrics(b1: MemSnapshot, b2: MemSnapshot) -> dict:
    """Compute per-trial memory metrics without coercing missing processes to 0."""
    b1_ok = b1.process_found and b1.total_pss_kb is not None
    b2_ok = b2.process_found and b2.total_pss_kb is not None

    b1_pss = float(b1.total_pss_kb) if b1_ok else None
    hld_pss = float(b2.total_pss_kb) if b2_ok else None

    if b1_ok and b2_ok:
        combined: float | None = float(b1.total_pss_kb + (b2.total_rss_kb or 0))
        dual_pss: float | None = float(b1.total_pss_kb + b2.total_pss_kb)
    else:
        combined = None
        dual_pss = None

    return {
        "b1_main_idle_pss_kb": b1_pss,
        "b1_status": b1.status,
        "combined_kb": combined,
        "dual_pss_kb": dual_pss,
        "hld_shown_pss_kb": hld_pss,
    }


def summarize_meminfo_trials(
    trials_snaps: list[tuple[MemSnapshot, MemSnapshot, MemSnapshot]],
    min_count: int,
) -> dict:
    """Summarize meminfo trials; keeps missing B1 / combined as None rather than 0."""
    b1_samples: list[float | None] = []
    combined_samples: list[float | None] = []
    dual_pss_samples: list[float | None] = []
    hld_shown_samples: list[float | None] = []
    raw_trials: list[dict] = []

    for idx, (b1, b2, b3) in enumerate(trials_snaps, start=1):
        m = compute_meminfo_trial_metrics(b1, b2)
        b1_samples.append(m["b1_main_idle_pss_kb"])
        combined_samples.append(m["combined_kb"])
        dual_pss_samples.append(m["dual_pss_kb"])
        hld_shown_samples.append(m["hld_shown_pss_kb"])
        raw_trials.append(
            {
                "trial": idx,
                "b1_main_idle": asdict(b1),
                "b2_hld_shown": asdict(b2),
                "b3_hld_hidden": asdict(b3),
            }
        )

    b1_valid_count = sum(1 for v in b1_samples if v is not None)
    if b1_valid_count == len(b1_samples) and b1_valid_count > 0:
        b1_status = "ok"
    elif b1_valid_count == 0:
        b1_status = "not_running"
    else:
        b1_status = "partial"

    combined_median = _optional_median(combined_samples, min_count)
    dual_pss_median = _optional_median(dual_pss_samples, min_count)
    hld_shown_median = _optional_median(hld_shown_samples, min_count)
    b1_median = _optional_median(b1_samples, min_count)

    if combined_median is not None:
        combined_status = "ok"
    elif b1_valid_count < min_count:
        combined_status = "missing_b1_main_idle"
    else:
        combined_status = "missing"

    return {
        "b1_main_idle_status": b1_status,
        "b1_main_idle_pss_median_kb": b1_median,
        "b1_main_idle_pss_samples_kb": b1_samples,
        "combined_status": combined_status,
        "combined_median_kb": combined_median,
        "combined_samples_kb": combined_samples,
        "dual_pss_median_kb": dual_pss_median,
        "dual_pss_samples_kb": dual_pss_samples,
        "hld_shown_pss_median_kb": hld_shown_median,
        "hld_shown_pss_samples_kb": hld_shown_samples,
        "raw": raw_trials,
    }


def _cmd_meminfo(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    trials_snaps: list[tuple[MemSnapshot, MemSnapshot, MemSnapshot]] = []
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
        trials_snaps.append((b1, b2, b3))

    summary = summarize_meminfo_trials(trials_snaps, args.trials)
    payload = {"serial": args.serial, "trials": args.trials, **summary}
    p = _write_result(out_dir, "meminfo", payload)
    if summary["combined_median_kb"] is None:
        print(
            f"meminfo combined_median=MISSING ({summary['combined_status']}), "
            f"hld_shown_pss_median={summary['hld_shown_pss_median_kb']}KB -> {p}"
        )
    else:
        print(f"meminfo combined_median={summary['combined_median_kb']:.0f}KB -> {p}")
    return 0


def measure_main_idle_pss(
    serial: str,
    trials: int = 3,
    settle_seconds: float = 10.0,
    keep_foreground: bool = False,
    run_cmd: Callable[[list[str]], tuple[int, str, str]] = _default_run_cmd,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> dict:
    """Launch WeType main app via monkey, settle to idle, and measure main process PSS."""
    samples: list[float | None] = []
    raw_trials: list[dict] = []

    for i in range(trials):
        run_cmd(["adb", "-s", serial, "shell", "am", "force-stop", WETYPE_PKG])
        if not ensure_wetype_default_ime(serial, run_cmd=run_cmd):
            raise RuntimeError(f"[trial {i + 1}] failed to restore default IME")
        run_cmd(
            [
                "adb", "-s", serial, "shell", "monkey",
                "-p", WETYPE_PKG,
                "-c", "android.intent.category.LAUNCHER", "1",
            ]
        )
        sleep_fn(2.0)
        if not keep_foreground:
            run_cmd(["adb", "-s", serial, "shell", "input", "keyevent", "KEYCODE_HOME"])
        sleep_fn(settle_seconds)
        _, txt, _ = run_cmd(["adb", "-s", serial, "shell", "dumpsys", "meminfo", WETYPE_PKG])
        snap = parse_meminfo(txt)
        pss = float(snap.total_pss_kb) if (snap.process_found and snap.total_pss_kb is not None) else None
        samples.append(pss)
        raw_trials.append({"trial": i + 1, "main_idle": asdict(snap)})

    valid_count = sum(1 for v in samples if v is not None)
    if valid_count == trials and valid_count > 0:
        status = "ok"
    elif valid_count == 0:
        status = "not_running"
    else:
        status = "partial"

    return {
        "serial": serial,
        "trials": trials,
        "settle_seconds": settle_seconds,
        "keep_foreground": keep_foreground,
        "status": status,
        "main_idle_pss_median_kb": _optional_median(samples, trials),
        "main_idle_pss_samples_kb": samples,
        "raw": raw_trials,
    }


def _cmd_main_idle(args: argparse.Namespace) -> int:
    out_dir = Path(args.out_dir)
    try:
        payload = measure_main_idle_pss(
            serial=args.serial,
            trials=args.trials,
            settle_seconds=args.settle_seconds,
            keep_foreground=args.keep_foreground,
        )
    except RuntimeError as exc:
        print(str(exc), file=sys.stderr)
        return 2
    p = _write_result(out_dir, "main-idle", payload)
    med = payload["main_idle_pss_median_kb"]
    if med is None:
        print(f"main-idle pss_median=MISSING ({payload['status']}) -> {p}")
    else:
        print(f"main-idle pss_median={med:.0f}KB -> {p}")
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
        ("main-idle", _cmd_main_idle, 3),
        ("screenshot", _cmd_screenshot, 3),
        ("typing", _cmd_typing, 10),
    ):
        sp = sub.add_parser(name)
        sp.add_argument("--serial", required=True)
        sp.add_argument("--trials", type=int, default=default_trials)
        sp.add_argument("--out-dir", default=DEFAULT_OUT_DIR)
        if name == "main-idle":
            sp.add_argument("--settle-seconds", type=float, default=10.0)
            sp.add_argument("--keep-foreground", action="store_true")
        sp.set_defaults(func=fn)
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    raise SystemExit(main())
