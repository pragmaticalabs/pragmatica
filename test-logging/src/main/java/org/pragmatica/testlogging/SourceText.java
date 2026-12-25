package org.pragmatica.testlogging;

import java.io.IOException;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;


/// The text of a source file without its comment lines, for tests that scan sources for a symbol (beside [SourceWalk]), so a
/// javadoc mention is not a use. A comment line is one whose first non-blank characters are `//`; block comments and trailing
/// comments stay. Every remaining line ends with `\n`.
///
/// The text is built in time linear in the file's size and kept for the life of the JVM, so the scans of one test run read each
/// file once. A file changed after its first read is served as first read: use it for the repository's sources, or for a scratch
/// file that is complete before the first scan. The text is held softly: for the repository's main sources (about 36 MB) it is at
/// most about 72 MB (two bytes per character), and the collector takes it back before the heap runs out, after which the file is
/// read again. Test-only.
public final class SourceText {
    private static final Map<Path, SoftReference<String>> TEXTS = new ConcurrentHashMap<>();

    private SourceText() {}

    /// The lines of `file` that are not comment lines, each followed by `\n`.
    ///
    /// @throws IOException if the file cannot be read as UTF-8
    // An IOException fails the calling test, as with SourceWalk; this module has no Result type to carry it.
    @SuppressWarnings("JBCT-EX-01")
    public static String withoutCommentLines(Path file) throws IOException {
        var key = file.toAbsolutePath();
        var kept = TEXTS.get(key);
        var text = kept == null
                   ? null
                   : kept.get();

        if (text == null) {
            text = read(key);
            TEXTS.put(key, new SoftReference<>(text));
        }

        return text;
    }

    // An IOException fails the calling test, as with SourceWalk; this module has no Result type to carry it.
    @SuppressWarnings("JBCT-EX-01")
    private static String read(Path file) throws IOException {
        return Files.readAllLines(file)
                    .stream()
                    .filter(line -> !line.stripLeading()
                                         .startsWith("//"))
                    .map(line -> line + "\n")
                    .collect(Collectors.joining());
    }
}
