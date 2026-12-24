package org.pragmatica.jbct.init;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import static org.assertj.core.api.Assertions.assertThat;

/// #2530: the platform versions of a generated project come from the generator's resolved versions, never from a literal in a
/// template. Each version is generated as a distinct sentinel; a template that pins a release (older or not) cannot carry the
/// sentinel, so the property or the dependency reference that pins it fails here.
class GeneratedPomVersionsTest {
    private static final String JBCT = "7.1.0-jbct";
    private static final String CORE = "7.2.0-core";
    private static final String AETHER = "7.3.0-aether";

    @TempDir
    Path tempDir;

    @Test
    void sliceProjectPom_platformVersionsAreTheGeneratorsOwn_andPinnedByProperty() throws Exception {
        var projectDir = tempDir.resolve("pom-versions");

        var generated = SliceProjectInitializer.sliceProjectInitializer(projectDir, "org.example", "pom-versions", "", JBCT, CORE, AETHER)
                                               .flatMap(SliceProjectInitializer::initialize);

        assertThat(generated.isSuccess()).isTrue();

        var pom = parse(projectDir.resolve("pom.xml"));

        assertThat(properties(pom)).containsEntry("pragmatica-lite.version", CORE)
                                   .containsEntry("aether.version", AETHER)
                                   .containsEntry("jbct.version", JBCT);
        assertThat(platformCoordinatesWithLiteralVersion(pom)).as("every org.pragmatica coordinate references a version property").isEmpty();
    }

    @Test
    void platformCoordinatesWithLiteralVersion_findsAPinnedOldCore() throws Exception {
        var pinned = """
            <project>
              <dependencies>
                <dependency>
                  <groupId>org.pragmatica-lite</groupId>
                  <artifactId>core</artifactId>
                  <version>1.0.0-rc5</version>
                </dependency>
                <dependency>
                  <groupId>org.pragmatica-lite</groupId>
                  <artifactId>other</artifactId>
                  <version>${pragmatica-lite.version}</version>
                </dependency>
              </dependencies>
            </project>
            """;
        var file = Files.writeString(tempDir.resolve("pinned.xml"), pinned);

        assertThat(platformCoordinatesWithLiteralVersion(parse(file))).containsExactly("org.pragmatica-lite:core:1.0.0-rc5");
    }

    static Element parse(Path file) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file.toFile()).getDocumentElement();
    }

    static Map<String, String> properties(Element pom) {
        var found = new TreeMap<String, String>();

        children(children(pom, "properties").getFirst()).forEach(property -> found.put(property.getTagName(), property.getTextContent().trim()));
        return found;
    }

    /// `group:artifact:version` of every dependency, plugin or extension of `org.pragmatica*` whose version is not a `${...}` reference.
    static List<String> platformCoordinatesWithLiteralVersion(Element pom) {
        var found = new ArrayList<String>();
        var coordinates = pom.getElementsByTagName("*");

        for (int i = 0; i < coordinates.getLength(); i++) {
            var element = (Element) coordinates.item(i);

            if (isCoordinate(element)) {
                collectLiteral(element, found);
            }
        }
        return found;
    }

    private static boolean isCoordinate(Element element) {
        return List.of("dependency", "plugin", "extension").contains(element.getTagName());
    }

    private static void collectLiteral(Element coordinate, List<String> found) {
        var group = text(coordinate, "groupId");
        var version = text(coordinate, "version");

        if (group.startsWith("org.pragmatica") && !version.isEmpty() && !version.startsWith("${")) {
            found.add(group + ":" + text(coordinate, "artifactId") + ":" + version);
        }
    }

    private static String text(Element parent, String name) {
        return children(parent, name).stream().findFirst().map(element -> element.getTextContent().trim()).orElse("");
    }

    private static List<Element> children(Element parent) {
        var found = new ArrayList<Element>();

        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) {
                found.add(element);
            }
        }
        return found;
    }

    private static List<Element> children(Element parent, String name) {
        return children(parent).stream().filter(element -> element.getTagName().equals(name)).toList();
    }
}
