package org.pragmatica.scriptgate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.pragmatica.lang.Result;
import org.pragmatica.scriptgate.TestPropertyScan.Index;
import org.pragmatica.scriptgate.TestPropertyScan.Scope;
import org.pragmatica.testlogging.SourceWalk;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;


/// #3759 staleness guard - every system property a JVM under surefire/failsafe can read is declared in a pom's
/// `systemPropertyVariables` (or an `argLine`), or is listed below with the reason it is not.
///
/// What the declaration buys: every property a test JVM reads is part of the effective surefire/failsafe configuration, visible and
/// checked in one place (a build-cache extension, if one is enabled, keys on that configuration; none is configured in the repo
/// today). The unset ones stay absent in the fork (UnsetPropertyPruner). This test is what keeps the declaration from decaying. [TestPropertyScan] enumerates the reads from the sources on every run (no hand list of reads),
/// over `src/test` AND `src/main`: a read in `src/main` runs inside a test JVM whenever a test exercises that code.
///
/// A new `System.getProperty("x.y")` anywhere, with no declaration and no entry here, turns [#testReads_areDeclaredOrExempt] or
/// [#mainReads_areDeclaredOrExempt] red; [#aPlantedUndeclaredRead_isReported] pins that this is so, on a planted source.
///
/// To go green after adding a read: declare the property in the root pom (`<properties>` as `${test.unset}`, and in BOTH
/// `systemPropertyVariables` blocks as `${name}`; [#everyKnob_isWiredIntoSurefireAndFailsafe] checks the pairing), or classify it in
/// [#EXEMPT] / [#DYNAMIC] with a reason.
///
/// The limit this guard states instead of hiding: a system property table SCAN (`SystemPropertyConfigSource`, `ConfigurationProvider.
/// withSystemProperties("aether.")`) reads names nobody can list, and a prefix has no pom form, so it cannot be keyed. What bounds it
/// is the CLOSED set of prefixes ([#PREFIXES]) and of whole-table readers ([#BULK_READERS]): a new prefix or reader is red until it is
/// classified. An ad-hoc `-Daether.<config key>=` typed on a developer command line therefore stays outside the declared set.
class DeclaredTestPropertiesTest {
    /// Read in some JVM, never declared, with the reason it need not be. Each entry must still be read (a stale one is red).
    private static final Map<String, String> EXEMPT = exemptions();
    /// Unresolvable name positions, by file: the names that file reads there, each of which must be declared or exempt.
    private static final Map<String, Dynamic> DYNAMIC = dynamics();
    /// Prefixes a config provider scans system properties for, with why that is bounded.
    private static final Map<String, String> PREFIXES = prefixes();
    /// Files that read the whole system property table, with why that is bounded.
    private static final Map<String, String> BULK_READERS = bulkReaders();

    /// Files whose prefix argument is a parameter, not a prefix: the definition of the scan itself, and a test helper whose callers
    /// pass `aether.` (already in [#PREFIXES]).
    private static final Set<String> PREFIX_DEFINITIONS = Set.of("integrations/config/config-service/src/main/java/org/pragmatica/config/ConfigurationProvider.java",
                                                                 "integrations/config/config-service/src/main/java/org/pragmatica/config/source/SystemPropertyConfigSource.java",
                                                                 "aether/resource/api/src/test/java/org/pragmatica/aether/resource/TopicConfigTest.java");

    private static final Pattern KNOB = Pattern.compile("<([\\w.\\-]+)>\\$\\{test\\.unset\\}</\\1>");
    private static Index index;
    private static Map<String, String> poms;
    private static Set<String> declared;

    record Dynamic(String reason, Set<String> names) {}

    @BeforeAll
    static void scanRepository() {
        var root = ScriptRunner.repoRoot();

        index = TestPropertyScan.scan(root);
        poms = poms(root);
        declared = TestPropertyScan.declared(poms);
    }

    @Test
    void testReads_areDeclaredOrExempt() {
        assertNoUndeclaredReads(index, Scope.TEST, "src/test");
    }

    @Test
    void mainReads_areDeclaredOrExempt() {
        assertNoUndeclaredReads(index, Scope.MAIN, "src/main (reachable from any test that runs that code)");
    }

    /// The guard itself: the one assertion both the repository run and the planted-file run go through.
    private static void assertNoUndeclaredReads(Index scanned, Scope scope, String where) {
        assertThat(TestPropertyScan.undeclared(scanned,
                                               scope,
                                               declared,
                                               EXEMPT.keySet())).as("system properties read under " + where
                                                                   + " with no declaration (name -> first site). Declare in the root pom, or classify in EXEMPT")
                  .isEmpty();
    }

