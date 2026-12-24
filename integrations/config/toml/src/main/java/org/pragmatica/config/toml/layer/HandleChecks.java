// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.pragmatica.lang.Result.success;


/// The refusals shared by [LayerDocument] and [LayerView]: a handle must come from this layer, be of
/// the right kind, and be read from the scope it was registered in.
sealed interface HandleChecks {
    record unused() implements HandleChecks {}

    static Result<Unit> sameLayer(String documentLayer, String handleLayer, String handleName) {
        return documentLayer.equals(handleLayer)
               ? success(Unit.unit())
               : LayerError.foreignKey(handleLayer, handleName, documentLayer).result();
    }

    static Result<Unit> sameScope(String handleScope, String handleName, String viewScope) {
        return handleScope.equals(viewScope)
               ? success(Unit.unit())
               : LayerError.wrongScope(handleScope, handleName, viewScope).result();
    }

    static Result<Unit> kind(TableKey table, TableKey.Kind expected) {
        return table.kind() == expected
               ? success(Unit.unit())
               : LayerError.wrongKind(table.scope(),
                                      expected.name(),
                                      table.kind().name())
                           .result();
    }

    static Result<Unit> fixedSection(ConfigLayer layer, String scope) {
        return layer.isFixedSection(scope)
               ? success(Unit.unit())
               : LayerError.wrongKind(scope, "SECTION", "section pattern, table array or inline table").result();
    }

    static Result<Unit> nameCount(String pattern, int given) {
        var expected = SectionPattern.wildcards(pattern);

        return expected == given
               ? success(Unit.unit())
               : LayerError.wrongNames(pattern, expected, given).result();
    }
}
