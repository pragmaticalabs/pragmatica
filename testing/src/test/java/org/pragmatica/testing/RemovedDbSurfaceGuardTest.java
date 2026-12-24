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
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;

/// Fails the build when a pom of the reactor brings back the database surface #3927 removed: the supported set is
/// postgres-async (default) and JDBC, each with plain SQL and jOOQ, so no module or classpath may carry JPA or R2DBC.
///
/// Three inputs turn it red, each pinned by a planted-input test below:
/// - a removed module directory (`integrations/db/jpa`, `aether/resource/db-{r2dbc,jooq-r2dbc}`, `integrations/db/{r2dbc,jooq-r2dbc,postgres-r2dbc-adapter}`)
///   that holds a `pom.xml` again;
/// - any pom (comments ignored) that declares a `jakarta.persistence` or `org.hibernate` group, an artifact or
///   module of a removed module, anywhere, held or not;
/// - any pom outside [#R2DBC_LIBRARY_POMS] whose text names `r2dbc` (an `io.r2dbc` artifact, an `r2dbc-postgresql` driver,
///   a `*-r2dbc` module or property).
///
/// [#R2DBC_LIBRARY_POMS] lists the only poms that may name R2DBC (C-3927-1): the two dependency-management poms of
/// `r2dbc-spi` / `r2dbc-pool` and `db-jooq-async`, whose private `internal` adapter package runs on them. No R2DBC
/// module exists and none is published; `NoR2dbcInPublicSurfaceTest` (db-jooq-async) keeps the types out of its public
/// surface. An entry that no longer names `r2dbc` is reported as stale, so deleting the last R2DBC mention from a pom
/// forces its removal from the list.
class RemovedDbSurfaceGuardTest {
    static final Set<String> R2DBC_LIBRARY_POMS = Set.of("aether/resource/pom.xml",
                                                         "aether/resource/db-jooq-async/pom.xml",
                                                         "aether/pom.xml");

    private static final List<String> REMOVED_MODULE_DIRS = List.of("integrations/db/jpa",
                                                                    "aether/resource/db-r2dbc",
                                                                    "aether/resource/db-jooq-r2dbc",
                                                                    "integrations/db/r2dbc",
                                                                    "integrations/db/jooq-r2dbc",
                                                                    "integrations/db/postgres-r2dbc-adapter");
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern R2DBC = Pattern.compile("r2dbc", Pattern.CASE_INSENSITIVE);
    private static final Pattern JPA_STACK = Pattern.compile("<groupId>\\s*(jakarta\\.persistence|org\\.hibernate)[^<]*</groupId>");
    private static final Pattern REMOVED_ARTIFACT = Pattern.compile("<artifactId>\\s*(jpa|resource-db-r2dbc|resource-db-jooq-r2dbc|r2dbc|jooq-r2dbc|postgres-r2dbc-adapter)\\s*</artifactId>");
    private static final Pattern REMOVED_MODULE = Pattern.compile("<module>\\s*(\\.\\./)*([\\w/.-]*/)?(jpa|db-r2dbc|db-jooq-r2dbc|r2dbc|jooq-r2dbc|postgres-r2dbc-adapter)\\s*</module>");

    @Test
    void reactor_declaresNoJpaOrR2dbcOutsideTheR2dbcLibraryPoms() throws IOException {
        var root = repositoryRoot();

        assertThat(Files.isRegularFile(root.resolve("aether/resource/db-async/pom.xml")))
            .as("repository root %s must hold the supported db-async module (else the scan examines nothing)", root)
            .isTrue();
        assertThat(violations(root, R2DBC_LIBRARY_POMS))
            .as("the supported DB set is postgres-async and JDBC (each with plain SQL and jOOQ): no JPA, no R2DBC (#3927)")
            .isEmpty();
    }

    @Test
    void violations_removedModuleDirectoryWithAPom_isReported(@TempDir Path root) throws IOException {
        Files.writeString(Files.createDirectories(root.resolve("integrations/db/jpa")).resolve("pom.xml"), "<project/>");

        assertThat(violations(root, Set.of())).containsExactly("integrations/db/jpa: removed module directory holds a pom.xml again");
    }

    @Test
    void violations_plantedJakartaPersistence_isReportedEvenInAPendingPom(@TempDir Path root) throws IOException {
        pom(root, "integrations/db/pom.xml",
            "<dependency><groupId>jakarta.persistence</groupId><artifactId>jakarta.persistence-api</artifactId></dependency> io.r2dbc");

        assertThat(violations(root, Set.of("integrations/db/pom.xml")))
            .containsExactly("integrations/db/pom.xml: declares a jakarta.persistence / org.hibernate group");
    }