    @Test
    void aPlantedReadInASourceTree_failsTheGuard(@TempDir Path tree) {
        plant(tree);
        var planted = TestPropertyScan.scan(tree);

        assertThatThrownBy(() -> assertNoUndeclaredReads(planted, Scope.TEST, "src/test")).isInstanceOf(AssertionError.class)
                          .hasMessageContaining("x.y")
                          .hasMessageContaining("planted/src/test/java/Planted.java:1");
    }

    private static void plant(Path tree) {
        var source = Result.lift(() -> Files.createDirectories(tree.resolve("planted/src/test/java"))).unwrap();

        Result.lift(() -> Files.writeString(source.resolve("Planted.java"),
                                            "class Planted { String v = System.getProperty(\"x.y\"); }\n")).unwrap();
    }

    @Test
    void unresolvedReads_areClassifiedAndTheirNamesDeclared() {
        var unresolved = new ArrayList<String>();

        for (var scope : Scope.values()) {
            TestPropertyScan.reads(index, scope)
                            .unresolved()
                            .stream()
                            .filter(read -> !DYNAMIC.containsKey(read.file()))
                            .forEach(read -> unresolved.add(read.where() + " " + read.token()));
        }

        assertThat(unresolved).as("reads whose name the scan cannot resolve; list the file in DYNAMIC with the names it reads")
                  .isEmpty();
        DYNAMIC.forEach((file, dynamic) -> assertThat(dynamic.names()).as("names read at an unresolved site in " + file)
                                                     .allSatisfy(name -> assertThat(declared.contains(name) || EXEMPT.containsKey(name)).as(name)
                                                                                   .isTrue()));
    }

    @Test
    void dynamicEntries_stillHaveAnUnresolvedReadAndNameTheirProperties() {
        var files = new TreeSet<String>();

        for (var scope : Scope.values()) {
            TestPropertyScan.reads(index, scope).unresolved().forEach(read -> files.add(read.file()));
        }

        var stale = DYNAMIC.keySet().stream().filter(file -> !files.contains(file)).toList();

        assertThat(stale).as("DYNAMIC files with no unresolved read left (delete them)").isEmpty();
        var missing = new ArrayList<String>();

        DYNAMIC.forEach((file, dynamic) -> dynamic.names()
                                                  .stream()
                                                  .filter(name -> !text(file).contains("\"" + name + "\""))
                                                  .forEach(name -> missing.add(file + " does not mention " + name)));
        assertThat(missing).as("DYNAMIC names must be spelled in the file they classify").isEmpty();
    }

    @Test
    void exemptions_stillNeededAndNeverDeclared() {
        var read = new TreeSet<String>();

        for (var scope : Scope.values()) {
            read.addAll(TestPropertyScan.reads(index, scope).named().keySet());
        }

        assertThat(EXEMPT.keySet().stream().filter(name -> !read.contains(name)).toList()).as("EXEMPT names nobody reads any more (delete them)")
                  .isEmpty();
        assertThat(EXEMPT.keySet().stream().filter(declared::contains).toList()).as("EXEMPT names that are declared now (delete them)")
                  .isEmpty();
    }

    @Test
    void everyKnob_isWiredIntoSurefireAndFailsafe() {
        var root = poms.get("pom.xml");
        var knobs = knobs(root);
        var blocks = TestPropertyScan.blocks(root);
        var problems = new ArrayList<String>();

        assertThat(blocks).as("the root pom configures surefire and failsafe, one systemPropertyVariables block each")
                  .hasSize(2);
        for (var knob : knobs) {
            for (var block : blocks) {
                if (!block.contains("<" + knob + ">${" + knob + "}</" + knob + ">")) {
                    problems.add(knob + " is not passed through as ${" + knob + "} in every block");
                }
            }
        }

        assertThat(problems).as("a knob defaulted in <properties> must be forwarded by both plugins").isEmpty();
        assertThat(knobs).as("the knob list the pom defaults is not empty").isNotEmpty();
    }

    @Test
    void everyKnob_isReadSomewhere() {
        var read = new TreeSet<String>();

        for (var scope : Scope.values()) {
            read.addAll(TestPropertyScan.reads(index, scope).named().keySet());
        }

        DYNAMIC.values().forEach(dynamic -> read.addAll(dynamic.names()));
        var dead = knobs(poms.get("pom.xml")).stream().filter(knob -> !read.contains(knob)).toList();

        assertThat(dead).as("knobs the root pom declares that no source reads (delete the declaration)").isEmpty();
    }

