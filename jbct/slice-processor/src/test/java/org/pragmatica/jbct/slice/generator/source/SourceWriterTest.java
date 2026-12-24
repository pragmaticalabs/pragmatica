// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

import java.io.PrintWriter;
import java.io.StringWriter;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


class SourceWriterTest {
    private final StringWriter sink = new StringWriter();
    private final ImportTracker tracker = new ImportTracker("p.q");
    private final SourceWriter writer = SourceWriter.sourceWriter(new PrintWriter(sink), tracker, 0);
    private final String nl = System.lineSeparator();

    @Test
    void indentsFourSpacesPerLevel() {
        writer.line("a {");
        writer.indent();
        writer.line("b {");
        writer.indent();
        writer.line("c;");
        writer.outdent();
        writer.line("}");
        writer.outdent();
        writer.line("}");
        assertThat(sink.toString()).isEqualTo("a {" + nl + "    b {" + nl + "        c;" + nl + "    }" + nl + "}" + nl);
    }

    @Test
    void startsAtTheDepthItWasGiven() {
        var inner = SourceWriter.sourceWriter(new PrintWriter(sink), tracker, 2);

        inner.line("x;");
        assertThat(sink.toString()).isEqualTo("        x;" + nl);
    }

    @Test
    void blankLineIsNotIndented() {
        writer.indent();
        writer.blank();
        writer.line("x;");
        assertThat(sink.toString()).isEqualTo(nl + "    x;" + nl);
    }

    @Test
    void lineRendersTypesThroughTheOwnedTracker() {
        writer.line("var x = new $T($S);", TypeRef.of("a.b.Foo"), "k\"");
        writer.line(Code.of("$T.run();", TypeRef.of("a.b.Foo")));
        assertThat(sink.toString()).isEqualTo("var x = new Foo(\"k\\\"\");" + nl + "Foo.run();" + nl);
        assertThat(tracker.imports()).containsExactly("a.b.Foo");
        assertThat(writer.importTracker()).isSameAs(tracker);
    }

    @Test
    void multiLineCodeIndentsOnlyItsFirstLine() {
        writer.indent();
        writer.line("var x = $L;", "f(\n        a,\n    b)");
        assertThat(sink.toString()).isEqualTo("    var x = f(\n        a,\n    b);" + nl);
    }

    @Test
    void registerImportsWithoutWriting() {
        writer.register(TypeRef.of("a.b.Foo"));
        assertThat(sink.toString()).isEmpty();
        assertThat(tracker.imports()).containsExactly("a.b.Foo");
    }

    @Test
    void renderAnswersTheTextWithoutWritingIt() {
        var text = writer.render(Code.of("$T.class", TypeRef.of("a.b.Foo")));

        assertThat(text).isEqualTo("Foo.class");
        assertThat(sink.toString()).isEmpty();
    }

    @Test
    void printWriterEscapeSharesOrderAndGivesTheIndentOfDepthPlusExtra() {
        writer.indent();
        writer.line("before;");
        writer.withPrintWriter(2, (out, indent) -> out.println(indent + "raw;"));
        writer.line("after;");
        assertThat(sink.toString()).isEqualTo("    before;" + nl + "            raw;" + nl + "    after;" + nl);
    }
}
