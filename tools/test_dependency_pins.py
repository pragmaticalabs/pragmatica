import importlib.util
import tempfile
import unittest
import urllib.error
from pathlib import Path

_spec = importlib.util.spec_from_file_location("dependency_pins", Path(__file__).with_name("dependency-pins.py"))
pins = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(pins)

ROOT = """<project><modelVersion>4.0.0</modelVersion><groupId>g</groupId><artifactId>root</artifactId><version>1</version>
<packaging>pom</packaging><modules><module>a</module><module>b</module><module>solo</module></modules>
<properties><x.version>1.0</x.version></properties>
<dependencyManagement><dependencies><dependency><groupId>org.x</groupId><artifactId>x</artifactId>
<version>${x.version}</version></dependency></dependencies></dependencyManagement></project>"""


def child(body, parent=True):
    head = "<parent><groupId>g</groupId><artifactId>root</artifactId><version>1</version></parent>" if parent else ""
    return f"<project><modelVersion>4.0.0</modelVersion>{head}<artifactId>c</artifactId>{body}</project>"


class DependencyPinsTest(unittest.TestCase):
    def reactor(self, a="", b="", solo=""):
        directory = Path(tempfile.mkdtemp())
        files = {"pom.xml": ROOT, "a/pom.xml": child(a), "b/pom.xml": child(b), "solo/pom.xml": child(solo, parent=False)}
        for name, content in files.items():
            (directory / name).parent.mkdir(exist_ok=True)
            (directory / name).write_text(content)
        return directory, pins.load_reactor(directory)

    def test_a_property_overridden_with_another_value_fails(self):
        directory, poms = self.reactor(a="<properties><x.version>0.9</x.version></properties>")
        self.assertTrue(any("x.version" in p and "two versions" in p for p in pins.check(poms, directory)))

    def test_a_literal_beside_the_managed_property_fails(self):
        dep = "<dependencies><dependency><groupId>org.x</groupId><artifactId>x</artifactId><version>0.8</version></dependency></dependencies>"
        directory, poms = self.reactor(b=dep)
        self.assertTrue(any("org.x:x resolves to two versions" in p for p in pins.check(poms, directory)))

    def test_the_same_value_declared_twice_is_not_two_versions(self):
        directory, poms = self.reactor(a="<properties><x.version>1.0</x.version></properties>")
        self.assertEqual([], pins.check(poms, directory))

    def test_a_pom_without_a_parent_chain_to_the_root_pins_on_its_own(self):
        dep = "<dependencies><dependency><groupId>org.x</groupId><artifactId>x</artifactId><version>0.1</version></dependency></dependencies>"
        directory, poms = self.reactor(solo=dep)
        self.assertEqual([], pins.check(poms, directory))

    def test_the_netty_line_stays_on_4_2_and_never_proposes_5(self):
        versions = ["4.2.21.Final", "4.2.22.Final", "4.3.0.Final", "5.0.0.Alpha5", "4.2.23.Final-rc1", "5.0.0.Final"]
        newest, major = pins.newest_within("4.2.18.Final", versions, "io.netty")
        self.assertEqual("4.2.22.Final", newest)
        self.assertEqual("5.0.0.Final", major)   # reported apart as "not an update"

    def test_a_pre_release_is_never_the_newest(self):
        newest, _ = pins.newest_within("1.2.0", ["1.2.1", "1.3.0-RC1", "1.3.0-M2", "1.3.0-beta1"], "g")
        self.assertEqual("1.2.1", newest)

    def test_a_newer_major_is_not_an_update(self):
        newest, major = pins.newest_within("1.21.4", ["1.21.4", "2.0.5"], "org.testcontainers")
        self.assertIsNone(newest)
        self.assertEqual("2.0.5", major)

    def test_a_failed_lookup_is_reported_as_could_not_look_never_as_current(self):
        directory, poms = self.reactor()
        def broken(group, artifact):
            raise urllib.error.URLError("offline")
        behind, majors, unknown = pins.report(poms, broken)
        self.assertEqual([], behind)
        self.assertTrue(unknown and "org.x:x" in unknown[0])

    def test_a_pin_behind_is_reported(self):
        directory, poms = self.reactor()
        behind, _, unknown = pins.report(poms, lambda g, a: ["1.0", "1.1"])
        self.assertEqual(["org.x:x 1.0 -> 1.1"], behind)
        self.assertEqual([], unknown)


if __name__ == "__main__":
    unittest.main()
