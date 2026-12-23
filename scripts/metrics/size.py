#!/usr/bin/env python3
"""Compare the sizes of the base and head published artifacts (plan 033, spec section 4.4).

Each input is the ``sizes.tsv`` a build leg writes after publishing to a scratch
Maven repository: one ``<artifactId>/<version>/<file>\\t<bytes>`` line per jar,
aar and klib, sources and javadoc jars excluded. An artifact is keyed by
``<artifactId>/<file without "-<version>">``, so a version bump still compares.

Per artifact, with ``delta = head - base``: FAIL at ``delta >= max(16 KiB, 25% of
base)``, WARN at ``delta >= max(2 KiB, 5% of base)``, NEW or REMOVED when only
one side has it, OK otherwise. Sizes are deterministic, so there is no noise
analysis. Writes a JSON report for ``gate.py`` and a Markdown section for the PR
comment.

Exit status is 0, or 2 on malformed input.
"""

import argparse
import fractions
import json
import os
import sys

KIB = 1024


class MalformedInput(Exception):
  """Raised when a sizes file is not the ``sizes.tsv`` this script expects."""


def parse_args(argv):
  """Parses the command line."""
  parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
  commands = parser.add_subparsers(dest="command", required=True)
  compare_cmd = commands.add_parser("compare", help="compare a base and a head sizes.tsv")
  compare_cmd.add_argument("--base", required=True)
  compare_cmd.add_argument("--head", required=True)
  compare_cmd.add_argument("--json", dest="json_out", required=True)
  compare_cmd.add_argument("--md", dest="md_out", required=True)
  compare_cmd.add_argument("--fail-bytes", type=int, default=16 * KIB)
  compare_cmd.add_argument("--fail-rel", type=float, default=0.25)
  compare_cmd.add_argument("--warn-bytes", type=int, default=2 * KIB)
  compare_cmd.add_argument("--warn-rel", type=float, default=0.05)
  return parser.parse_args(argv)


def artifact_key(path):
  """Turns ``anchor-desktop/0.1.9/anchor-desktop-0.1.9.jar`` into ``anchor-desktop/anchor-desktop.jar``."""
  parts = path.split("/")
  if len(parts) != 3 or not all(parts):
    raise MalformedInput(f"{path!r} is not <artifactId>/<version>/<file>")
  artifact_id, version, name = parts
  return f"{artifact_id}/{name.replace('-' + version, '', 1)}"


def load_sizes(path):
  """Reads a ``sizes.tsv`` into ``{key: bytes}``; returns None when the file does not exist."""
  if not os.path.isfile(path):
    return None
  sizes = {}
  with open(path, encoding="utf-8") as handle:
    for number, line in enumerate(handle, 1):
      line = line.rstrip("\n")
      if not line.strip():
        continue
      name, sep, size = line.partition("\t")
      if not sep or not size.isdigit():
        raise MalformedInput(f"{path}:{number}: expected <path>\\t<bytes>, got {line!r}")
      key = artifact_key(name)
      if key in sizes:
        raise MalformedInput(f"{path}:{number}: {key} is listed twice")
      sizes[key] = int(size)
  return sizes


def reaches(delta, base, floor_bytes, rel):
  """Tells whether ``delta >= max(floor_bytes, rel * base)``, in exact rational arithmetic.

  ``rel`` is read from its decimal text, so a delta of exactly 25% or 5% of the
  base meets the threshold instead of being lost to binary float rounding.
  """
  ratio = fractions.Fraction(str(rel))
  return delta >= floor_bytes and delta * ratio.denominator >= ratio.numerator * base


def verdict(base, head, args):
  """Applies the spec's size rules to one artifact; either side may be None."""
  if base is None:
    return "NEW"
  if head is None:
    return "REMOVED"
  delta = head - base
  if reaches(delta, base, args.fail_bytes, args.fail_rel):
    return "FAIL"
  if reaches(delta, base, args.warn_bytes, args.warn_rel):
    return "WARN"
  return "OK"


