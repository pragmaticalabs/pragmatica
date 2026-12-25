package org.pragmatica.testlogging;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;


class SourceTextTest {
    @Test
    void withoutCommentLines_dropsCommentLines_andKeepsTheOthersInOrder(@TempDir Path scratch) throws IOException {
        var file = Files.writeString(scratch.resolve("A.java"), "/// doc\nclass A {\n    // note\n    int x; // trailing\n\n}");

        assertThat(SourceText.withoutCommentLines(file)).isEqualTo("class A {\n    int x; // trailing\n\n}\n");
    }

    @Test
    void withoutCommentLines_secondCall_answersFromTheKeptText(@TempDir Path scratch) throws IOException {
        var file = Files.writeString(scratch.resolve("B.java"), "class B {}\n");
        var first = SourceText.withoutCommentLines(file);

        Files.writeString(file, "class Changed {}\n");

        assertThat(SourceText.withoutCommentLines(file)).isSameAs(first);
    }
}
