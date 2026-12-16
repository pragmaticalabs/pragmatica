package org.pragmatica.jbct.format.flow;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.jbct.format.FormatterConfig;
import org.pragmatica.jbct.shared.SourceFile;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;

/// The bounded, always-enabled slice of the corpus walk (#3691): every `.java` under `jbct/` (main and test sources)
/// goes through the formatter, which runs [org.pragmatica.jbct.format.ContentGuard] on its one exit, and through it a
/// second time. A refused file (a comment or code token dropped or changed) or a file whose second pass differs from its
/// first is listed by path. The whole-repository walk stays in [FlowCodebaseCheckTest] (disabled: about two minutes).
class FlowJbctCorpusTest {
    private static final long MAX_BYTES = 1_000_000L;
    private static final FlowFormatter FORMATTER = FlowFormatter.flowFormatter(FormatterConfig.defaultConfig());

    @Test
    void jbctSources_areNeverRefusedAndFormatIdempotently() throws IOException {
        var files = jbctSources();
        var problems = files.stream()
                            .map(FlowJbctCorpusTest::problem)
                            .filter(text -> !text.isEmpty())
                            .toList();

        assertThat(files).as("walk is not vacuous").hasSizeGreaterThan(100);
        assertThat(problems).as("files refused by the content guard or not idempotent").isEmpty();
    }

    private static List<Path> jbctSources() throws IOException {
        var root = Path.of("").toAbsolutePath();

        while (root != null && !Files.exists(root.resolve("jbct/jbct-format/pom.xml"))) {
            root = root.getParent();
        }
        assertThat(root).as("repository root").isNotNull();
        return SourceWalk.files(root.resolve("jbct"))
                         .stream()
                         .filter(p -> p.toString().endsWith(".java"))
                         .filter(p -> !p.toString().endsWith("Java25Parser.java"))
                         .filter(FlowJbctCorpusTest::small)
                         .toList();
    }

    private static boolean small(Path file) {
        try {
            return Files.size(file) < MAX_BYTES;
        } catch (IOException e) {
            return false;
        }
    }

    /// Empty when `file` formats and re-formats to the same text; otherwise the path and what went wrong.
    private static String problem(Path file) {
        var source = SourceFile.sourceFile(file)
                               .unwrap();
        var first = FORMATTER.format(source);

        if (first.isFailure()) {
            return file + ": refused: " + first.fold(cause -> cause.message(), ok -> "");
        }

        var second = FORMATTER.format(first.unwrap());

        return second.isFailure()
               ? file + ": second pass refused: " + second.fold(cause -> cause.message(), ok -> "")
               : second.unwrap().content().equals(first.unwrap().content()) ? "" : file + ": not idempotent";
    }
}
