// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;


/// Annotation-processing state shared by the slice factory generators.
record GeneratorContext(ProcessingEnvironment processingEnv, Elements elements, Types types) {
    static GeneratorContext generatorContext(ProcessingEnvironment processingEnv, Elements elements, Types types) {
        return new GeneratorContext(processingEnv, elements, types);
    }

    boolean terraTarget() {
        return "terra".equals(processingEnv.getOptions().get("slice.target"));
    }
}
