"""#1209: the README stays on the published release; tree = README is a rule of the release only."""
import importlib.util
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("readme_versions", TOOLS / "check-readme-versions.py")
readme_versions = importlib.util.module_from_spec(spec)
spec.loader.exec_module(readme_versions)

DOCKER_STOPPED_THE_RUN = 97


def readme(quick_start, *dependencies):
    blocks = "".join(f"<dependency>\n    <version>{version}</version>\n</dependency>\n" for version in dependencies)
    return (f"<!-- quickstart:terminal-1 -->\n```bash\nAETHER_VERSION={quick_start}\n```\n"
            f"<!-- quickstart:terminal-2 -->\n```bash\ntrue\n```\n```xml\n{blocks}```\n")


class AgreementTest(unittest.TestCase):
    def test_one_version_everywhere_passes(self):
        self.assertIsNone(readme_versions.violation(readme("1.0.0-rc4", "1.0.0-rc4", "1.0.0-rc4")))

    def test_two_places_disagreeing_is_refused(self):
        found = readme_versions.violation(readme("1.0.0-rc4", "1.0.0-rc4", "1.0.0-rc5"))

        self.assertEqual("AETHER_VERSION=1.0.0-rc4 but the Maven dependency block names 1.0.0-rc5", found)

    def test_a_missing_dependency_block_is_refused(self):
        self.assertIn("no <version> element", readme_versions.violation(readme("1.0.0-rc4")))

    def test_a_missing_quick_start_version_is_refused(self):
        self.assertIn("found 0", readme_versions.violation("<version>1.0.0-rc4</version>\n"))


class QuickStartReleaseOptionTest(unittest.TestCase):
    """Runs tools/quickstart-check.sh up to its first docker call, which a stand-in on PATH fails."""

    def check(self, readme_version, tree_version, *options):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "tools").mkdir()
            shutil.copy(TOOLS / "quickstart-check.sh", root / "tools")
            (root / "README.md").write_text(readme(readme_version, readme_version))
            (root / "pom.xml").write_text(f"<project>\n  <version>{tree_version}</version>\n</project>\n")
            docker = root / "bin" / "docker"
            docker.parent.mkdir()
            docker.write_text(f"#!/bin/sh\nexit {DOCKER_STOPPED_THE_RUN}\n")
            docker.chmod(0o755)
            git = ["git", "-C", directory, "-c", "user.name=test", "-c", "user.email=test@example.invalid",
                   "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null"]
            for command in (["init", "-q"], ["add", "README.md", "pom.xml"], ["commit", "-q", "-m", "fixture"]):
                subprocess.run(git + command, check=True)
            environment = dict(os.environ, PATH=f"{docker.parent}{os.pathsep}{os.environ['PATH']}")
            return subprocess.run(["bash", str(root / "tools" / "quickstart-check.sh"), *options],
                                  capture_output=True, text=True, env=environment, timeout=60)

    def test_tree_ahead_of_the_readme_passes_without_the_release_option(self):
        run = self.check("1.0.0-rc4", "1.0.0-rc5-SNAPSHOT")

        self.assertEqual(DOCKER_STOPPED_THE_RUN, run.returncode, run.stderr)

    def test_tree_ahead_of_the_readme_is_refused_for_a_release(self):
        run = self.check("1.0.0-rc4", "1.0.0-rc5-SNAPSHOT", "--release")

        self.assertEqual(2, run.returncode, run.stderr)
        self.assertIn("AETHER_VERSION=1.0.0-rc4 but the tree", run.stderr)

    def test_readme_naming_the_tree_version_passes_a_release(self):
        run = self.check("1.0.0-rc5", "1.0.0-rc5", "--release")

        self.assertEqual(DOCKER_STOPPED_THE_RUN, run.returncode, run.stderr)


if __name__ == "__main__":
    unittest.main()