    @Test
    void systemPropertyTableScans_areAClosedSet() {
        var prefixes = TestPropertyScan.prefixes(index);

        assertThat(prefixes.named().keySet()).as("prefixes handed to a system-property config source: add to PREFIXES with the bound, or fix the read")
                  .containsExactlyInAnyOrderElementsOf(PREFIXES.keySet());
        assertThat(prefixes.unresolved()
                           .stream()
                           .map(TestPropertyScan.Unresolved::file)
                           .filter(file -> !PREFIX_DEFINITIONS.contains(file))
                           .toList()).as("prefix arguments the scan cannot resolve, outside the scan's own definition")
                  .isEmpty();
        assertThat(TestPropertyScan.bulkReads(index)
                                   .stream()
                                   .map(site -> site.substring(0,
                                                               site.lastIndexOf(':')))
                                   .distinct()
                                   .toList()).as("files reading the whole system property table: add to BULK_READERS with the bound")
                  .containsExactlyInAnyOrderElementsOf(BULK_READERS.keySet());
    }

    @Test
    void aPlantedUndeclaredRead_isReported() {
        var planted = index("m/src/test/java/Plant.java",
                            "class Plant { String v = System.getProperty(\"plant.undeclared\", \"d\"); }");
        var plantedMain = index("m/src/main/java/Plant.java",
                                "class Plant { int v = Integer.getInteger(\"plant.main\", 1); }");

        assertThat(TestPropertyScan.undeclared(planted, Scope.TEST, Set.of("something.else"), Set.of())).containsOnlyKeys("plant.undeclared");
        assertThat(TestPropertyScan.undeclared(planted,
                                               Scope.MAIN,
                                               Set.of(),
                                               Set.of())).as("a src/test read is not a src/main read")
                  .isEmpty();
        assertThat(TestPropertyScan.undeclared(plantedMain, Scope.MAIN, Set.of(), Set.of())).containsOnlyKeys("plant.main");
        assertThat(TestPropertyScan.undeclared(planted,
                                               Scope.TEST,
                                               Set.of("plant.undeclared"),
                                               Set.of())).as("declared: green")
                  .isEmpty();
        assertThat(TestPropertyScan.undeclared(planted,
                                               Scope.TEST,
                                               Set.of(),
                                               Set.of("plant.undeclared"))).as("exempt: green")
                  .isEmpty();
    }

    @Test
    void theScan_findsEveryReadFormAndNothingElse() {
        var source = """
                     interface Names { String BASE = "chain.value"; String ALIAS = BASE; }
                     class Forms {
                         static final String LOCAL = "local.constant";
                         // System.getProperty("in.comment")
                         /* Boolean.getBoolean("in.block.comment") */
                         String text = \"""
                                       System.getProperty("in.text.block")
                                       \""";
                         void reads(String variable) {
                             System.getProperty("literal.name");
                             Boolean.getBoolean("boolean.name");
                             Integer.getInteger("integer.name", 1);
                             Long.getLong("long.name");
                             System.getProperty(LOCAL);
                             Integer.getInteger(Names.ALIAS);
                             System.getProperty(variable);
                             var f = System::getProperty;
                             var all = System.getProperties();
                             String quoted = "System.getProperty(\\\"in.string\\\") System::getProperty System.getProperties()";
                             System.getenv("NOT_A_PROPERTY");
                         }
                         @EnabledIfSystemProperty(named = "annotation.name", matches = ".+")
                         void annotated() {}
                     }
                     """;
        var reads = TestPropertyScan.reads(index("m/src/test/java/Forms.java", source), Scope.TEST);

        assertThat(reads.named().keySet()).containsExactlyInAnyOrder("literal.name",
                                                                     "boolean.name",
                                                                     "integer.name",
                                                                     "long.name",
                                                                     "local.constant",
                                                                     "chain.value",
                                                                     "annotation.name");
        assertThat(reads.unresolved()).extracting(TestPropertyScan.Unresolved::token)
                  .containsExactlyInAnyOrder("variable", "");
        assertThat(TestPropertyScan.bulkReads(index("m/src/test/java/Forms.java", source))).hasSize(1);
    }

    @Test
    void thePomScan_readsBlocksAndArgLinesAndSkipsComments() {
        var pom = """
                  <project>
                    <!-- <systemPropertyVariables><commented.out>x</commented.out></systemPropertyVariables> -->
                    <configuration>
                      <argLine>-Xmx1g -Dfrom.argline=1 ${other}</argLine>
                      <systemPropertyVariables>
                        <from.block>${from.block}</from.block>
                      </systemPropertyVariables>
                    </configuration>
                  </project>
                  """;

        assertThat(TestPropertyScan.declared(Map.of("pom.xml", pom))).containsExactlyInAnyOrder("from.block",
                                                                                                "from.argline");
    }

    private static Index index(String file, String source) {
        return Index.index(List.of(TestPropertyScan.facts(file, source)));
    }

    private static Set<String> knobs(String rootPom) {
        var properties = rootPom.substring(rootPom.indexOf("<properties>"), rootPom.indexOf("</properties>"));
        var knobs = new TreeSet<String>();

        KNOB.matcher(properties).results().forEach(match -> knobs.add(match.group(1)));

        return knobs;
    }

