"""#1209: the README stays on the published release; tree = README is a rule of the release only."""
import contextlib
import importlib.util
import io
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


def module_readme(badge="1.0.0-rc4", maven="1.0.0-rc4", plugin="1.0.0-rc4", gradle="1.0.0-rc4"):
    escaped = badge.replace("-", "--")
    return (f"![Maven Central](https://img.shields.io/badge/Maven-{escaped}-blue.svg)\n"
            f"```xml\n<dependency>\n    <groupId>org.pragmatica-lite</groupId>\n    <artifactId>core</artifactId>\n"
            f"    <version>{maven}</version>\n</dependency>\n"
            f"<plugin>\n    <groupId>org.pragmatica-lite</groupId>\n    <artifactId>jbct-maven-plugin</artifactId>\n"
            f"    <version>{plugin}</version>\n</plugin>\n"
            f"<dependency>\n    <groupId>org.example</groupId>\n    <artifactId>other</artifactId>\n"
            f"    <version>3.0.0</version>\n</dependency>\n```\n"
            f"```gradle\nimplementation 'org.pragmatica-lite:core:{gradle}'\n```\n")


class ModuleReadmeTest(unittest.TestCase):
    def test_every_place_naming_the_published_version_passes(self):
        self.assertIsNone(readme_versions.module_violation(module_readme(), "1.0.0-rc4"))

    def test_each_place_naming_another_version_is_refused(self):
        for place in ("badge", "maven", "plugin", "gradle"):
            with self.subTest(place=place):
                found = readme_versions.module_violation(module_readme(**{place: "1.0.0-rc5"}), "1.0.0-rc4")

                self.assertEqual("AETHER_VERSION=1.0.0-rc4 but this README names 1.0.0-rc5", found)

    def test_micrometer_may_stay_behind_only_for_the_release_that_did_not_publish_it(self):
        def block(artifact):
            return module_readme() + (f"<dependency>\n    <groupId>org.pragmatica-lite</groupId>\n"
                                      f"    <artifactId>{artifact}</artifactId>\n    <version>1.0.0-rc3</version>\n</dependency>\n")

        self.assertIsNone(readme_versions.module_violation(block("micrometer"), "1.0.0-rc4"))
        self.assertIn("names 1.0.0-rc3", readme_versions.module_violation(block("jackson"), "1.0.0-rc4"))
        self.assertIn("1.0.0-rc3", readme_versions.module_violation(block("micrometer"), "1.0.0-rc5"))

    def test_a_module_readme_naming_no_version_is_refused(self):
        self.assertIn("found no", readme_versions.module_violation("# Title\n", "1.0.0-rc4"))

    def run_main(self, core_version, jbct_version):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "README.md").write_text(readme("1.0.0-rc4", "1.0.0-rc4"))
            for module, version in (("core", core_version), ("jbct", jbct_version)):
                (root / module).mkdir()
                (root / module / "README.md").write_text(module_readme(maven=version))
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                return readme_versions.main(["check", str(root / "README.md")])

    def test_the_check_compares_both_module_readmes_with_the_root_one(self):
        self.assertEqual(0, self.run_main("1.0.0-rc4", "1.0.0-rc4"))
        self.assertEqual(1, self.run_main("1.0.0-rc5", "1.0.0-rc4"))
        self.assertEqual(1, self.run_main("1.0.0-rc4", "1.0.0-rc5"))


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
