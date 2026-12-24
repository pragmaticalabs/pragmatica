package org.pragmatica.jbct.maven;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.config.toml.BlueprintSections;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


/// The content of an additions file, to be written into the generated blueprint. Form and section names are checked
/// here; values are checked when the blueprint is published.
record BlueprintAdditions(String text, int securityOverrides) {
    static final BlueprintAdditions NONE = new BlueprintAdditions("", 0);
    /// The names the plugin writes itself.
    private static final List<String> GENERATED = List.of("id", "version", "slices");

    record Refused(List<String> offenders) implements Cause {
        static Refused refused(List<String> offenders) {
            return new Refused(List.copyOf(offenders));
        }

        @Override
        public String message() {
            return String.join("; ", offenders);
        }
    }

    static Result<BlueprintAdditions> blueprintAdditions(String content) {
        return TomlParser.parse(content).flatMap(doc -> accepted(content, doc));
    }

    private static Result<BlueprintAdditions> accepted(String content, TomlDocument doc) {
        var offenders = offenders(doc);

        return offenders.isEmpty()
               ? success(new BlueprintAdditions(block(content),
                                                doc.keys("security.overrides").size()))
               : Refused.refused(offenders).result();
    }

    private static List<String> offenders(TomlDocument doc) {
        var keys = doc.keys("").stream().flatMap(BlueprintAdditions::keyOffender);
        var sections = doc.sectionNames()
                          .stream()
                          .filter(name -> !name.isEmpty())
                          .flatMap(name -> offender("[" + name + "]", name, BlueprintSections.SECTIONS));
        var tableArrays = doc.tableArrayNames()
                             .stream()
                             .flatMap(name -> offender("[[" + name + "]]", name, BlueprintSections.TABLE_ARRAYS));

        return Stream.of(keys, sections, tableArrays)
                     .flatMap(offenders -> offenders)
                     .sorted()
                     .toList();
    }

    /// An unquoted dotted key lands in its section, so a root key holding a dot was quoted and names no section.
    private static Stream<String> keyOffender(String name) {
        return name.contains(".")
               ? Stream.of("quoted key '" + name + "' names no section, use a section header or an unquoted dotted key")
               : offender("key '" + name + "'", name, BlueprintSections.SECTIONS);
    }

    private static Stream<String> offender(String written, String name, Set<String> known) {
        if (GENERATED.contains(name)) {
            return Stream.of(written + " is generated and cannot be set here");
        }

        return known.contains(name)
               ? Stream.empty()
               : Stream.of("unknown " + written);
    }

    /// Ends with one empty line, so the generated `[[slices]]` start on their own line.
    private static String block(String content) {
        if (content.isBlank()) {
            return "";
        }

        return content.stripTrailing() + "\n\n";
    }
}