    @Test
    void violations_plantedRemovedArtifactAndModule_isReported(@TempDir Path root) throws IOException {
        pom(root, "a/pom.xml", "<dependency><artifactId>resource-db-r2dbc</artifactId></dependency>");
        pom(root, "b/pom.xml", "<modules><module>jpa</module></modules>");

        assertThat(violations(root, Set.of()))
            .containsExactly("a/pom.xml: names a removed module artifact (jpa, resource-db-r2dbc, resource-db-jooq-r2dbc, r2dbc, jooq-r2dbc, postgres-r2dbc-adapter)",
                             "a/pom.xml: names r2dbc outside the R2DBC library poms",
                             "b/pom.xml: names a removed module directory in <modules>");
    }

    @Test
    void violations_plantedDeletedR2dbcModules_areReported(@TempDir Path root) throws IOException {
        pom(root, "integrations/db/r2dbc/pom.xml", "<modules><module>jooq-r2dbc</module></modules>");
        pom(root, "x/pom.xml", "<dependency><artifactId>postgres-r2dbc-adapter</artifactId></dependency>");

        assertThat(violations(root, Set.of()))
            .contains("integrations/db/r2dbc: removed module directory holds a pom.xml again",
                      "integrations/db/r2dbc/pom.xml: names a removed module directory in <modules>",
                      "x/pom.xml: names a removed module artifact (jpa, resource-db-r2dbc, resource-db-jooq-r2dbc, r2dbc, jooq-r2dbc, postgres-r2dbc-adapter)");
    }

    @Test
    void violations_plantedIoR2dbcInAModule_isReported(@TempDir Path root) throws IOException {
        pom(root, "m/pom.xml", "<dependency><groupId>io.r2dbc</groupId><artifactId>r2dbc-pool</artifactId></dependency>");

        assertThat(violations(root, Set.of())).containsExactly("m/pom.xml: names r2dbc outside the R2DBC library poms");
    }

    @Test
    void violations_r2dbcInAnAllowedPomAndInComments_isNotReported(@TempDir Path root) throws IOException {
        pom(root, "p/pom.xml", "<r2dbc.version>1</r2dbc.version>");
        pom(root, "q/pom.xml", "<!-- io.r2dbc and jakarta.persistence and <module>jpa</module> are gone --><project/>");

        assertThat(violations(root, Set.of("p/pom.xml"))).isEmpty();
    }

    @Test
    void violations_allowedPomThatNoLongerNamesR2dbc_isReportedStale(@TempDir Path root) throws IOException {
        pom(root, "p/pom.xml", "<project/>");

        assertThat(violations(root, Set.of("p/pom.xml")))
            .containsExactly("p/pom.xml: no longer names r2dbc, remove it from R2DBC_LIBRARY_POMS");
    }

    private static void pom(Path root, String relative, String body) throws IOException {
        var file = root.resolve(relative);

        Files.createDirectories(file.getParent());
        Files.writeString(file, "<project>" + body + "</project>");
    }

    private static Path repositoryRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !Files.isDirectory(dir.resolve("testing/src/main/java"))) {
            dir = dir.getParent();
        }
        return dir == null ? Path.of("").toAbsolutePath() : dir;
    }

    static List<String> violations(Path root, Set<String> allowed) throws IOException {
        var found = new ArrayList<String>();

        for (var dir : REMOVED_MODULE_DIRS) {
            if (Files.isRegularFile(root.resolve(dir).resolve("pom.xml"))) {
                found.add(dir + ": removed module directory holds a pom.xml again");
            }
        }

        for (var file : SourceWalk.files(root)) {
            if (file.getFileName().toString().equals("pom.xml")) {
                var relative = root.relativize(file).toString().replace('\\', '/');
                var text = COMMENT.matcher(Files.readString(file)).replaceAll("");

                inspect(relative, text, allowed.contains(relative), found);
            }
        }
        return found;
    }

    private static void inspect(String relative, String text, boolean allowedPom, List<String> found) {
        if (JPA_STACK.matcher(text).find()) {
            found.add(relative + ": declares a jakarta.persistence / org.hibernate group");
        }
        if (REMOVED_ARTIFACT.matcher(text).find()) {
            found.add(relative + ": names a removed module artifact (jpa, resource-db-r2dbc, resource-db-jooq-r2dbc, r2dbc, jooq-r2dbc, postgres-r2dbc-adapter)");
        }
        if (REMOVED_MODULE.matcher(text).find()) {
            found.add(relative + ": names a removed module directory in <modules>");
        }

        var namesR2dbc = R2DBC.matcher(text).find();

        if (namesR2dbc && !allowedPom) {
            found.add(relative + ": names r2dbc outside the R2DBC library poms");
        }
        if (!namesR2dbc && allowedPom) {
            found.add(relative + ": no longer names r2dbc, remove it from R2DBC_LIBRARY_POMS");
        }
    }
}
