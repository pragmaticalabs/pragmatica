// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.jbct.slice;

import javax.annotation.processing.Filer;
import javax.annotation.processing.Messager;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileObject;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/// Test-only capture of every Java source the slice processor writes (#3931 golden pin).
///
/// A [Session] is installed on the calling thread by [FactoryGoldenTest]; while none is installed,
/// [CapturingSliceProcessor] behaves exactly like [SliceProcessor]. While one is installed, each
/// processor `init` gets a wrapped [ProcessingEnvironment] whose Filer tees the text of every
/// `createSourceFile` into the session, whose Messager notes ERROR diagnostics (a compilation that
/// reported one is dropped: a case that fails by design has no golden), and, for a terra session,
/// whose options default to the terra target.
final class GoldenCapture {
    private static final ThreadLocal<Session> ACTIVE = new ThreadLocal<>();

    private GoldenCapture() {}

    static Optional<Session> active() {
        return Optional.ofNullable(ACTIVE.get());
    }

    static Session install(boolean terraDefaults) {
        var session = new Session(terraDefaults);

        ACTIVE.set(session);
        return session;
    }

    static void uninstall() {
        ACTIVE.remove();
    }

    /// What one test run collected: `<case>/<qualified.Name>.java` to the generated text.
    static final class Session {
        private final boolean terraDefaults;
        private final Map<String, String> files = new TreeMap<>();
        private final List<String> conflicts = new ArrayList<>();
        private final Map<String, Integer> ordinals = new HashMap<>();
        private String currentCase = "unassigned";
        private int committed;

        Session(boolean terraDefaults) {
            this.terraDefaults = terraDefaults;
        }

        void startCase(String name) {
            currentCase = name;
        }

        Map<String, String> files() {
            return files;
        }

        List<String> conflicts() {
            return conflicts;
        }

        int committed() {
            return committed;
        }

        Map<String, String> effectiveOptions(Map<String, String> declared) {
            var options = new LinkedHashMap<>(declared);

            if (terraDefaults) {
                options.putIfAbsent("slice.target", "terra");
                options.putIfAbsent("slice.groupId", "test");
                options.putIfAbsent("slice.artifactId", "app");
                options.putIfAbsent("slice.version", "1");
            }
            return options;
        }

        Run begin(Map<String, String> effectiveOptions) {
            var target = effectiveOptions.getOrDefault("slice.target", "aether");
            var key = currentCase + "." + target;
            var ordinal = ordinals.merge(key, 1, Integer::sum);

            return new Run(this, currentCase + "-" + ordinal + "." + target);
        }

        void commit(String caseId, Map<String, String> generated) {
            committed++;
            generated.forEach((name, text) -> record(caseId + "/" + name, text));
        }

        private void record(String path, String text) {
            var previous = files.putIfAbsent(path, text);

            if (previous != null && !previous.equals(text)) {
                conflicts.add(path);
            }
        }
    }

    /// One javac run of the processor: the sources it wrote and whether it reported an error.
    static final class Run {
        private final Session session;
        private final String caseId;
        private final Map<String, String> generated = new TreeMap<>();
        private boolean errored;

        Run(Session session, String caseId) {
            this.session = session;
            this.caseId = caseId;
        }

        void markErrored() {
            errored = true;
        }

        void finish() {
            if (!errored && !generated.isEmpty()) {
                session.commit(caseId, generated);
            }
        }

        private void put(String name, String text) {
            generated.put(name, text);
        }
    }

    static ProcessingEnvironment wrap(ProcessingEnvironment delegate, Run run, Map<String, String> options) {
        return new Wrapped(delegate, new TeeFiler(delegate.getFiler(), run), new WatchingMessager(delegate.getMessager(), run), options);
    }

    private record Wrapped(ProcessingEnvironment delegate, Filer filer, Messager messager, Map<String, String> options)
    implements ProcessingEnvironment {
        @Override public Map<String, String> getOptions() { return options; }
        @Override public Messager getMessager() { return messager; }
        @Override public Filer getFiler() { return filer; }
        @Override public Elements getElementUtils() { return delegate.getElementUtils(); }
        @Override public Types getTypeUtils() { return delegate.getTypeUtils(); }
        @Override public SourceVersion getSourceVersion() { return delegate.getSourceVersion(); }
        @Override public Locale getLocale() { return delegate.getLocale(); }
        @Override public boolean isPreviewEnabled() { return delegate.isPreviewEnabled(); }
    }

    private record WatchingMessager(Messager delegate, Run run) implements Messager {
        @Override
        public void printMessage(Diagnostic.Kind kind, CharSequence message) {
            note(kind);
            delegate.printMessage(kind, message);
        }

        @Override
        public void printMessage(Diagnostic.Kind kind, CharSequence message, Element element) {
            note(kind);
            delegate.printMessage(kind, message, element);
        }

        @Override
        public void printMessage(Diagnostic.Kind kind, CharSequence message, Element element, AnnotationMirror mirror) {
            note(kind);
            delegate.printMessage(kind, message, element, mirror);
        }

        @Override
        public void printMessage(Diagnostic.Kind kind,
                                 CharSequence message,
                                 Element element,
                                 AnnotationMirror mirror,
                                 AnnotationValue value) {
            note(kind);
            delegate.printMessage(kind, message, element, mirror, value);
        }

        private void note(Diagnostic.Kind kind) {
            if (kind == Diagnostic.Kind.ERROR) {
                run.markErrored();
            }
        }
    }

    private record TeeFiler(Filer delegate, Run run) implements Filer {
        @Override
        public JavaFileObject createSourceFile(CharSequence name, Element... originatingElements) throws IOException {
            return new TeeSource(delegate.createSourceFile(name, originatingElements), run, name + ".java");
        }

        @Override
        public JavaFileObject createClassFile(CharSequence name, Element... originatingElements) throws IOException {
            return delegate.createClassFile(name, originatingElements);
        }

        @Override
        public FileObject createResource(JavaFileManager.Location location,
                                         CharSequence moduleAndPkg,
                                         CharSequence relativeName,
                                         Element... originatingElements) throws IOException {
            return delegate.createResource(location, moduleAndPkg, relativeName, originatingElements);
        }

        @Override
        public FileObject getResource(JavaFileManager.Location location, CharSequence moduleAndPkg, CharSequence relativeName)
        throws IOException {
            return delegate.getResource(location, moduleAndPkg, relativeName);
        }
    }

    private static final class TeeSource extends ForwardingJavaFileObject<JavaFileObject> {
        private final Run run;
        private final String name;

        TeeSource(JavaFileObject delegate, Run run, String name) {
            super(delegate);
            this.run = run;
            this.name = name;
        }

        @Override
        public Writer openWriter() throws IOException {
            var target = super.openWriter();
            var copy = new StringWriter();

            return new Writer() {
                @Override
                public void write(char[] buffer, int offset, int length) throws IOException {
                    target.write(buffer, offset, length);
                    copy.write(buffer, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    target.flush();
                }

                @Override
                public void close() throws IOException {
                    target.close();
                    run.put(name, copy.toString());
                }
            };
        }

        @Override
        public OutputStream openOutputStream() throws IOException {
            var target = super.openOutputStream();
            var copy = new ByteArrayOutputStream();

            return new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    target.write(value);
                    copy.write(value);
                }

                @Override
                public void write(byte[] buffer, int offset, int length) throws IOException {
                    target.write(buffer, offset, length);
                    copy.write(buffer, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    target.flush();
                }

                @Override
                public void close() throws IOException {
                    target.close();
                    run.put(name, copy.toString(StandardCharsets.UTF_8));
                }
            };
        }
    }
}
