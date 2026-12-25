// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import javax.lang.model.type.TypeMirror;

import org.pragmatica.jbct.slice.model.ResourceQualifierModel;


record PlainInterfaceFactoryParam(String varName, TypeMirror declaredType, ResourceQualifierModel qualifier) {
    /// Returns the fully qualified resource type name for use in generated source code.
    String qualifiedResourceTypeName() {
        return qualifier.resourceType()
                        .toString();
    }
}
