"""Unit tests for the ``NETWORK_ERRORS`` retry classifier in ``metrics.yml``; run with ``python3 -m unittest discover -s scripts/metrics``."""

import os
import re
import subprocess
import unittest

WORKFLOW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", ".github", "workflows", "metrics.yml")


def network_errors():
  """Returns the ``NETWORK_ERRORS`` pattern exactly as the workflow passes it to ``grep -E``."""
  with open(WORKFLOW, encoding="utf-8") as handle:
    match = re.search(r"^\s*NETWORK_ERRORS: '(.*)'$", handle.read(), re.MULTILINE)
  if match is None:
    raise AssertionError("NETWORK_ERRORS not found in metrics.yml")
  return match.group(1)


def retried(log):
  """Reports whether the workflow would retry a Gradle run whose log is ``log``."""
  result = subprocess.run(["grep", "-qE", network_errors()], input=log, text=True)
  return result.returncode == 0


class RetryClassifierTest(unittest.TestCase):
  """Transient transport failures are retried; build and lock failures are not."""

  def test_retries_transport_failures(self):
    for log in [
      "> Could not GET 'https://repo.maven.apache.org/maven2/a/b/1.0/b-1.0.pom'.",
      "> Could not HEAD 'https://dl.google.com/dl/android/maven2/a/b/1.0/b-1.0.pom'.",
      "Plugin [id: 'org.jetbrains.kotlinx.binary-compatibility-validator'] was not found in any of the following sources:",
      "Connection reset",
      "Read timed out",
      "Received status code 502 from server: Bad Gateway",
    ]:
      with self.subTest(log=log):
        self.assertTrue(retried(log))

  def test_does_not_retry_lock_state_failures(self):
    log = (
      "Execution failed for task ':anchor:compileKotlinDesktop'.\n"
      "> Could not resolve all files for configuration ':anchor:desktopRuntimeClasspath'.\n"
      "   > Resolved 'org.example:extra:1.0' which is not part of the dependency lock state\n"
    )
    self.assertFalse(retried(log))

  def test_does_not_retry_compile_failures(self):
    self.assertFalse(retried("e: file:///anchor/src/commonMain/kotlin/A.kt:3:1 Unresolved reference 'x'."))


if __name__ == "__main__":
  unittest.main()
