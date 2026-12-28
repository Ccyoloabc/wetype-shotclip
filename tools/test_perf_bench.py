import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import perf_bench  # noqa: E402


ANDROID10_MEMINFO = """
Applications Memory Usage (in Kilobytes):
Uptime: 1234567 Realtime: 2345678

** MEMINFO in pid 12345 [com.tencent.wetype:hld] **
                   Pss  Private  Private  SwapPss     Heap     Heap     Heap
                 Total    Dirty    Clean    Dirty     Size    Alloc     Free
                ------   ------   ------   ------   ------   ------   ------
  Native Heap    42120    42000       20     1200    65536    48123    17412
  Dalvik Heap    18450    18300       40      100    24576    19200     5376
        Stack     1120     1120        0        0
       Cursor        0        0        0        0
     Graphics    16384    16384        0        0
         Code    28000    12000    15800        0
        Other     5120     4000     1000        0
        TOTAL   111194    93804    16860     1300    90112    67323    22788

 App Summary
                       Pss(KB)
                        ------
           Java Heap:    18450
         Native Heap:    42120
                Code:    28000
               Stack:     1120
            Graphics:    16384
       Private Other:     5120
              System:        0

               TOTAL:   111194       TOTAL SWAP PSS:     1300

 SQL
         MEMORY_USED:     1024
"""

ANDROID17_MEMINFO = """
Applications Memory Usage (in Kilobytes):
Uptime: 999999 Realtime: 1999999

** MEMINFO in pid 23456 [com.tencent.wetype] **
                   Pss  Private  Private  SwapPss      Rss     Heap     Heap     Heap
                 Total    Dirty    Clean    Dirty    Total     Size    Alloc     Free
                ------   ------   ------   ------   ------   ------   ------   ------
  Native Heap    31000    30500       50      200    33000    50000    32000    18000
  Dalvik Heap    14000    13800       20       50    17000    22000    14500     7500
        Stack      900      900        0        0      920
     Graphics    12000    12000        0        0    12000
         Code    24000    10000    13500        0    52000
        Other     4100     3500      500        0     6080
        TOTAL    86000    70700    14070      250   121000    72000    46500    25500

 App Summary
                       Pss(KB)                        Rss(KB)
                        ------                         ------
           Java Heap:    14000                          17000
         Native Heap:    31000                          33000
                Code:    24000                          52000
               Stack:      900                            920
            Graphics:    12000                          12000
       Private Other:     4100
              System:        0

           TOTAL PSS:    86000            TOTAL RSS:   121000       TOTAL SWAP PSS:      250

 SQL
         MEMORY_USED:      768
"""


class PerfBenchTest(unittest.TestCase):
    def test_parse_meminfo_android10_and_android17(self):
        snap10 = perf_bench.parse_meminfo(ANDROID10_MEMINFO)
        self.assertEqual(snap10.total_pss_kb, 111194)
        self.assertEqual(snap10.total_rss_kb, 0)
        self.assertEqual(snap10.java_heap_kb, 18450)
        self.assertEqual(snap10.native_heap_kb, 42120)
        self.assertEqual(snap10.code_kb, 28000)
        self.assertEqual(snap10.graphics_kb, 16384)
        self.assertEqual(snap10.stack_kb, 1120)
        self.assertEqual(snap10.private_other_kb, 5120)
        self.assertEqual(snap10.sqlite_kb, 1024)

        snap17 = perf_bench.parse_meminfo(ANDROID17_MEMINFO)
        self.assertEqual(snap17.total_pss_kb, 86000)
        self.assertEqual(snap17.total_rss_kb, 121000)
        self.assertEqual(snap17.java_heap_kb, 14000)
        self.assertEqual(snap17.native_heap_kb, 31000)
        self.assertEqual(snap17.code_kb, 24000)
        self.assertEqual(snap17.graphics_kb, 12000)
        self.assertEqual(snap17.stack_kb, 900)
        self.assertEqual(snap17.private_other_kb, 4100)
        self.assertEqual(snap17.sqlite_kb, 768)

    def test_parse_shotclip_logs_preserves_existing_timing_fields(self):
        lines = [
            "12-28 03:00:01.000  1234  5678 I ShotClip: TIMING route=lan lan_ms=110 file_age_ms=10200 total_ms=125",
            "12-28 03:00:02.000  1234  5678 I ShotClip: PERF_SHOT_STAGE stage=inotify elapsed_ms=1000 wall_ms=2000 name=Screenshot_1.jpg file_mtime_age_ms=100 date_added_age_ms=-1 date_mod_age_ms=-1 thread=FileObserver",
            "12-28 03:00:03.000  1234  5678 I OtherTag: ignored foo=bar",
        ]
        parsed = perf_bench.parse_shotclip_logs(lines)
        self.assertEqual(len(parsed), 2)
        self.assertEqual(parsed[0]["kind"], "TIMING")
        self.assertEqual(parsed[0]["route"], "lan")
        self.assertEqual(parsed[0]["lan_ms"], "110")
        self.assertEqual(parsed[0]["file_age_ms"], "10200")
        self.assertEqual(parsed[0]["total_ms"], "125")
        self.assertEqual(parsed[1]["kind"], "PERF_SHOT_STAGE")
        self.assertEqual(parsed[1]["stage"], "inotify")
        self.assertEqual(parsed[1]["file_mtime_age_ms"], "100")

    def test_compute_median_rejects_insufficient_samples(self):
        with self.assertRaises(ValueError):
            perf_bench.compute_median([100.0, 120.0], min_count=3)
        self.assertEqual(perf_bench.compute_median([3200.0, 2900.0, 4100.0], min_count=3), 3200.0)
        ten = [10, 20, 30, 40, 50, 60, 70, 80, 90, 100]
        self.assertEqual(perf_bench.compute_median(ten, min_count=10), 55.0)

    def test_ensure_wetype_default_ime_restores_short_id(self):
        calls = []

        def fake_run(cmd):
            calls.append(cmd)
            if "settings" in cmd and "get" in cmd:
                return 0, "com.sohu.inputmethod.sogou/.SogouIME\n", ""
            return 0, "Input method selected\n", ""

        ok = perf_bench.ensure_wetype_default_ime("SER123", run_cmd=fake_run)
        self.assertTrue(ok)
        self.assertIn(
            ["adb", "-s", "SER123", "shell", "ime", "enable", perf_bench.WETYPE_IME_ID],
            calls,
        )
        self.assertIn(
            ["adb", "-s", "SER123", "shell", "ime", "set", perf_bench.WETYPE_IME_ID],
            calls,
        )
        for c in calls:
            joined = " ".join(c)
            self.assertNotIn("com.tencent.wetype/com.tencent.wetype.plugin.hld.WxHldService", joined)


if __name__ == "__main__":
    unittest.main()
