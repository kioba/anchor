#!/usr/bin/env python3
"""Decide the ``metrics gate`` verdict and write the PR report (plan 033, spec sections 4.4, 4.5 and 4.7).

Inputs are the ``bench.json`` and ``bench.md`` written by ``bench.py``, the
``size.json`` and ``size.md`` written by ``size.py``, the contract section
written by ``contract.sh``, the PR labels read live, the upstream job results
and the enforcement switch.

* Infrastructure failures block in every mode: ``scope`` did not succeed, or a
  measurement was wanted and the head build or the benchmark job did not succeed,
  or left no head results.
* A gated benchmark FAIL or an artifact size FAIL blocks only when enforcement is
  on and the event is a pull request. ``workflow_dispatch`` runs are drift reports
  and never block.
* The ``perf-regression-accepted`` label turns a gated benchmark FAIL into a pass
  with a note; ``size-increase-accepted`` does the same for a size FAIL.

The report is the headline, the benchmarks, the artifact sizes, the contract
changes and a footer with the thresholds.

Writes ``report.md`` and ``verdict.txt`` (``pass`` or ``fail``), prints workflow
annotations, and exits 0, or 2 on malformed input.
"""

import argparse
import json
import sys

OVERRIDE_LABEL = "perf-regression-accepted"
SIZE_OVERRIDE_LABEL = "size-increase-accepted"
RESULT_JOBS = ("scope", "build", "bench")
REPORT_LIMIT = 59000
DIFF_OMITTED = (
  "The diff is omitted to keep this report within the PR comment limit; "
  "`contract.md` in the `metrics-report` artifact has it."
)


class MalformedInput(Exception):
  """Raised when an argument or input file cannot be interpreted."""


def parse_args(argv):
  """Parses the command line."""
  parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
  parser.add_argument("--bench", required=True)
  parser.add_argument("--bench-md", required=True)
  parser.add_argument("--size", required=True)
  parser.add_argument("--size-md", required=True)
  parser.add_argument("--contract-md", required=True)
  parser.add_argument("--labels", default="")
  parser.add_argument("--enforce", required=True, choices=["true", "false"])
  parser.add_argument("--event", required=True)
  parser.add_argument("--bench-wanted", required=True, choices=["true", "false"])
  parser.add_argument("--size-wanted", required=True, choices=["true", "false"])
  parser.add_argument("--results", required=True)
  parser.add_argument("--base", default="")
  parser.add_argument("--head", default="")
  parser.add_argument("--out-md", required=True)
  parser.add_argument("--out-verdict", required=True)
  return parser.parse_args(argv)


def parse_results(text):
  """Parses ``scope=success,build=skipped,bench=skipped`` into a dictionary of job results."""
  results = {}
  for item in text.split(","):
    name, sep, value = item.strip().partition("=")
    if not sep:
      raise MalformedInput(f"--results item {item!r} is not name=value")
    results[name] = value
  missing = [job for job in RESULT_JOBS if job not in results]
  if missing:
    raise MalformedInput(f"--results is missing {', '.join(missing)}")
  return results


def load_bench(path):
  """Reads ``bench.json`` and checks the fields the gate relies on."""
  try:
    with open(path, encoding="utf-8") as handle:
      bench = json.load(handle)
    for result in bench["results"]:
      _ = (result["key"], result["gated"], result["verdict"])
    _ = (bench["status"], bench.get("thresholds") or {})
  except (OSError, ValueError, KeyError, TypeError) as error:
    raise MalformedInput(f"{path}: {error!r}") from error
  return bench


def load_size(path):
  """Reads ``size.json`` and checks the fields the gate relies on."""
  try:
    with open(path, encoding="utf-8") as handle:
      size = json.load(handle)
    for result in size["results"]:
      _ = (result["key"], result["artifact"], result["head"], result["verdict"])
    _ = (size["status"], size.get("thresholds") or {})
  except (OSError, ValueError, KeyError, TypeError) as error:
    raise MalformedInput(f"{path}: {error!r}") from error
  return size


