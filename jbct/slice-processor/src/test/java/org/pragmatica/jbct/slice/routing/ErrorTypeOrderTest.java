// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.jbct.slice.routing;

import com.google.testing.compile.Compiler;
import com.google.testing.compile.JavaFileObjects;
import org.junit.jupiter.api.Test;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/// Pins that the error-type order feeding the generated routes switch (and its imports) does not depend on
/// the order javac enumerates the types: the same set, in any input order, maps to the same list.
class ErrorTypeOrderTest {
    private static final String SOURCE = """
        package sample;

        import org.pragmatica.lang.Cause;

        public class Errors {
            public interface Base extends Cause {}
            public record Mid(String m) implements Base { public String message() { return m; } }
            public record Leaf(String m) implements Base { public String message() { return m; } }
            public record BuyError(String m) implements Cause { public String message() { return m; } }
            public record CancelError(String m) implements Cause { public String message() { return m; } }
            public record AuditError(String m) implements Cause { public String message() { return m; } }
        }
        """;

    @Test
    void mapErrorTypes_isIndependentOfInputOrder() {
        var observed = new ArrayList<List<String>>();
        var processor = new AbstractProcessor() {
            @Override
            public Set<String> getSupportedAnnotationTypes() {
                return Set.of("*");
            }

            @Override
            public SourceVersion getSupportedSourceVersion() {
                return SourceVersion.latestSupported();
            }

            @Override
            public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
                if (!roundEnv.processingOver() && observed.isEmpty()) {
                    observeAllPermutations();
                }
                return false;
            }

            private void observeAllPermutations() {
                var elements = processingEnv.getElementUtils();
                var names = List.of("Base", "Mid", "Leaf", "BuyError", "CancelError", "AuditError");
                var types = names.stream()
                                 .map(n -> elements.getTypeElement("sample.Errors." + n))
                                 .toList();
                var discovery = new ErrorTypeDiscovery(processingEnv);

                permute(types, new ArrayList<>(), observed, discovery);
            }
        };

        Compiler.javac()
                .withProcessors(processor)
                .compile(JavaFileObjects.forSourceString("sample.Errors", SOURCE));

        assertThat(observed).hasSize(720);
        assertThat(observed.stream().distinct().toList()).hasSize(1);

        var order = observed.getFirst();

        assertThat(order.indexOf("Mid")).isLessThan(order.indexOf("Base"));
        assertThat(order.indexOf("Leaf")).isLessThan(order.indexOf("Base"));
    }

    private static void permute(List<TypeElement> rest,
                                List<TypeElement> chosen,
                                List<List<String>> out,
                                ErrorTypeDiscovery discovery) {
        if (rest.isEmpty()) {
            var mapped = discovery.mapErrorTypes(chosen, ErrorPatternConfig.EMPTY).unwrap();

            out.add(mapped.stream()
                          .map(m -> m.errorType().getSimpleName().toString())
                          .toList());
            return;
        }

        for (var i = 0; i < rest.size(); i++) {
            var next = new ArrayList<>(rest);
            var picked = next.remove(i);
            var path = new ArrayList<>(chosen);

            path.add(picked);
            permute(next, path, out, discovery);
        }
    }
}