def module_of(artifact_id, roots):
  """Returns the module an artifact belongs to: the longest root publication its id starts with.

  A root is the id of a multiplatform module's root publication, which prefixes
  the ids of its platform publications (``anchor`` and ``anchor-desktop``). The
  longest match wins, so ``anchor-compose-iosarm64`` belongs to ``anchor-compose``
  and not to ``anchor``.
  """
  matches = [root for root in roots if artifact_id == root or artifact_id.startswith(root + "-")]
  return max(matches, key=len) if matches else artifact_id


def compare(args):
  """Reads both sizes files and returns the report dictionary."""
  report = {
    "status": "compared",
    "thresholds": {
      "fail_bytes": args.fail_bytes,
      "fail_rel": args.fail_rel,
      "warn_bytes": args.warn_bytes,
      "warn_rel": args.warn_rel,
    },
    "results": [],
    "totals": [],
  }
  base = load_sizes(args.base)
  head = load_sizes(args.head)
  if base is None and head is None:
    report["status"] = "skipped"
    return report
  if base is None:
    report["status"] = "no-baseline"
  base = base or {}
  head = head or {}
  keys = sorted(set(base) | set(head))
  artifact_ids = {key.split("/")[0] for key in keys}
  roots = {root for root in artifact_ids if any(other.startswith(root + "-") for other in artifact_ids)}
  totals = {}
  for key in keys:
    artifact_id, name = key.split("/")
    module = module_of(artifact_id, roots)
    base_size = base.get(key)
    head_size = head.get(key)
    report["results"].append({
      "key": key,
      "artifact": name,
      "module": module,
      "base": base_size,
      "head": head_size,
      "delta": None if base_size is None or head_size is None else head_size - base_size,
      "verdict": verdict(base_size, head_size, args),
    })
    total = totals.setdefault(module, {"module": module, "base": None, "head": None})
    if base_size is not None:
      total["base"] = (total["base"] or 0) + base_size
    if head_size is not None:
      total["head"] = (total["head"] or 0) + head_size
  report["totals"] = [totals[module] for module in sorted(totals)]
  return report


def fmt_kib(size):
  """Formats a size in KiB with one decimal."""
  return "-" if size is None else f"{size / KIB:,.1f}"


def fmt_delta(base, head):
  """Formats a size change as signed KiB, with the relative change when there is a base."""
  if base is None or head is None:
    return "-"
  delta = head - base
  text = f"{delta / KIB:+,.1f}"
  if base:
    text += f" ({delta / base * 100:+.1f}%)"
  return text


def markdown(report):
  """Renders the ``### Artifact sizes`` section."""
  lines = ["### Artifact sizes", ""]
  if report["status"] == "skipped":
    lines.extend(["**Notice:** Artifact sizes were not measured for this change.", ""])
    return "\n".join(lines)
  if report["status"] == "no-baseline":
    lines.extend(["**Notice:** No baseline: the base build left no artifact sizes, so every artifact is NEW.", ""])
  lines.append("| Artifact | base KiB | head KiB | Δ KiB | verdict |")
  lines.append("|---|---:|---:|---:|---|")
  for result in report["results"]:
    lines.append(
      f"| `{result['artifact']}` | {fmt_kib(result['base'])} | {fmt_kib(result['head'])} "
      f"| {fmt_delta(result['base'], result['head'])} | {result['verdict']} |"
    )
  lines.extend(["", "| Module total | base KiB | head KiB | Δ KiB |", "|---|---:|---:|---:|"])
  for total in report["totals"]:
    lines.append(
      f"| `{total['module']}` | {fmt_kib(total['base'])} | {fmt_kib(total['head'])} "
      f"| {fmt_delta(total['base'], total['head'])} |"
    )
  lines.append("")
  return "\n".join(lines)


def main(argv=None):
  """Entry point; returns the process exit status."""
  args = parse_args(argv)
  try:
    report = compare(args)
  except (MalformedInput, OSError, UnicodeDecodeError) as error:
    print(f"::error::size.py: malformed input: {error}", file=sys.stderr)
    return 2
  with open(args.json_out, "w", encoding="utf-8") as handle:
    json.dump(report, handle, indent=2)
  with open(args.md_out, "w", encoding="utf-8") as handle:
    handle.write(markdown(report))
  return 0


if __name__ == "__main__":
  sys.exit(main())