def infra_failures(results, bench_wanted, bench, size_wanted, size):
  """Returns a description of each infrastructure failure; empty when there is none.

  A benchmark job that succeeded but left no head results to compare also counts,
  and so does a head build that left no artifact sizes, so a lost artifact or an
  empty run cannot turn into a silent pass.
  """
  failures = []
  if results["scope"] != "success":
    failures.append(f"the scope job ended with `{results['scope']}`")
  if (bench_wanted or size_wanted) and results["build"] != "success":
    failures.append(f"the head build ended with `{results['build']}`")
  if size_wanted and results["build"] == "success":
    if size["status"] == "skipped":
      failures.append("the head build succeeded but its artifact sizes could not be downloaded")
    elif not any(r["head"] is not None for r in size["results"]):
      failures.append("the head build succeeded but listed no published artifacts")
  if bench_wanted:
    if results["bench"] != "success":
      failures.append(f"the benchmark job ended with `{results['bench']}` (a head benchmark crashed, hung or timed out)")
    elif bench["status"] == "skipped":
      failures.append("the benchmark job succeeded but its results could not be downloaded")
    elif bench["status"] != "no-benchmarks" and not any(r["verdict"] != "REMOVED" for r in bench["results"]):
      failures.append("the benchmark job succeeded but produced no head results")
  return failures


def short(sha):
  """Returns the seven-character abbreviation of a SHA, or ``?``."""
  return sha[:7] if sha else "?"


def footer(bench, size):
  """Returns the thresholds and override instructions that end the report."""
  t = bench.get("thresholds") or {}
  s = size.get("thresholds") or {}
  time_warn = t.get("time_warn", 1.15)
  time_fail = t.get("time_fail", 1.50)
  return "\n".join([
    "---",
    (
      f"Thresholds: time WARN at ×{time_warn:g} and FAIL at ×{time_fail:g}, both only when every head round is "
      f"slower than every base round; allocation FAIL when every head round allocates at least "
      f"max({t.get('alloc_fail_bytes', 16):g} B, {t.get('alloc_fail_rel', 0.05) * 100:g}% of base) more than every "
      f"base round, WARN when the median grows by max({t.get('alloc_warn_bytes', 8):g} B, "
      f"{t.get('alloc_warn_rel', 0.02) * 100:g}%). Report-only rows never fail."
    ),
    "",
    (
      f"Artifact sizes: FAIL when an artifact grows by at least max({s.get('fail_bytes', 16384) / 1024:g} KiB, "
      f"{s.get('fail_rel', 0.25) * 100:g}% of base), WARN at max({s.get('warn_bytes', 2048) / 1024:g} KiB, "
      f"{s.get('warn_rel', 0.05) * 100:g}%); a NEW or REMOVED artifact warns."
    ),
    "",
    (
      f"Override: add the label `{OVERRIDE_LABEL}` (benchmarks) or `{SIZE_OVERRIDE_LABEL}` (sizes) to the pull "
      "request, then use **Re-run failed jobs**. Only `metrics gate` re-runs, and it reads the labels live."
    ),
    "",
  ])


