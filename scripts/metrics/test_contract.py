"""Unit tests for ``contract.sh``; run with ``python3 -m unittest discover -s scripts/metrics -p 'test_*.py'``."""

import os
import subprocess
import tempfile
import unittest

SCRIPT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "contract.sh")
GIT_ENV = {
  "GIT_AUTHOR_NAME": "test", "GIT_AUTHOR_EMAIL": "test@example.invalid",
  "GIT_COMMITTER_NAME": "test", "GIT_COMMITTER_EMAIL": "test@example.invalid",
  "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1",
}


class ContractTest(unittest.TestCase):
  """Runs ``contract.sh`` against commits in a scratch git repository."""

  def setUp(self):
    self.tmp = tempfile.TemporaryDirectory()
    self.addCleanup(self.tmp.cleanup)
    self.env = dict(os.environ, **GIT_ENV)
    self.git("init", "-q", "-b", "main")
    self.base = self.commit({"anchor/src/commonMain/kotlin/Anchor.kt": "class Anchor\n"})

  def git(self, *args):
    """Runs git in the scratch repository and returns its stdout."""
    return subprocess.run(
      ["git", *args], cwd=self.tmp.name, env=self.env, check=True, capture_output=True, text=True
    ).stdout

  def commit(self, files):
    """Writes the files, commits them and returns the new commit's SHA."""
    for name, content in files.items():
      path = os.path.join(self.tmp.name, name)
      os.makedirs(os.path.dirname(path), exist_ok=True)
      with open(path, "w", encoding="utf-8") as handle:
        handle.write(content)
    self.git("add", "-A")
    self.git("commit", "-q", "-m", "change")
    return self.git("rev-parse", "HEAD").strip()

  def run_contract(self, base, head):
    """Runs the script and returns ``(exit status, stdout)``."""
    done = subprocess.run(
      ["bash", SCRIPT, base, head], cwd=self.tmp.name, env=self.env, capture_output=True, text=True
    )
    return done.returncode, done.stdout

  def test_no_contract_files_reports_none(self):
    head = self.commit({"anchor/src/commonMain/kotlin/Anchor.kt": "class Anchor(val x: Int)\n"})
    status, out = self.run_contract(self.base, head)
    self.assertEqual(0, status)
    self.assertEqual("### Contract changes\n\nnone\n", out)

  def test_unchanged_contract_files_report_none(self):
    base = self.commit({"anchor/api/desktop/anchor.api": "public final class Anchor\n"})
    head = self.commit({"README.md": "readme\n"})
    _, out = self.run_contract(base, head)
    self.assertTrue(out.endswith("none\n"))

  def test_changed_dumps_and_lockfiles_are_listed_with_their_diff(self):
    base = self.commit({
      "anchor/api/desktop/anchor.api": "public final class Anchor\n",
      "anchor/dependency-surface.lockfile": "a:b:1.0=runtimeClasspath\n",
    })
    head = self.commit({
      "anchor/api/desktop/anchor.api": "public final class Anchor\npublic final fun foo ()V\n",
      "anchor/dependency-surface.lockfile": "a:b:2.0=runtimeClasspath\n",
      "settings-gradle.lockfile": "c:d:1.0=classpath\n",
      "anchor/src/commonMain/kotlin/Anchor.kt": "class Anchor\nfun foo() {}\n",
    })
    status, out = self.run_contract(base, head)
    self.assertEqual(0, status)
    self.assertIn("| `anchor/api/desktop/anchor.api` | 1 | 0 |", out)
    self.assertIn("| `anchor/dependency-surface.lockfile` | 1 | 1 |", out)
    self.assertIn("| `settings-gradle.lockfile` | 1 | 0 |", out)
    self.assertNotIn("Anchor.kt", out)
    self.assertIn("<details><summary>diff</summary>\n\n````diff\n", out)
    self.assertIn("+public final fun foo ()V\n", out)
    self.assertIn("-a:b:1.0=runtimeClasspath\n", out)
    self.assertNotIn("Truncated", out)

  def test_long_diff_is_truncated(self):
    head = self.commit({"anchor/api/anchor.klib.api": "".join(f"line {n}\n" for n in range(400))})
    _, out = self.run_contract(self.base, head)
    self.assertIn("Truncated: 300 of ", out)
    self.assertNotIn("+line 399\n", out)

  def test_long_lines_are_cut_by_bytes_and_blocks_stay_closed(self):
    head = self.commit({"anchor/api/anchor.klib.api": "".join("x" * 199 + "\n" for _ in range(250))})
    _, out = self.run_contract(self.base, head)
    shown = out.split("````diff\n", 1)[1].split("````\n", 1)[0]
    self.assertLessEqual(len(shown.encode("utf-8")), 30000)
    self.assertIn("Truncated: ", out)
    self.assertTrue(out.endswith("</details>\n"))

  def test_file_table_is_capped(self):
    head = self.commit({f"m{n}/api/m{n}.api": "x\n" for n in range(105)})
    _, out = self.run_contract(self.base, head)
    self.assertEqual(100, out.count("\n| `m"))
    self.assertIn("| … 5 more files | | |", out)

  def test_unknown_commits_report_a_notice(self):
    status, out = self.run_contract("", "")
    self.assertEqual(0, status)
    self.assertIn("not computed", out)

  def test_missing_commit_exits_with_two(self):
    status, _ = self.run_contract("0" * 40, self.base)
    self.assertEqual(2, status)


if __name__ == "__main__":
  unittest.main()
