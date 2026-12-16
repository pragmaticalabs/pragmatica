// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator.source;

/// TRANSITIONAL rendering bridge (#3931): the one place an unconverted emitter obtains the qualified name of a
/// [TypeRef] as text, so [TypeRef] itself stays free of any text accessor ([TypeRefApiTest]).
///
/// It exists for `CodecOverrideGenerator`, which keys its codec plan on qualified-name strings (package prefix tests,
/// the seen-set, `Elements#getTypeElement`, the binary body emitter's type-name kinds) and has not been converted.
/// The bridge is public only because that emitter lives in the parent package; delete it together with the last
/// emitter that calls it.
public final class TransitionalTypeText {
    private TransitionalTypeText() {}

    /// The qualified name of `type` exactly as it was given to [TypeRef], generic arguments included.
    public static String qualifiedName(TypeRef type) {
        return type.renderQualified();
    }
}
