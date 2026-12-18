// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.

package org.pragmatica.jbct.slice;

import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedOptions;
import javax.annotation.processing.SupportedSourceVersion;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.TypeElement;
import java.util.Set;

/// [SliceProcessor] for tests: identical behaviour, plus the golden capture of [GoldenCapture] when a
/// capture session is installed on the thread that runs javac. The supported-* annotations are not
/// inherited, so they are repeated here.
@SupportedAnnotationTypes("org.pragmatica.aether.slice.annotation.Slice")
@SupportedOptions({"slice.groupId", "slice.artifactId", "slice.version", "slice.target", "jbct.routes.errors.strict", "jbct.routes.coverage.strict"})
@SupportedSourceVersion(SourceVersion.RELEASE_25)
public class CapturingSliceProcessor extends SliceProcessor {
    private GoldenCapture.Run run;

    @Override
    public synchronized void init(ProcessingEnvironment environment) {
        var session = GoldenCapture.active();

        if (session.isEmpty()) {
            super.init(environment);
            return;
        }

        var options = session.get().effectiveOptions(environment.getOptions());

        run = session.get().begin(options);
        super.init(GoldenCapture.wrap(environment, run, options));
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment roundEnv) {
        var claimed = super.process(annotations, roundEnv);

        if (run != null && roundEnv.processingOver()) {
            run.finish();
        }
        return claimed;
    }
}
