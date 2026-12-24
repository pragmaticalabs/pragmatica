package org.pragmatica.aether.slice.blueprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.pragmatica.config.toml.BlueprintSections;

import static org.assertj.core.api.Assertions.assertThat;

/// #4412: `jbct:generate-blueprint` refuses a section that is not in [BlueprintSections], so a section the parser
/// starts to read without being listed there could not be written in an additions file. Scans the parser for the
/// section it names in each read of the document.
class BlueprintSectionsSourceScanTest {
    private static final Path PARSER = Path.of("src/main/java/org/pragmatica/aether/slice/blueprint/BlueprintParser.java");
    private static final Pattern READ = Pattern.compile("\\.(?:getString|getInt|getLong|getDouble|getBoolean|getStringList|getParsed"
                                                        + "|keys|hasSection|hasKey|getSection|getInlineTable|rawValue"
                                                        + "|getTableArray|hasTableArray)\\(\\s*\"([^\"]*)\"");

    @Test
    void parser_readsOnlyListedSections() throws IOException {
        var read = sectionsRead(Files.readString(PARSER));
        var listed = Stream.concat(BlueprintSections.SECTIONS.stream(), BlueprintSections.TABLE_ARRAYS.stream())
                           .collect(Collectors.toSet());

        assertThat(read).contains("", "slices", "security.overrides", "deployment.canary.stages");
        assertThat(listed).containsAll(read);
    }

    private static Set<String> sectionsRead(String source) {
        return READ.matcher(source)
                   .results()
                   .map(match -> match.group(1))
                   .collect(Collectors.toSet());
    }
}
