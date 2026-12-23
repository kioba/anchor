#!/usr/bin/env python3
"""Compare base and head JMH results from interleaved rounds (plan 033, spec section 4.3).

The input directory holds one JMH ``-rf json`` file per side and round, named
``base-<n>.json`` and ``head-<n>.json``, plus the ``env.txt`` that ``run_ab.sh``
writes. Each file contributes one time score (ns/op) and one allocation score
(B/op) per benchmark key, so a side has one value per round.

Time verdicts need both a large median ratio and complete separation of the
rounds. Allocation verdicts need every head round to differ from every base
round by at least one JVM object (16 B) or 5% of the base. Writes a JSON report
for ``gate.py`` and a Markdown table for the PR comment.

Exit status is 0, or 2 on malformed input.
"""

import argparse
import glob
import json
import math
import os
import re
import statistics
import sys

PREFIX = "dev.kioba.anchor.benchmark."
ALLOC_METRIC = "gc.alloc.rate.norm"
RANK = {"FAIL": 5, "WARN": 4, "NEW": 3, "REMOVED": 3, "IMPROVED": 2, "OK": 1, "n/a": 0}


class MalformedInput(Exception):
  """Raised when a results file is not the JMH JSON this script expects."""


def parse_args(argv):
  """Parses the command line."""
  parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
  parser.add_argument("--in", dest="indir", required=True)
  parser.add_argument("--ungated", required=True)
  parser.add_argument("--sources-changed", required=True, choices=["true", "false"])
  parser.add_argument("--json", dest="json_out", required=True)
  parser.add_argument("--md", dest="md_out", required=True)
  parser.add_argument("--time-warn", type=float, default=1.15)
  parser.add_argument("--time-fail", type=float, default=1.50)
  parser.add_argument("--alloc-fail-bytes", type=float, default=16.0)
  parser.add_argument("--alloc-fail-rel", type=float, default=0.05)
  parser.add_argument("--alloc-warn-bytes", type=float, default=8.0)
  parser.add_argument("--alloc-warn-rel", type=float, default=0.02)
  return parser.parse_args(argv)


def result_key(entry):
  """Returns the comparison key of one JMH result, for example ``SignalBenchmark.post[mode=live]``."""
  name = entry["benchmark"]
  if name.startswith(PREFIX):
    name = name[len(PREFIX):]
  params = entry.get("params") or {}
  if params:
    name += "[" + ",".join(f"{k}={params[k]}" for k in sorted(params)) + "]"
  return name


def alloc_score(entry):
  """Returns the ``gc.alloc.rate.norm`` score in B/op, or None when the gc profiler did not run."""
  for name, metric in (entry.get("secondaryMetrics") or {}).items():
    if name.lstrip("\u00b7") == ALLOC_METRIC:
      return float(metric["score"])
  return None


def load_side(indir, side):
  """Reads every ``<side>-*.json`` round file into ``{key: {"time": [...], "alloc": [...]}}``.

  A time score that is not a positive finite number, or an allocation score that is
  negative or not finite (JMH writes NaN for a failed metric), is malformed input.
  """
  values = {}
  for path in sorted(glob.glob(os.path.join(indir, f"{side}-*.json"))):
    try:
      with open(path, encoding="utf-8") as handle:
        entries = json.load(handle)
      if not isinstance(entries, list):
        raise MalformedInput(f"{path}: expected a JSON list of JMH results")
      for entry in entries:
        key = result_key(entry)
        slot = values.setdefault(key, {"time": [], "alloc": []})
        time = float(entry["primaryMetric"]["score"])
        if not math.isfinite(time) or time <= 0:
          raise MalformedInput(f"{path}: {key} has time score {time}, expected a positive number of ns/op")
        slot["time"].append(time)
        alloc = alloc_score(entry)
        if alloc is not None:
          if not math.isfinite(alloc) or alloc < 0:
            raise MalformedInput(f"{path}: {key} has allocation score {alloc}, expected a non-negative B/op")
          slot["alloc"].append(alloc)
    except (OSError, ValueError, KeyError, TypeError, AttributeError) as error:
      raise MalformedInput(f"{path}: {error!r}") from error
  return values


