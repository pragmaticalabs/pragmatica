package org.pragmatica.jbct.init;

import java.util.regex.Pattern;

import org.pragmatica.lang.Option;


/// Text insertions into a pom that a person may have edited: the rest of the file stays as it is.
///
/// What a plugin, a profile, a dependencyManagement or a comment holds does not belong to the project itself, so it is neither
/// taken for an entry of the project nor for the place of one (#2793).
record PomEdit(String text) {
    private static final String TESTING = "<!-- Testing -->";
    private static final String DEPENDENCIES_END = "</dependencies>";
    private static final String RESOURCES_END = "</resources>";
    private static final String BUILD = "<build>";
    private static final String PROCESSOR_PATHS_END = "</annotationProcessorPaths>";
    private static final Pattern COMMENT = Pattern.compile("(?s)<!--(?! Testing -->).*?-->");

    private static final Pattern FOREIGN = Pattern.compile("(?s)<(plugin|profile|dependencyManagement)(?:\\s[^>]*)?>.*?</\\1>");

    /// Whether the project itself, outside plugins, profiles and managed dependencies, holds a match.
    boolean holds(Pattern entry) {
        return entry.matcher(ownText())
                    .find();
    }

    /// Lines at the end of the project's dependencies, before its test dependencies where the scaffold's comment marks them.
    Option<PomEdit> withDependency(String lines) {
        var own = ownText();
        var end = own.indexOf(DEPENDENCIES_END);
        var testing = own.indexOf(TESTING,
                                  Math.max(0, own.indexOf("<dependencies>")));

        return position(testing >= 0 && testing < end
                        ? testing
                        : end).map(at -> insertedAt(at, lines));
    }

    /// Lines at the end of the project's resources. Declaring any resource replaces Maven's default one, so `defaultLines` go
    /// first when the project declared none.
    Option<PomEdit> withResource(String defaultLines, String lines) {
        var own = ownText();

        return position(own.indexOf(RESOURCES_END)).map(at -> insertedAt(at, lines))
                       .orElse(() -> position(own.indexOf(BUILD)).filter(_ -> !own.contains("<resources"))
                                             .map(at -> insertedAfterBuild(at + BUILD.length(),
                                                                           defaultLines + lines)));
    }

    /// Lines at the end of every list of annotation processors: each compiler configuration has its own.
    Option<PomEdit> withProcessorPath(String lines) {
        var edited = this;
        var at = text.lastIndexOf(PROCESSOR_PATHS_END);
        var found = position(at);

        while (at >= 0) {
            edited = edited.insertedAt(at, lines);
            at = text.lastIndexOf(PROCESSOR_PATHS_END, at - 1);
        }

        var result = edited;

        return found.map(_ -> result);
    }

    private PomEdit insertedAfterBuild(int at, String lines) {
        return new PomEdit(text.substring(0, at)
                          + "\n        <resources>\n" + lines
                          + "        </resources>" + text.substring(at));
    }

    /// Whole lines go in front of the line of the element at `at`, or right before the element when its line holds other text.
    private PomEdit insertedAt(int at, String lines) {
        var lineStart = text.lastIndexOf('\n', at) + 1;

        return text.substring(lineStart, at)
                   .isBlank()
               ? new PomEdit(text.substring(0, lineStart) + lines + text.substring(lineStart))
               : new PomEdit(text.substring(0, at) + "\n" + lines + text.substring(at));
    }

    private static Option<Integer> position(int at) {
        return Option.some(at).filter(index -> index >= 0);
    }

    /// The text with foreign parts blanked out, so that every position in it is a position in the text.
    private String ownText() {
        return blanked(FOREIGN, blanked(COMMENT, text));
    }

    private static String blanked(Pattern part, String text) {
        return part.matcher(text)
                   .replaceAll(match -> " ".repeat(match.group().length()));
    }
}