def decide(args):
  """Computes the verdict, headline, notes and annotations; returns them as a dictionary."""
  results = parse_results(args.results)
  bench = load_bench(args.bench)
  size = load_size(args.size)
  labels = {label.strip() for label in args.labels.split(",") if label.strip()}
  enforce = args.enforce == "true"
  bench_wanted = args.bench_wanted == "true"
  size_wanted = args.size_wanted == "true"

  failures = infra_failures(results, bench_wanted, bench, size_wanted, size)
  gated_fails = [r["key"] for r in bench["results"] if r["gated"] and r["verdict"] == "FAIL"]
  ungated_fails = [r["key"] for r in bench["results"] if not r["gated"] and r["verdict"] == "FAIL"]
  size_fails = [r["artifact"] for r in size["results"] if r["verdict"] == "FAIL"]
  warns = [r["key"] for r in bench["results"] if r["verdict"] in ("WARN", "NEW", "REMOVED")]
  warns += [r["artifact"] for r in size["results"] if r["verdict"] in ("WARN", "NEW", "REMOVED")]

  notes = []
  annotations = []
  perf_fail = bool(gated_fails)
  if perf_fail and OVERRIDE_LABEL in labels:
    perf_fail = False
    notes.append(
      f"Label `{OVERRIDE_LABEL}` accepts the benchmark FAIL of " + ", ".join(f"`{k}`" for k in gated_fails) + "."
    )
    annotations.append(f"::warning::metrics: benchmark FAIL accepted by the {OVERRIDE_LABEL} label")
  size_fail = bool(size_fails)
  if size_fail and SIZE_OVERRIDE_LABEL in labels:
    size_fail = False
    notes.append(
      f"Label `{SIZE_OVERRIDE_LABEL}` accepts the size FAIL of " + ", ".join(f"`{a}`" for a in size_fails) + "."
    )
    annotations.append(f"::warning::metrics: size FAIL accepted by the {SIZE_OVERRIDE_LABEL} label")
  threshold_fails = (gated_fails if perf_fail else []) + (size_fails if size_fail else [])

  threshold_blocks = args.event == "pull_request" and enforce and bool(threshold_fails)
  blocking = bool(failures) or threshold_blocks

  for failure in failures:
    notes.append(f"Infrastructure failure: {failure}.")
    annotations.append(f"::error::metrics: {failure}")

  if blocking:
    headline = "## Library metrics: FAIL"
    if threshold_blocks:
      annotations.append("::error::metrics: FAIL beyond the thresholds: " + ", ".join(threshold_fails))
  elif not bench_wanted and not size_wanted:
    headline = "## Library metrics: PASS (nothing to measure)"
  elif threshold_fails and args.event != "pull_request":
    headline = "## Library metrics: PASS (drift report: would FAIL on a PR)"
    notes.append("Drift report: thresholds are reported, never enforced.")
    annotations.append("::warning::metrics: drift beyond the PR thresholds: " + ", ".join(threshold_fails))
  elif threshold_fails:
    headline = "## Library metrics: PASS (shadow mode: would FAIL)"
    annotations.append("::warning::metrics: would FAIL when enforced: " + ", ".join(threshold_fails))
  elif warns or ungated_fails or gated_fails or size_fails:
    headline = "## Library metrics: WARN"
    if warns:
      annotations.append("::warning::metrics: " + ", ".join(warns))
    if ungated_fails:
      annotations.append("::warning::metrics: report-only FAIL: " + ", ".join(ungated_fails))
  else:
    headline = "## Library metrics: PASS"

  if (bench_wanted or size_wanted) and not enforce and args.event == "pull_request":
    notes.append(
      "Shadow mode: benchmark and size thresholds are reported but do not fail the check (plan 033 G enforces them)."
    )

  return {"verdict": "fail" if blocking else "pass", "headline": headline, "notes": notes,
          "annotations": annotations, "bench": bench, "size": size}


def render(decision, args, sections):
  """Joins the headline, notes, sections and footer into the report text."""
  parts = [decision["headline"], "", f"base {short(args.base)} vs head {short(args.head)}", ""]
  for note in decision["notes"]:
    parts.extend([note, ""])
  for section in sections:
    parts.extend([section, ""])
  parts.append(footer(decision["bench"], decision["size"]))
  return "\n".join(parts)


def fit(decision, args, sections):
  """Renders the report, dropping the contract diff when the report would not fit in a PR comment.

  The contract section is last before the footer and is the only unbounded one;
  its file table stays, and every block it opened is dropped with the diff.
  """
  report = render(decision, args, sections)
  contract = sections[-1]
  if len(report.encode("utf-8")) > REPORT_LIMIT and "<details>" in contract:
    trimmed = contract[:contract.index("<details>")].rstrip("\n") + "\n\n" + DIFF_OMITTED
    report = render(decision, args, sections[:-1] + [trimmed])
  return report


def main(argv=None):
  """Entry point; returns the process exit status."""
  args = parse_args(argv)
  try:
    decision = decide(args)
    sections = []
    for path in (args.bench_md, args.size_md, args.contract_md):
      with open(path, encoding="utf-8") as handle:
        sections.append(handle.read().rstrip("\n"))
  except (MalformedInput, OSError) as error:
    print(f"::error::gate.py: malformed input: {error}", file=sys.stderr)
    return 2

  with open(args.out_md, "w", encoding="utf-8") as handle:
    handle.write(fit(decision, args, sections))
  with open(args.out_verdict, "w", encoding="utf-8") as handle:
    handle.write(decision["verdict"] + "\n")
  for annotation in decision["annotations"]:
    print(annotation)
  return 0


if __name__ == "__main__":
  sys.exit(main())