    private static Map<String, String> poms(Path root) {
        var poms = new TreeMap<String, String>();

        for (var path : Result.lift(() -> SourceWalk.files(root)).unwrap()) {
            if (path.getFileName().toString().equals("pom.xml")) {
                poms.put(root.relativize(path).toString(),
                         Result.lift(() -> Files.readString(path)).unwrap());
            }
        }

        return poms;
    }

    private static String text(String file) {
        try {
            return Files.readString(ScriptRunner.repoRoot().resolve(file));
        } catch (IOException e) {
            return fail("cannot read " + file, e);
        }
    }

    private static Map<String, String> exemptions() {
        var jvm = "JVM-standard: set by the JVM in every fork, never a -D input of this build";
        var surefire = "provided by surefire/failsafe in every fork";
        var exempt = new TreeMap<String, String>();

        for (var name : List.of("java.home",
                                "java.class.path",
                                "java.version",
                                "java.io.tmpdir",
                                "os.name",
                                "os.arch",
                                "user.dir")) {
            exempt.put(name, jvm);
        }

        exempt.put("basedir", surefire);
        exempt.put("surefire.test.class.path", surefire);
        exempt.put("maven.repo.local",
                   "an environment path of the tree: declaring it puts the host path into the effective configuration of every tree (a keyed cache would never hit); tests save and restore it around their own value");
        exempt.put("bench.dir",
                   "aether-stream-benchmark scratch location, an optional -D of the on-demand benchmark profile; no test passes it, the default is java.io.tmpdir");
        exempt.put("bench.allowMemoryStore",
                   "aether-stream-benchmark opt-in to a memory file system as the bench directory, an optional -D of the on-demand benchmark profile; no test or CI job passes it, the default refuses one");
        exempt.put("pragmatica.time.seed",
                   "ControlledTime replay, an optional -D typed by a person to repeat a failed run with its seed; no build or CI job sets it, the default is random");
        exempt.put("unsetknobs.scratch.unset", "scratch name UnsetKnobsTest writes and removes itself");
        exempt.put("unsetknobs.scratch.given", "scratch name UnsetKnobsTest writes and removes itself");
        exempt.put("unsetknobs.scratch.empty", "scratch name UnsetKnobsTest writes and removes itself");

        exempt.put("jbct.probe.count",
                   "by-hand measurement: DiscardedFailureCountTest runs only when a developer passes it with -D; unset means skipped");

        return exempt;
    }

    private static Map<String, Dynamic> dynamics() {
        var dynamics = new TreeMap<String, Dynamic>();

        dynamics.put("aether/aether-config/src/main/java/org/pragmatica/aether/config/JvmVulnerabilityGate.java",
                     new Dynamic("production wiring `Sources.sources(System::getProperty, ...)`: the gate asks the function for its seam and os.arch by name",
                                 Set.of("aether.jvm-gate.runtime-version", "os.arch")));
        dynamics.put("aether/resource/api/src/test/java/org/pragmatica/aether/resource/SharedPoolsFrayTest.java",
                     new Dynamic("bump/read pair over counters the test writes itself; the names are the test's own",
                                 Set.of()));
        dynamics.put("generated-project-gate/src/test/java/org/pragmatica/generatedgate/GeneratedProjectsBuildIT.java",
                     new Dynamic("require(name) over the gate.* properties generated-project-gate/pom.xml declares in its failsafe block",
                                 Set.of("gate.maven.home", "gate.repo.local", "gate.version")));

        return dynamics;
    }

    private static Map<String, String> prefixes() {
        var prefixes = new TreeMap<String, String>();

        prefixes.put("aether.",
                     "Main and ForgeServer config: the names it can reach are the aether.* config keys; the names a CI or temper command passes are declared (ci.yml, fsm2-engine.yml, s3-tests.yml); an ad-hoc -Daether.<key> is the stated limit");
        prefixes.put("terra.", "TerraConfiguration's own prefix; no test passes a -D under it");
        prefixes.put("configtest.", "ConfigurationProviderTest's own prefix, set and cleared by that test");
        prefixes.put("test.config.", "SystemPropertyConfigSourceTest's own prefix, set and cleared by that test");

        return prefixes;
    }

    private static Map<String, String> bulkReaders() {
        var readers = new TreeMap<String, String>();

        readers.put("integrations/config/config-service/src/main/java/org/pragmatica/config/source/SystemPropertyConfigSource.java",
                    "the prefix scan itself: bounded by PREFIXES");
        readers.put("test-plan-witness/src/main/java/org/pragmatica/witness/UnsetPropertyPruner.java",
                    "removes only sentinel-valued entries, reads no value for a decision");

        return readers;
    }
}
