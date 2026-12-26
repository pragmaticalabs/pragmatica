package org.pragmatica.cluster.node;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// Compiles a consumer of [WorkerNode] in memory: an engine-only call on it has to be a compile error.
class WorkerNodeSurfaceTest {
    private static final String CONSUMER = """
        import org.pragmatica.cluster.node.WorkerNode;

        class Consumer {
            boolean read(WorkerNode<?> node) {
                return node.%s();
            }
        }
        """;

    @TempDir
    private Path output;

    /// Positive control: without it a broken compile classpath would make the refusal below pass for the wrong reason.
    @Test
    void workerNodeConsumer_readsCatchUpState_compiles() {
        assertThat(errorsFor("isPendingCatchUp")).isEmpty();
    }

    @Test
    void workerNodeConsumer_callsIsActive_doesNotCompile() {
        assertThat(errorsFor("isActive")).singleElement()
                                         .asString()
                                         .contains("isActive");
    }

    private List<String> errorsFor(String member) {
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var options = List.of("-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", output.toString());

        ToolProvider.getSystemJavaCompiler()
                    .getTask(null, null, diagnostics, options, null, List.of(source(CONSUMER.formatted(member))))
                    .call();

        return diagnostics.getDiagnostics()
                          .stream()
                          .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                          .map(diagnostic -> diagnostic.getMessage(null))
                          .toList();
    }

    private static JavaFileObject source(String code) {
        return new SimpleJavaFileObject(URI.create("string:///Consumer.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return code;
            }
        };
    }
}
