"""Unit tests for the ``size`` output of ``scope.sh``; run with ``python3 -m unittest discover -s scripts/metrics``."""

import os
import subprocess
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "scope.sh")
GIT_ENV = {
  "GIT_AUTHOR_NAME": "test", "GIT_AUTHOR_EMAIL": "test@example.invalid",
  "GIT_COMMITTER_NAME": "test", "GIT_COMMITTER_EMAIL": "test@example.invalid",
  "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
}


class ScopeSizeTest(unittest.TestCase):
  """Runs ``scope.sh`` on a commit that touches the given paths and reads its ``size`` output."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)
    self.env = dict(os.environ, **GIT_ENV)
    self.git("init", "-q", "-b", "main")
    self.git("commit", "-q", "--allow-empty", "-m", "base")
    self.base = self.git("rev-parse", "HEAD").strip()

  def git(self, *args):
    """Runs git in the scratch repository and returns its stdout."""
    return subprocess.run(
      ["git", *args], cwd=self.tmp.name, env=self.env, check=True, capture_output=True, text=True
    ).stdout

  def outputs(self, paths, event="pull_request"):
    """Commits one file per path on top of the base and returns the script's outputs as a dictionary."""
    for name in paths:
      path = os.path.join(self.tmp.name, name)
      os.makedirs(os.path.dirname(path), exist_ok=True)
      with open(path, "w", encoding="utf-8") as handle:
        handle.write(name + "\n")
    self.git("add", "-A")
    self.git("commit", "-q", "--allow-empty", "-m", "head")
    out = subprocess.run(
      ["bash", SCRIPT, event, self.base, "HEAD"], cwd=self.tmp.name, env=self.env,
      check=True, capture_output=True, text=True,
    ).stdout
    return dict(line.split("=", 1) for line in out.splitlines())

  def test_library_source_change_measures_size(self):
    self.assertEqual("true", self.outputs(["anchor-compose/src/commonMain/kotlin/A.kt"])["size"])

  def test_build_logic_change_measures_size(self):
    self.assertEqual("true", self.outputs(["gradle/libs.versions.toml"])["size"])

  def test_docs_samples_and_ci_only_skip_size(self):
    paths = ["docs/index.md", "README.md", "features/counter/A.kt", "androidApp/A.kt", ".github/workflows/pr_check.yml",
             "scripts/other.sh", "plans/033.md", "mkdocs.yml", "LICENSE"]
    self.assertEqual("false", self.outputs(paths)["size"])

  def test_nested_markdown_measures_size(self):
    self.assertEqual("true", self.outputs(["anchor/src/commonMain/resources/notes.md"])["size"])

  def test_metrics_scripts_and_workflow_measure_size(self):
    self.assertEqual("true", self.outputs(["scripts/metrics/size.py"])["size"])
    self.assertEqual("true", self.outputs([".github/workflows/metrics.yml"])["size"])

  def test_empty_diff_skips_size(self):
    self.assertEqual("false", self.outputs([])["size"])

  def test_non_pull_request_events_measure_size(self):
    self.assertEqual("true", self.outputs([], event="workflow_dispatch")["size"])


if __name__ == "__main__":
  unittest.main()
