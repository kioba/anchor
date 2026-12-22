"""Unit tests for ``gate.py``; run with ``python3 -m unittest discover -s scripts/metrics -p 'test_*.py'``."""

import contextlib
import io
import json
import os
import tempfile
import unittest

import gate

ALL_SUCCESS = "scope=success,build=success,bench=success"
NOTHING_WANTED = "scope=success,build=skipped,bench=skipped"


def result(key, verdict, gated=True):
  """Builds one ``bench.json`` result record."""
  return {
    "key": key,
    "gated": gated,
    "verdict": verdict,
    "time": {"base": 100.0, "head": 100.0, "ratio": 1.0, "verdict": "OK"},
    "alloc": {"base": 24.0, "head": 24.0, "delta": 0.0, "verdict": verdict},
  }


class GateTest(unittest.TestCase):
  """Runs ``gate.main`` on generated ``bench.json`` files and inspects the verdict and report."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)

  def path(self, name):
    """Returns a path inside the temporary directory."""
    return os.path.join(self.tmp.name, name)

  def run_gate(self, results=(), status="compared", labels="", enforce="false", event="pull_request",
               bench_wanted="true", jobs=ALL_SUCCESS):
    """Writes the inputs, runs the gate and returns ``(exit status, verdict, report, stdout)``."""
    bench_json = {"status": status, "sources_changed": False, "env": {}, "thresholds": {}, "results": list(results)}
    with open(self.path("bench.json"), "w", encoding="utf-8") as handle:
      json.dump(bench_json, handle)
    with open(self.path("bench.md"), "w", encoding="utf-8") as handle:
      handle.write("### Benchmarks\n")
    argv = [
      "--bench", self.path("bench.json"), "--bench-md", self.path("bench.md"), "--labels", labels,
      "--enforce", enforce, "--event", event, "--bench-wanted", bench_wanted, "--results", jobs,
      "--base", "1a2b3c4d5e", "--head", "5d6e7f8a9b",
      "--out-md", self.path("report.md"), "--out-verdict", self.path("verdict.txt"),
    ]
    stdout = io.StringIO()
    with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(io.StringIO()):
      status = gate.main(argv)
    if status != 0:
      return status, None, None, stdout.getvalue()
    with open(self.path("verdict.txt"), encoding="utf-8") as handle:
      verdict = handle.read().strip()
    with open(self.path("report.md"), encoding="utf-8") as handle:
      report = handle.read()
    return status, verdict, report, stdout.getvalue()

  def test_shadow_mode_gated_fail_passes_with_would_fail_headline(self):
    status, verdict, report, stdout = self.run_gate([result("ReduceBenchmark.reduce", "FAIL")])
    self.assertEqual(0, status)
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS (shadow mode: would FAIL)\n"))
    self.assertIn("base 1a2b3c4 vs head 5d6e7f8", report)
    self.assertIn("::warning::", stdout)

  def test_enforced_gated_fail_fails(self):
    _, verdict, report, stdout = self.run_gate([result("ReduceBenchmark.reduce", "FAIL")], enforce="true")
    self.assertEqual("fail", verdict)
    self.assertTrue(report.startswith("## Library metrics: FAIL\n"))
    self.assertIn("::error::", stdout)

  def test_enforced_gated_fail_with_label_passes_with_note(self):
    _, verdict, report, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "FAIL")], enforce="true", labels="documentation,perf-regression-accepted"
    )
    self.assertEqual("pass", verdict)
    self.assertIn("Label `perf-regression-accepted` accepts the benchmark FAIL of `ReduceBenchmark.reduce`.", report)

  def test_ungated_fail_passes_with_warn_headline(self):
    _, verdict, report, _ = self.run_gate(
      [result("ContainerViewModelBenchmark.executeRoundTrip", "FAIL", gated=False)], enforce="true"
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: WARN\n"))

  def test_benchmark_job_failure_fails_even_in_shadow_mode(self):
    _, verdict, report, stdout = self.run_gate(
      status="skipped", jobs="scope=success,build=success,bench=failure"
    )
    self.assertEqual("fail", verdict)
    self.assertTrue(report.startswith("## Library metrics: FAIL\n"))
    self.assertIn("Infrastructure failure", report)
    self.assertIn("::error::", stdout)

  def test_workflow_dispatch_never_blocks_on_thresholds(self):
    _, verdict, report, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "FAIL")], enforce="true", event="workflow_dispatch"
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS (drift report: would FAIL on a PR)\n"))
    self.assertNotIn("shadow mode", report)

  def test_nothing_wanted_passes_with_nothing_to_measure(self):
    _, verdict, report, _ = self.run_gate(status="skipped", bench_wanted="false", jobs=NOTHING_WANTED)
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS (nothing to measure)\n"))

  def test_scope_failure_fails(self):
    _, verdict, _, _ = self.run_gate(status="skipped", bench_wanted="false",
                                     jobs="scope=failure,build=skipped,bench=skipped")
    self.assertEqual("fail", verdict)

  def test_head_build_failure_fails(self):
    _, verdict, _, _ = self.run_gate(status="skipped", jobs="scope=success,build=failure,bench=skipped")
    self.assertEqual("fail", verdict)

  def test_lost_results_fail(self):
    _, verdict, report, _ = self.run_gate(status="skipped")
    self.assertEqual("fail", verdict)
    self.assertIn("could not be downloaded", report)

  def test_empty_head_results_fail(self):
    _, verdict, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "REMOVED")])
    self.assertEqual("fail", verdict)
    self.assertIn("produced no head results", report)

  def test_head_without_benchmarks_passes(self):
    _, verdict, report, _ = self.run_gate(status="no-benchmarks")
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS\n"))

  def test_clean_comparison_passes(self):
    _, verdict, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "OK")], enforce="true")
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS\n"))

  def test_malformed_results_exit_with_two(self):
    status, _, _, _ = self.run_gate(jobs="scope=success")
    self.assertEqual(2, status)


if __name__ == "__main__":
  unittest.main()