def time_verdict(base, head, warn, fail):
  """Applies the spec's time rules to per-round ns/op scores and returns ``(ratio, verdict)``."""
  ratio = statistics.median(head) / statistics.median(base)
  if ratio >= fail and min(head) > max(base):
    return ratio, "FAIL"
  if ratio >= warn and min(head) > max(base):
    return ratio, "WARN"
  if ratio <= 1 / warn and max(head) < min(base):
    return ratio, "IMPROVED"
  return ratio, "OK"


def alloc_verdict(base, head, args):
  """Applies the spec's allocation rules to per-round B/op scores and returns ``(delta, verdict)``."""
  base_median = statistics.median(base)
  delta = statistics.median(head) - base_median
  threshold = max(args.alloc_fail_bytes, args.alloc_fail_rel * base_median)
  if min(head) - max(base) >= threshold:
    return delta, "FAIL"
  if min(base) - max(head) >= threshold:
    return delta, "IMPROVED"
  if delta >= max(args.alloc_warn_bytes, args.alloc_warn_rel * base_median):
    return delta, "WARN"
  return delta, "OK"


def median_or_none(values):
  """Returns the median of the values, or None for an empty list."""
  return statistics.median(values) if values else None


def compare_key(key, base, head, args):
  """Builds the result record of one benchmark key; either side may be None."""
  gated = not re.search(args.ungated, key)
  time = {
    "base": median_or_none(base["time"]) if base else None,
    "head": median_or_none(head["time"]) if head else None,
    "base_rounds": base["time"] if base else [],
    "head_rounds": head["time"] if head else [],
    "ratio": None,
  }
  alloc = {
    "base": median_or_none(base["alloc"]) if base else None,
    "head": median_or_none(head["alloc"]) if head else None,
    "base_rounds": base["alloc"] if base else [],
    "head_rounds": head["alloc"] if head else [],
    "delta": None,
  }
  if base is None or head is None:
    verdict = "NEW" if base is None else "REMOVED"
    time["verdict"] = verdict
    alloc["verdict"] = verdict
  else:
    time["ratio"], time["verdict"] = time_verdict(base["time"], head["time"], args.time_warn, args.time_fail)
    if base["alloc"] and head["alloc"]:
      alloc["delta"], alloc["verdict"] = alloc_verdict(base["alloc"], head["alloc"], args)
    else:
      alloc["verdict"] = "n/a"
    verdict = max(time["verdict"], alloc["verdict"], key=RANK.get)
  return {"key": key, "gated": gated, "verdict": verdict, "time": time, "alloc": alloc}


def read_env(indir):
  """Summarises ``env.txt`` as ``{"jdk", "cpu", "cores", "rounds", "jvm_args"}``; missing fields are None."""
  env = {"jdk": None, "cpu": None, "cores": None, "rounds": None, "jvm_args": None}
  path = os.path.join(indir, "env.txt")
  if not os.path.isdir(indir) or not os.path.isfile(path):
    return env
  with open(path, encoding="utf-8", errors="replace") as handle:
    for line in handle:
      line = line.strip()
      version = re.search(r'version "([^"]+)"', line)
      if version and env["jdk"] is None:
        env["jdk"] = version.group(1)
      for field, label in (("cpu", "cpu"), ("cores", "cores"), ("rounds", "rounds"), ("jvm_args", "jvm args")):
        if line.startswith(label + ":"):
          env[field] = line[len(label) + 1:].strip()
  return env


