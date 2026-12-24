package org.pragmatica.jbct.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.jbct.init.ProjectInitializer;

import static org.assertj.core.api.Assertions.assertThat;

/// #2530: the `jbct init --no-slice` pom takes its platform versions from the generator's resolved versions, never from a
/// literal in `templates/pom.xml.template`. Generated with distinct sentinels, a template that pins a release (older or not)
/// cannot carry them.
class GeneratedPomTemplateVersionsTest {
    private static final String JBCT = "7.1.0-jbct";
    private static final String CORE = "7.2.0-core";
    private static final Pattern PLATFORM_VERSION = Pattern.compile("<groupId>org\\.pragmatica[^<]*</groupId>\\s*<artifactId>[^<]*</artifactId>\\s*<version>([^<]*)</version>");

    @TempDir
    Path tempDir;

    @Test
    void noSliceProjectPom_platformVersionsAreTheGeneratorsOwn_andPinnedByProperty() throws Exception {
        var projectDir = tempDir.resolve("no-slice");
        var generated = ProjectInitializer.projectInitializer(projectDir, "org.example", "no-slice", JBCT, CORE).initialize();

        assertThat(generated.isSuccess()).isTrue();

        var pom = Files.readString(projectDir.resolve("pom.xml"));

        assertThat(pom).contains("<pragmatica-lite.version>" + CORE + "</pragmatica-lite.version>")
                       .contains("<jbct.version>" + JBCT + "</jbct.version>");
        assertThat(PLATFORM_VERSION.matcher(pom).results().map(match -> match.group(1)).filter(version -> !version.startsWith("${")))
                  .as("every org.pragmatica coordinate references a version property")
                  .isEmpty();
        assertThat(PLATFORM_VERSION.matcher(pom).results().count()).as("the pattern sees the platform coordinates").isPositive();
    }
}
