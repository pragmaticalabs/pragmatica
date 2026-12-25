// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.pg.codegen.processor;

import org.pragmatica.lang.Option;


/// One column written by a parameter or a record component. A plain value has one slot, named after itself; a composite
/// value object has one slot per part (see `CompositeMapping`). The column is the snake case of `name`.
///
/// @param name      the placeholder name, e.g. `priceAmount`
/// @param typeName  the type of `valueExpr`
/// @param valueExpr reads the slot's value, e.g. `Money.valueMapping().lower().apply(entry.price()).amount()`
/// @param repr      how a composite's part crosses the column boundary, empty when it is a plain column type; always empty
///                  for a plain value, whose handling also depends on its marker and its column
record ColumnSlot(String name, String typeName, String valueExpr, Option<ColumnRepr> repr) {
    static ColumnSlot columnSlot(String name, String typeName, String valueExpr, Option<ColumnRepr> repr) {
        return new ColumnSlot(name, typeName, valueExpr, repr);
    }

    static ColumnSlot plain(String name, String typeName, String valueExpr) {
        return columnSlot(name, typeName, valueExpr, Option.empty());
    }

    FactoryGenerator.MethodParam toParam(String bindName) {
        return new FactoryGenerator.MethodParam(bindName, typeName, valueExpr);
    }
}
