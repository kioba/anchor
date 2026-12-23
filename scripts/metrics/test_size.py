"""Unit tests for ``size.py``; run with ``python3 -m unittest discover -s scripts/metrics -p 'test_*.py'``."""

import argparse
import contextlib
import io
import json
import os
import tempfile
import unittest

import size

KIB = 1024


class SizeTest(unittest.TestCase):
  """Runs ``size.main`` on generated ``sizes.tsv`` files and inspects its JSON and Markdown."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)

  def path(self, name):
    """Returns a path inside the temporary directory."""
    return os.path.join(self.tmp.name, name)

  def write(self, name, rows):
    """Writes a ``sizes.tsv`` from ``(path, bytes)`` rows."""
    with open(self.path(name), "w", encoding="utf-8") as handle:
      for path, size_bytes in rows:
        handle.write(f"{path}\t{size_bytes}\n")

  def run_size(self, base=None, head=None):
    """Writes the given sides, runs ``compare`` and returns ``(exit status, report, markdown)``."""
    if base is not None:
      self.write("base.tsv", base)
    if head is not None:
      self.write("head.tsv", head)
    argv = [
      "compare", "--base", self.path("base.tsv"), "--head", self.path("head.tsv"),
      "--json", self.path("size.json"), "--md", self.path("size.md"),
    ]
    with contextlib.redirect_stderr(io.StringIO()):
      status = size.main(argv)
    if status != 0:
      return status, None, None
    with open(self.path("size.json"), encoding="utf-8") as handle:
      report = json.load(handle)
    with open(self.path("size.md"), encoding="utf-8") as handle:
      markdown = handle.read()
    return status, report, markdown

  def verdicts(self, report):
    """Maps each artifact key to its verdict."""
    return {r["key"]: r["verdict"] for r in report["results"]}

  def test_identical_sizes_are_ok(self):
    rows = [("anchor-desktop/0.1.9/anchor-desktop-0.1.9.jar", 105 * KIB)]
    status, report, markdown = self.run_size(rows, rows)
    self.assertEqual(0, status)
    self.assertEqual("compared", report["status"])
    self.assertEqual({"anchor-desktop/anchor-desktop.jar": "OK"}, self.verdicts(report))
    self.assertIn("### Artifact sizes", markdown)
    self.assertIn("| `anchor-desktop.jar` | 105.0 | 105.0 | +0.0 (+0.0%) | OK |", markdown)

  def test_twenty_kib_on_hundred_kib_warns(self):
    _, report, _ = self.run_size([("anchor/1/anchor-1.jar", 100 * KIB)], [("anchor/1/anchor-1.jar", 120 * KIB)])
    self.assertEqual({"anchor/anchor.jar": "WARN"}, self.verdicts(report))

  def test_thirty_kib_on_hundred_kib_fails(self):
    _, report, _ = self.run_size([("anchor/1/anchor-1.jar", 100 * KIB)], [("anchor/1/anchor-1.jar", 130 * KIB)])
    self.assertEqual({"anchor/anchor.jar": "FAIL"}, self.verdicts(report))

  def test_seventeen_kib_on_forty_kib_fails_on_the_absolute_floor(self):
    _, report, _ = self.run_size([("anchor/1/anchor-1.jar", 40 * KIB)], [("anchor/1/anchor-1.jar", 57 * KIB)])
    self.assertEqual({"anchor/anchor.jar": "FAIL"}, self.verdicts(report))

  def test_small_growth_below_both_warn_floors_is_ok(self):
    _, report, _ = self.run_size([("anchor/1/anchor-1.jar", 100 * KIB)], [("anchor/1/anchor-1.jar", 104 * KIB)])
    self.assertEqual({"anchor/anchor.jar": "OK"}, self.verdicts(report))

  def test_shrinking_is_ok(self):
    _, report, _ = self.run_size([("anchor/1/anchor-1.jar", 100 * KIB)], [("anchor/1/anchor-1.jar", 50 * KIB)])
    self.assertEqual({"anchor/anchor.jar": "OK"}, self.verdicts(report))

  def assert_verdicts(self, base, cases):
    """Checks the verdict of each ``(head size, expected verdict)`` pair against one base size."""
    for head, expected in cases:
      with self.subTest(base=base, head=head):
        _, report, _ = self.run_size([("anchor/1/anchor-1.jar", base)], [("anchor/1/anchor-1.jar", head)])
        self.assertEqual({"anchor/anchor.jar": expected}, self.verdicts(report))

  def test_fail_boundary_on_the_absolute_floor(self):
    self.assert_verdicts(64 * KIB, [(64 * KIB + 16 * KIB, "FAIL"), (64 * KIB + 16 * KIB - 1, "WARN")])
    self.assert_verdicts(40 * KIB, [(40 * KIB + 16 * KIB, "FAIL"), (40 * KIB + 16 * KIB - 1, "WARN")])

  def test_fail_boundary_on_the_relative_threshold(self):
    base = 1_000_000
    self.assert_verdicts(base, [(base + 250_000, "FAIL"), (base + 249_999, "WARN")])

  def test_warn_boundary_on_the_absolute_floor(self):
    self.assert_verdicts(20 * KIB, [(20 * KIB + 2 * KIB, "WARN"), (20 * KIB + 2 * KIB - 1, "OK")])

  def test_warn_boundary_on_the_relative_threshold(self):
    base = 1_000_000
    self.assert_verdicts(base, [(base + 50_000, "WARN"), (base + 49_999, "OK")])

  def test_relative_thresholds_are_exact_where_floats_round(self):
    args = argparse.Namespace(fail_bytes=10**9, fail_rel=0.5, warn_bytes=0, warn_rel=0.07)
    self.assertGreater(0.07 * 20_000, 1_400)
    self.assertEqual("WARN", size.verdict(20_000, 21_400, args))
    self.assertEqual("OK", size.verdict(20_000, 21_399, args))

  def test_version_is_stripped_so_a_version_bump_still_compares(self):
    _, report, _ = self.run_size(
      [("anchor-iosarm64/0.1.9/anchor-iosarm64-0.1.9-metadata.jar", 7296)],
      [("anchor-iosarm64/0.2.0/anchor-iosarm64-0.2.0-metadata.jar", 7296)],
    )
    self.assertEqual({"anchor-iosarm64/anchor-iosarm64-metadata.jar": "OK"}, self.verdicts(report))

  def test_new_and_removed_artifacts(self):
    _, report, markdown = self.run_size(
      [("anchor-desktop/1/anchor-desktop-1.jar", KIB), ("anchor-jvm/1/anchor-jvm-1.jar", KIB)],
      [("anchor-desktop/1/anchor-desktop-1.jar", KIB), ("anchor-android/1/anchor-android-1.aar", KIB)],
    )
    self.assertEqual(
      {
        "anchor-android/anchor-android.aar": "NEW",
        "anchor-desktop/anchor-desktop.jar": "OK",
        "anchor-jvm/anchor-jvm.jar": "REMOVED",
      },
      self.verdicts(report),
    )
    self.assertIn("| `anchor-android.aar` | - | 1.0 | - | NEW |", markdown)

  def test_missing_base_is_no_baseline(self):
    status, report, markdown = self.run_size(head=[("anchor/1/anchor-1.jar", KIB)])
    self.assertEqual(0, status)
    self.assertEqual("no-baseline", report["status"])
    self.assertEqual({"anchor/anchor.jar": "NEW"}, self.verdicts(report))
    self.assertIn("No baseline", markdown)

  def test_neither_side_is_skipped(self):
    status, report, markdown = self.run_size()
    self.assertEqual(0, status)
    self.assertEqual("skipped", report["status"])
    self.assertEqual([], report["results"])
    self.assertIn("not measured", markdown)

  def test_missing_head_reports_every_artifact_removed(self):
    _, report, _ = self.run_size(base=[("anchor/1/anchor-1.jar", KIB)])
    self.assertEqual("compared", report["status"])
    self.assertEqual({"anchor/anchor.jar": "REMOVED"}, self.verdicts(report))

  def test_module_totals_group_platform_artifacts_under_their_root(self):
    rows = [
      ("anchor/1/anchor-1.jar", KIB),
      ("anchor-desktop/1/anchor-desktop-1.jar", 2 * KIB),
      ("anchor-compose/1/anchor-compose-1.jar", KIB),
      ("anchor-compose-iosarm64/1/anchor-compose-iosarm64-1.klib", 4 * KIB),
    ]
    _, report, markdown = self.run_size(rows, rows)
    totals = {t["module"]: t["head"] for t in report["totals"]}
    self.assertEqual({"anchor": 3 * KIB, "anchor-compose": 5 * KIB}, totals)
    self.assertIn("| `anchor-compose` | 5.0 | 5.0 | +0.0 (+0.0%) |", markdown)

  def test_malformed_line_exits_with_two(self):
    with open(self.path("head.tsv"), "w", encoding="utf-8") as handle:
      handle.write("anchor-1.jar 12\n")
    status, _, _ = self.run_size(base=[("anchor/1/anchor-1.jar", KIB)])
    self.assertEqual(2, status)

  def test_duplicate_artifact_exits_with_two(self):
    rows = [("anchor/1/anchor-1.jar", KIB), ("anchor/2/anchor-2.jar", KIB)]
    status, _, _ = self.run_size(rows, rows)
    self.assertEqual(2, status)


if __name__ == "__main__":
  unittest.main()