def compare(args):
  """Reads the input directory and returns the report dictionary."""
  report = {
    "status": "compared",
    "sources_changed": args.sources_changed == "true",
    "env": read_env(args.indir),
    "thresholds": {
      "time_warn": args.time_warn,
      "time_fail": args.time_fail,
      "alloc_fail_bytes": args.alloc_fail_bytes,
      "alloc_fail_rel": args.alloc_fail_rel,
      "alloc_warn_bytes": args.alloc_warn_bytes,
      "alloc_warn_rel": args.alloc_warn_rel,
    },
    "results": [],
  }
  if not os.path.isdir(args.indir):
    report["status"] = "skipped"
    return report
  if os.path.exists(os.path.join(args.indir, "no-benchmarks.txt")):
    report["status"] = "no-benchmarks"
    return report
  base = load_side(args.indir, "base")
  head = load_side(args.indir, "head")
  if not base:
    report["status"] = "no-baseline"
  for key in sorted(set(base) | set(head)):
    report["results"].append(compare_key(key, base.get(key), head.get(key), args))
  return report


def fmt_ns(value):
  """Formats a median time in whole nanoseconds."""
  return "-" if value is None else f"{value:,.0f} ns"


def fmt_bytes(value):
  """Formats a median allocation in whole bytes per operation."""
  return "-" if value is None else f"{value:,.0f} B"


def fmt_ratio(ratio):
  """Formats a time ratio as a signed percentage."""
  return "-" if ratio is None else f"{(ratio - 1) * 100:+.1f}%"


def fmt_delta(delta):
  """Formats an allocation delta as signed whole bytes."""
  if delta is None:
    return "-"
  rounded = round(delta)
  return f"{rounded:+,d} B" if rounded else "+0 B"


def notices(report):
  """Returns the notice lines shown above the table."""
  lines = []
  status = report["status"]
  if status == "skipped":
    lines.append("Benchmarks were not run for this change.")
  elif status == "no-benchmarks":
    lines.append("The head tree has no benchmarks.")
  elif status == "no-baseline":
    lines.append("No baseline: the base has no benchmark results, so every benchmark is reported as NEW.")
  if report["sources_changed"]:
    lines.append("Benchmark sources changed in this PR, compared by name.")
  return lines


def env_summary(env):
  """Returns the one-line environment summary that ends the section."""
  return "Environment: JDK {jdk} · {cpu} ({cores} cores) · {rounds} interleaved rounds".format(
    **{k: (v if v is not None else "?") for k, v in env.items()}
  )


def markdown(report):
  """Renders the ``### Benchmarks`` section."""
  lines = ["### Benchmarks", ""]
  for notice in notices(report):
    lines.append(f"**Notice:** {notice}")
    lines.append("")
  if report["results"]:
    lines.append("| Benchmark | time base | time head | Δ time | alloc base | alloc head | Δ alloc | verdict |")
    lines.append("|---|---:|---:|---:|---:|---:|---:|---|")
    for result in report["results"]:
      name = f"`{result['key']}`" if result["gated"] else f"`{result['key']}` (report-only)"
      time = result["time"]
      alloc = result["alloc"]
      lines.append(
        f"| {name} | {fmt_ns(time['base'])} | {fmt_ns(time['head'])} | {fmt_ratio(time['ratio'])} "
        f"| {fmt_bytes(alloc['base'])} | {fmt_bytes(alloc['head'])} | {fmt_delta(alloc['delta'])} "
        f"| {result['verdict']} |"
      )
    lines.append("")
  if report["status"] != "skipped":
    lines.append(env_summary(report["env"]))
    lines.append("")
  return "\n".join(lines)


def main(argv=None):
  """Entry point; returns the process exit status."""
  args = parse_args(argv)
  try:
    re.compile(args.ungated)
    report = compare(args)
  except (MalformedInput, re.error) as error:
    print(f"::error::bench.py: malformed input: {error}", file=sys.stderr)
    return 2
  with open(args.json_out, "w", encoding="utf-8") as handle:
    json.dump(report, handle, indent=2)
  with open(args.md_out, "w", encoding="utf-8") as handle:
    handle.write(markdown(report))
  return 0


if __name__ == "__main__":
  sys.exit(main())
