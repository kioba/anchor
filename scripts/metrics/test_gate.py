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


def size_result(artifact, verdict, head=1024):
  """Builds one ``size.json`` result record."""
  return {"key": f"anchor/{artifact}", "artifact": artifact, "module": "anchor", "base": 1024, "head": head,
          "delta": None, "verdict": verdict}


class GateTest(unittest.TestCase):
  """Runs ``gate.main`` on generated ``bench.json`` files and inspects the verdict and report."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)

  def path(self, name):
    """Returns a path inside the temporary directory."""
    return os.path.join(self.tmp.name, name)

  def run_gate(self, results=(), status="compared", labels="", enforce="false", event="pull_request",
               bench_wanted="true", jobs=ALL_SUCCESS, sizes=None, size_status=None, size_wanted="false",
               contract="### Contract changes\n\nnone\n"):
    """Writes the inputs, runs the gate and returns ``(exit status, verdict, report, stdout)``."""
    bench_json = {"status": status, "sources_changed": False, "env": {}, "thresholds": {}, "results": list(results)}
    if size_status is None:
      size_status = "skipped" if sizes is None else "compared"
    size_json = {"status": size_status, "thresholds": {}, "results": list(sizes or ()), "totals": []}
    for name, content in (
      ("bench.json", json.dumps(bench_json)), ("bench.md", "### Benchmarks\n"),
      ("size.json", json.dumps(size_json)), ("size.md", "### Artifact sizes\n"),
      ("contract.md", contract),
    ):
      with open(self.path(name), "w", encoding="utf-8") as handle:
        handle.write(content)
    argv = [
      "--bench", self.path("bench.json"), "--bench-md", self.path("bench.md"),
      "--size", self.path("size.json"), "--size-md", self.path("size.md"),
      "--contract-md", self.path("contract.md"), "--labels", labels,
      "--enforce", enforce, "--event", event, "--bench-wanted", bench_wanted, "--size-wanted", size_wanted,
      "--results", jobs,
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

  def test_shadow_mode_size_fail_passes_with_would_fail_headline(self):
    status, verdict, report, stdout = self.run_gate(
      [result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor-desktop.jar", "FAIL")], size_wanted="true"
    )
    self.assertEqual(0, status)
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS (shadow mode: would FAIL)\n"))
    self.assertIn("would FAIL when enforced: anchor-desktop.jar", stdout)
    self.assertIn("benchmark and size thresholds are reported", report)

  def test_enforced_size_fail_fails(self):
    _, verdict, report, stdout = self.run_gate(
      sizes=[size_result("anchor-desktop.jar", "FAIL")], size_wanted="true", bench_wanted="false",
      jobs="scope=success,build=success,bench=skipped", enforce="true",
    )
    self.assertEqual("fail", verdict)
    self.assertTrue(report.startswith("## Library metrics: FAIL\n"))
    self.assertIn("::error::metrics: FAIL beyond the thresholds: anchor-desktop.jar", stdout)

  def test_enforced_size_fail_with_size_label_passes_with_note(self):
    _, verdict, report, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor-desktop.jar", "FAIL")], size_wanted="true",
      enforce="true", labels="size-increase-accepted",
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: WARN\n"))
    self.assertIn("Label `size-increase-accepted` accepts the size FAIL of `anchor-desktop.jar`.", report)

  def test_perf_label_does_not_accept_a_size_fail(self):
    _, verdict, _, _ = self.run_gate(
      sizes=[size_result("anchor-desktop.jar", "FAIL")], size_wanted="true", enforce="true",
      labels="perf-regression-accepted",
    )
    self.assertEqual("fail", verdict)

  def test_size_label_does_not_accept_a_benchmark_fail(self):
    _, verdict, _, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "FAIL")], enforce="true", labels="size-increase-accepted"
    )
    self.assertEqual("fail", verdict)

  def test_size_warn_gives_warn_headline(self):
    _, verdict, report, stdout = self.run_gate(
      [result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor.jar", "WARN")], size_wanted="true"
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: WARN\n"))
    self.assertIn("::warning::metrics: anchor.jar", stdout)

  def test_size_only_run_passes_when_every_artifact_is_ok(self):
    _, verdict, report, _ = self.run_gate(
      sizes=[size_result("anchor.jar", "OK")], size_wanted="true", bench_wanted="false",
      status="skipped", jobs="scope=success,build=success,bench=skipped",
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS\n"))

  def test_size_wanted_head_build_failure_fails(self):
    _, verdict, report, _ = self.run_gate(
      status="skipped", bench_wanted="false", size_wanted="true", jobs="scope=success,build=failure,bench=skipped"
    )
    self.assertEqual("fail", verdict)
    self.assertIn("the head build ended with `failure`", report)

  def test_lost_sizes_fail(self):
    _, verdict, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "OK")], size_wanted="true")
    self.assertEqual("fail", verdict)
    self.assertIn("artifact sizes could not be downloaded", report)

  def test_empty_head_sizes_fail(self):
    _, verdict, report, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor.jar", "REMOVED", head=None)],
      size_wanted="true",
    )
    self.assertEqual("fail", verdict)
    self.assertIn("listed no published artifacts", report)

  def test_workflow_dispatch_size_fail_is_a_drift_report(self):
    _, verdict, report, _ = self.run_gate(
      [result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor.jar", "FAIL")], size_wanted="true",
      enforce="true", event="workflow_dispatch",
    )
    self.assertEqual("pass", verdict)
    self.assertTrue(report.startswith("## Library metrics: PASS (drift report: would FAIL on a PR)\n"))

  def test_report_orders_benchmarks_sizes_contract_and_footer(self):
    _, _, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "OK")], sizes=[size_result("anchor.jar", "OK")],
                                    size_wanted="true")
    markers = ("### Benchmarks", "### Artifact sizes", "### Contract changes", "Artifact sizes: FAIL when",
               "`size-increase-accepted`")
    positions = [report.index(marker) for marker in markers]
    self.assertEqual(sorted(positions), positions)

  def test_oversized_contract_diff_is_dropped_and_the_footer_kept(self):
    contract = (
      "### Contract changes\n\n| File | + | − |\n|---|---:|---:|\n| `anchor/api/anchor.klib.api` | 2000 | 0 |\n\n"
      "<details><summary>diff</summary>\n\n````diff\n" + "+x" * 40000 + "\n````\n\n</details>\n"
    )
    _, _, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "OK")], contract=contract)
    self.assertLess(len(report.encode("utf-8")), 60000)
    self.assertIn("| `anchor/api/anchor.klib.api` | 2000 | 0 |", report)
    self.assertIn("The diff is omitted", report)
    self.assertNotIn("<details>", report)
    self.assertNotIn("````", report)
    self.assertIn("`size-increase-accepted`", report)

  def test_contract_diff_that_fits_is_kept(self):
    contract = "### Contract changes\n\n<details><summary>diff</summary>\n\n````diff\n+x\n````\n\n</details>\n"
    _, _, report, _ = self.run_gate([result("ReduceBenchmark.reduce", "OK")], contract=contract)
    self.assertIn("````diff\n+x\n````", report)

  def test_malformed_results_exit_with_two(self):
    status, _, _, _ = self.run_gate(jobs="scope=success")
    self.assertEqual(2, status)


  def test_malformed_size_json_exits_with_two(self):
    with open(self.path("bad.json"), "w", encoding="utf-8") as handle:
      handle.write("{}")
    self.run_gate([result("ReduceBenchmark.reduce", "OK")])
    argv = [
      "--bench", self.path("bench.json"), "--bench-md", self.path("bench.md"), "--size", self.path("bad.json"),
      "--size-md", self.path("size.md"), "--contract-md", self.path("contract.md"), "--enforce", "false",
      "--event", "pull_request", "--bench-wanted", "true", "--size-wanted", "true", "--results", ALL_SUCCESS,
      "--out-md", self.path("report.md"), "--out-verdict", self.path("verdict.txt"),
    ]
    with contextlib.redirect_stderr(io.StringIO()):
      self.assertEqual(2, gate.main(argv))


if __name__ == "__main__":
  unittest.main()
