"""Unit tests for ``bench.py``; run with ``python3 -m unittest discover -s scripts/metrics -p 'test_*.py'``."""

import contextlib
import io
import json
import os
import tempfile
import unittest

import bench

PREFIX = "dev.kioba.anchor.benchmark."


def jmh_entry(name, time, alloc=None, params=None, alloc_key="gc.alloc.rate.norm"):
  """Builds one JMH ``-rf json`` result with a time score and, optionally, a B/op score."""
  entry = {
    "jmhVersion": "1.37",
    "benchmark": PREFIX + name,
    "mode": "avgt",
    "params": params or {},
    "primaryMetric": {"score": time, "scoreUnit": "ns/op"},
    "secondaryMetrics": {},
  }
  if not entry["params"]:
    del entry["params"]
  if alloc is not None:
    entry["secondaryMetrics"][alloc_key] = {"score": alloc, "scoreUnit": "B/op"}
  return entry


class BenchTest(unittest.TestCase):
  """Runs ``bench.main`` on generated round files and inspects its JSON report."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)
    self.dir = os.path.join(self.tmp.name, "in")
    os.mkdir(self.dir)

  def write_rounds(self, side, rounds):
    """Writes ``<side>-<n>.json`` for each round; ``rounds`` is a list of entry lists."""
    for number, entries in enumerate(rounds, start=1):
      with open(os.path.join(self.dir, f"{side}-{number}.json"), "w", encoding="utf-8") as handle:
        json.dump(entries, handle)

  def write_series(self, name, base_times, head_times, base_allocs=None, head_allocs=None, params=None):
    """Writes one benchmark key with one value per round on each side."""
    base_allocs = base_allocs or [None] * len(base_times)
    head_allocs = head_allocs or [None] * len(head_times)
    self.write_rounds("base", [[jmh_entry(name, t, a, params)] for t, a in zip(base_times, base_allocs)])
    self.write_rounds("head", [[jmh_entry(name, t, a, params)] for t, a in zip(head_times, head_allocs)])

  def run_bench(self, indir=None, ungated="ContainerViewModelBenchmark"):
    """Runs the comparator and returns ``(exit status, report)``."""
    out_json = os.path.join(self.tmp.name, "bench.json")
    out_md = os.path.join(self.tmp.name, "bench.md")
    argv = [
      "--in", indir or self.dir, "--ungated", ungated, "--sources-changed", "false",
      "--json", out_json, "--md", out_md,
    ]
    with contextlib.redirect_stderr(io.StringIO()):
      status = bench.main(argv)
    if status != 0:
      return status, None
    with open(out_json, encoding="utf-8") as handle:
      return status, json.load(handle)

  def only_result(self):
    """Runs the comparator and returns the single result record."""
    status, report = self.run_bench()
    self.assertEqual(0, status)
    self.assertEqual(1, len(report["results"]))
    return report["results"][0]

  def test_identical_sides_are_ok(self):
    times = [100.0, 101.0, 99.0, 100.5, 100.2]
    allocs = [96.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, allocs, allocs)
    result = self.only_result()
    self.assertEqual("OK", result["time"]["verdict"])
    self.assertEqual("OK", result["alloc"]["verdict"])
    self.assertEqual("OK", result["verdict"])

  def test_allocation_growth_in_every_round_fails(self):
    times = [100.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, [96.0] * 5, [120.0] * 5)
    result = self.only_result()
    self.assertEqual("FAIL", result["alloc"]["verdict"])
    self.assertEqual("FAIL", result["verdict"])
    self.assertAlmostEqual(24.0, result["alloc"]["delta"])

  def test_one_byte_allocation_jitter_is_ok(self):
    times = [100.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, [96, 97, 95, 96, 97], [97, 95, 96, 97, 96])
    self.assertEqual("OK", self.only_result()["alloc"]["verdict"])

  def test_allocation_median_growth_with_overlap_warns(self):
    times = [100.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, [96, 96, 96, 96, 110], [100, 106, 106, 106, 106])
    result = self.only_result()
    self.assertEqual("WARN", result["alloc"]["verdict"])
    self.assertAlmostEqual(10.0, result["alloc"]["delta"])

  def test_time_growth_with_complete_separation_fails(self):
    self.write_series("ReduceBenchmark.reduce", [100, 101, 99, 100, 102], [160, 161, 159, 162, 160])
    result = self.only_result()
    self.assertEqual("FAIL", result["time"]["verdict"])
    self.assertEqual("FAIL", result["verdict"])

  def test_time_growth_with_overlap_is_not_fail(self):
    self.write_series("ReduceBenchmark.reduce", [100, 101, 99, 100, 102], [160, 161, 100, 162, 160])
    result = self.only_result()
    self.assertNotEqual("FAIL", result["time"]["verdict"])
    self.assertEqual("OK", result["time"]["verdict"])

  def test_moderate_time_growth_with_separation_warns(self):
    self.write_series("ReduceBenchmark.reduce", [100, 101, 99, 100, 102], [120, 121, 119, 122, 120])
    self.assertEqual("WARN", self.only_result()["time"]["verdict"])

  def test_time_reduction_with_separation_improves(self):
    self.write_series("ReduceBenchmark.reduce", [100, 101, 99, 100, 102], [80, 81, 79, 82, 80])
    result = self.only_result()
    self.assertEqual("IMPROVED", result["time"]["verdict"])
    self.assertEqual("IMPROVED", result["verdict"])

  def test_allocation_growth_of_exactly_sixteen_bytes_fails(self):
    times = [100.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, [96.0] * 5, [112.0] * 5)
    self.assertEqual("FAIL", self.only_result()["alloc"]["verdict"])

  def test_allocation_growth_just_under_sixteen_bytes_warns(self):
    times = [100.0] * 5
    self.write_series("ReduceBenchmark.reduce", times, times, [96.0] * 5, [111.99] * 5)
    self.assertEqual("WARN", self.only_result()["alloc"]["verdict"])

  def test_relative_allocation_threshold_warns_below_five_percent(self):
    times = [100.0] * 5
    self.write_series("StartupBenchmark.startup", times, times, [1000.0] * 5, [1040.0] * 5)
    self.assertEqual("WARN", self.only_result()["alloc"]["verdict"])

  def test_relative_allocation_threshold_fails_at_five_percent(self):
    times = [100.0] * 5
    self.write_series("StartupBenchmark.startup", times, times, [1000.0] * 5, [1050.0] * 5)
    self.assertEqual("FAIL", self.only_result()["alloc"]["verdict"])

  def test_time_ratio_of_exactly_one_and_a_half_with_separation_fails(self):
    self.write_series("ReduceBenchmark.reduce", [100.0] * 5, [150.0] * 5)
    self.assertEqual("FAIL", self.only_result()["time"]["verdict"])

  def test_time_ratio_just_under_one_and_a_half_with_separation_warns(self):
    self.write_series("ReduceBenchmark.reduce", [100.0] * 5, [149.9] * 5)
    self.assertEqual("WARN", self.only_result()["time"]["verdict"])

  def test_time_tie_between_slowest_base_and_fastest_head_is_ok(self):
    self.write_series("ReduceBenchmark.reduce", [100, 100, 100, 100, 150], [150.0] * 5)
    result = self.only_result()
    self.assertAlmostEqual(1.5, result["time"]["ratio"])
    self.assertEqual("OK", result["time"]["verdict"])

  def test_nan_allocation_score_exits_with_two(self):
    self.write_series("ReduceBenchmark.reduce", [100.0] * 2, [100.0] * 2, [24.0] * 2, [float("nan")] * 2)
    status, _ = self.run_bench()
    self.assertEqual(2, status)

  def test_zero_base_time_exits_with_two(self):
    self.write_series("ReduceBenchmark.reduce", [0.0] * 2, [100.0] * 2)
    status, _ = self.run_bench()
    self.assertEqual(2, status)

  def test_one_sided_keys_are_new_or_removed(self):
    self.write_rounds("base", [[jmh_entry("Old.run", 10, 8), jmh_entry("Same.run", 10, 8)]] * 3)
    self.write_rounds("head", [[jmh_entry("New.run", 10, 8), jmh_entry("Same.run", 10, 8)]] * 3)
    status, report = self.run_bench()
    self.assertEqual(0, status)
    verdicts = {r["key"]: r["verdict"] for r in report["results"]}
    self.assertEqual({"New.run": "NEW", "Old.run": "REMOVED", "Same.run": "OK"}, verdicts)

  def test_dotted_allocation_metric_is_parsed(self):
    self.write_rounds("base", [[jmh_entry("Reduce.run", 10, 24, alloc_key="\u00b7gc.alloc.rate.norm")]] * 3)
    self.write_rounds("head", [[jmh_entry("Reduce.run", 10, 24, alloc_key="\u00b7gc.alloc.rate.norm")]] * 3)
    result = self.only_result()
    self.assertEqual(24, result["alloc"]["base"])
    self.assertEqual("OK", result["alloc"]["verdict"])

  def test_params_are_part_of_the_key(self):
    times = [50.0] * 3
    self.write_series("SignalBenchmark.post", times, times, params={"mode": "live"})
    self.assertEqual("SignalBenchmark.post[mode=live]", self.only_result()["key"])

  def test_report_only_key_is_not_gated(self):
    times = [50.0] * 3
    self.write_series("ContainerViewModelBenchmark.executeRoundTrip", times, times)
    self.assertFalse(self.only_result()["gated"])

  def test_status_reflects_missing_inputs(self):
    status, report = self.run_bench(indir=os.path.join(self.tmp.name, "missing"))
    self.assertEqual(0, status)
    self.assertEqual("skipped", report["status"])

    self.write_rounds("head", [[jmh_entry("Reduce.run", 10, 24)]] * 2)
    status, report = self.run_bench()
    self.assertEqual("no-baseline", report["status"])
    self.assertEqual(["NEW"], [r["verdict"] for r in report["results"]])
    self.assertEqual(10, report["results"][0]["time"]["head"])

    with open(os.path.join(self.dir, "no-benchmarks.txt"), "w", encoding="utf-8") as handle:
      handle.write("no benchmarks in this tree\n")
    status, report = self.run_bench()
    self.assertEqual("no-benchmarks", report["status"])

  def test_malformed_input_exits_with_two(self):
    with open(os.path.join(self.dir, "head-1.json"), "w", encoding="utf-8") as handle:
      handle.write("{not json")
    status, _ = self.run_bench()
    self.assertEqual(2, status)

  def test_markdown_table_marks_report_only_rows(self):
    self.write_rounds("base", [[jmh_entry("ContainerViewModelBenchmark.x", 50, 10), jmh_entry("Reduce.run", 50, 24)]] * 3)
    self.write_rounds("head", [[jmh_entry("ContainerViewModelBenchmark.x", 50, 10), jmh_entry("Reduce.run", 50, 24)]] * 3)
    status, _ = self.run_bench()
    self.assertEqual(0, status)
    with open(os.path.join(self.tmp.name, "bench.md"), encoding="utf-8") as handle:
      text = handle.read()
    self.assertIn("### Benchmarks", text)
    self.assertIn("| `ContainerViewModelBenchmark.x` (report-only) | 50 ns | 50 ns | +0.0% | 10 B | 10 B | +0 B | OK |", text)
    self.assertIn("| `Reduce.run` | 50 ns |", text)


if __name__ == "__main__":
  unittest.main()
