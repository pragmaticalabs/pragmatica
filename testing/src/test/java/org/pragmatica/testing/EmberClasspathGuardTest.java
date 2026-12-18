/*
 *  Copyright (c) 2025-2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */

package org.pragmatica.testing;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// Ember ships the node's classpath and nothing a node would not have (#3927): a development runtime that carries a
/// driver or transport the node lacks lets a slice pass in Ember and fail on a node.
///
/// Ember depends on `aether/node` itself, so its own `pom.xml` lists only what it adds. Every compile/runtime
/// dependency Ember declares must therefore be one `aether/node/pom.xml` declares too, or be named in [#EMBER_OWN] with
/// the reason it is Ember's own. The list only shrinks or grows by a deliberate edit here: a new dependency in Ember
/// (an R2DBC pool, say) turns this red, and an entry that Ember no longer declares is reported as stale.
class EmberClasspathGuardTest {
    /// What Ember declares that the node does not, and why.
    static final Set<String> EMBER_OWN = Set.of("node",              // the runtime Ember embeds
                                                "toml",              // EmberConfig parses its TOML with TomlParser directly (node gets it through aether-config)
                                                "h2",                // EmberH2Server runs the embedded H2 database
                                                "postgresql",        // the JDBC driver of the default JDBC transport: Forge examples connect with jdbc_url
                                                "junit-jupiter-engine"); // Ember is a test harness module: its compile classpath carries the engine

    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern SECTIONS = Pattern.compile("<(dependencyManagement|build|profiles|pluginManagement)>.*?</\\1>", Pattern.DOTALL);
    private static final Pattern DEPENDENCY = Pattern.compile("<dependency>(.*?)</dependency>", Pattern.DOTALL);
    private static final Pattern ARTIFACT = Pattern.compile("<artifactId>\\s*([^<\\s]+)\\s*</artifactId>");
    private static final Pattern SCOPE = Pattern.compile("<scope>\\s*([^<\\s]+)\\s*</scope>");

    @Test
    void ember_declaresNothingTheNodeDoesNotExceptItsOwn() throws IOException {
        var root = repositoryRoot();
        var ember = root.resolve("aether/ember/pom.xml");
        var node = root.resolve("aether/node/pom.xml");

        assertThat(Files.isRegularFile(ember) && Files.isRegularFile(node))
            .as("repository root %s must hold aether/ember and aether/node (else the comparison examines nothing)", root)
            .isTrue();
        assertThat(violations(Files.readString(ember), Files.readString(node), EMBER_OWN))
            .as("Ember must ship the node classpath: add the dependency to the node, or name it in EMBER_OWN with its reason")
            .isEmpty();
    }

    @Test
    void violations_plantedExtraDependency_isReported() {
        var ember = pom(dependency("core", "compile"), dependency("r2dbc-pool", "compile"));
        var node = pom(dependency("core", "compile"));

        assertThat(violations(ember, node, Set.of())).containsExactly("r2dbc-pool: declared by Ember, not by the node");
    }

    @Test
    void violations_testScopeCommentsAndOwnEntries_areNotReported() {
        var ember = pom(dependency("core", "compile"), dependency("testing", "test"), dependency("h2", "compile"),
                        "<!-- <dependency><artifactId>r2dbc-pool</artifactId></dependency> -->");
        var node = pom(dependency("core", "compile"));

        assertThat(violations(ember, node, Set.of("h2"))).isEmpty();
    }

    @Test
    void violations_ownEntryEmberNoLongerDeclares_isReportedStale() {
        assertThat(violations(pom(dependency("core", "compile")), pom(dependency("core", "compile")), Set.of("h2")))
            .containsExactly("h2: listed in EMBER_OWN but Ember no longer declares it");
    }

    private static String dependency(String artifact, String scope) {
        return "<dependency><groupId>g</groupId><artifactId>" + artifact + "</artifactId><scope>" + scope + "</scope></dependency>";
    }

    private static String pom(String... parts) {
        return "<project><dependencies>" + String.join("", parts) + "</dependencies>"
               + "<dependencyManagement><dependencies>" + dependency("managed-only", "compile") + "</dependencies></dependencyManagement></project>";
    }

    private static Path repositoryRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !Files.isDirectory(dir.resolve("testing/src/main/java"))) {
            dir = dir.getParent();
        }
        return dir == null ? Path.of("").toAbsolutePath() : dir;
    }

    static List<String> violations(String emberPom, String nodePom, Set<String> own) {
        var ember = shipped(emberPom);
        var node = shipped(nodePom);
        var found = new ArrayList<String>();

        for (var artifact : ember) {
            if (!node.contains(artifact) && !own.contains(artifact)) {
                found.add(artifact + ": declared by Ember, not by the node");
            }
        }
        for (var artifact : new TreeSet<>(own)) {
            if (!ember.contains(artifact)) {
                found.add(artifact + ": listed in EMBER_OWN but Ember no longer declares it");
            }
        }
        return found;
    }

    /// The artifacts a module declares for its main classpath: compile, runtime and provided scopes, outside
    /// `dependencyManagement`, plugins and profiles, comments ignored.
    private static Set<String> shipped(String pom) {
        var text = SECTIONS.matcher(COMMENT.matcher(pom).replaceAll("")).replaceAll("");
        var artifacts = new TreeSet<String>();
        var dependencies = DEPENDENCY.matcher(text);

        while (dependencies.find()) {
            var body = dependencies.group(1);
            var scope = SCOPE.matcher(body);
            var artifact = ARTIFACT.matcher(body);

            if (artifact.find() && (!scope.find() || !scope.group(1).equals("test"))) {
                artifacts.add(artifact.group(1));
            }
        }
        return artifacts;
    }
}
