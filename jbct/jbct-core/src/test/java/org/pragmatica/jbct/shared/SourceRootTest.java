package org.pragmatica.jbct.shared;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;


/// The order in which a source root lists its files (#4336): by path string, whatever order the directory gives.
class SourceRootTest {
    @TempDir
    Path temp;

    @Test
    void findJavaFiles_returnsPathStringOrder_forFilesCreatedInMixedOrder() throws IOException {
        var names = IntStream.range(0, 40)
                             .map(i -> i * 17 % 40)
                             .mapToObj(i -> "p/C%02d.java".formatted(i))
                             .toList();

        assertEquals(names.stream().sorted().toList(), foundAfterCreating(names));
    }

    /// `-` sorts before the separator, so the path strings and a walk that sorts each directory disagree here.
    @Test
    void findJavaFiles_comparesWholePaths_notDirectoryByDirectory() throws IOException {
        assertEquals(List.of("a-b/A.java", "a/Z.java"), foundAfterCreating(List.of("a/Z.java", "a-b/A.java")));
    }

    private List<String> foundAfterCreating(List<String> names) throws IOException {
        for (var name : names) {
            var file = temp.resolve(name);

            Files.createDirectories(file.getParent());
            Files.writeString(file, "class C {}\n");
        }

        return SourceRoot.sourceRoot(temp)
                         .flatMap(SourceRoot::findJavaFiles)
                         .fold(cause -> fail(cause.message()), this::relative);
    }

    private List<String> relative(List<Path> files) {
        return files.stream()
                    .map(temp::relativize)
                    .map(Path::toString)
                    .toList();
    }
}
