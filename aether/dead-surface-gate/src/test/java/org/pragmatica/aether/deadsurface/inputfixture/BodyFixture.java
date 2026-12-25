// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.deadsurface.inputfixture;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import org.pragmatica.http.routing.RequestContext;
import org.pragmatica.lang.type.TypeToken;


/// Self-test input of the #4545 check: the binding shapes the management routes use, and fields named for what the
/// check must say about them.
public class BodyFixture implements Consumer<RequestContext> {
    private static final TypeToken<ByConstant> BY_CONSTANT = TypeToken.typeToken(ByConstant.class);

    record ByClass(String used, String unused, List<Nested> nested) {}

    record Nested(int inner) {}

    record ByConstant(String byReference, String checkedOnlyByConstructor) {
        ByConstant {
            checkedOnlyByConstructor.length();
        }
    }

    record Listed(String listedUnused) {}

    @Override
    public void accept(RequestContext context) {
        context.fromJson(TypeToken.typeToken(ByClass.class)).onSuccess(this::use);
        context.jsonBody(BY_CONSTANT).onSuccess(body -> use(body, ByConstant::byReference));
        context.fromJson(new TypeToken<List<Listed>>() {}).onSuccess(System.out::println);
    }

    private void use(ByClass body) {
        System.out.println(body.used() + body.nested().size() + body);
    }

    private void use(ByConstant body, Function<ByConstant, String> accessor) {
        System.out.println(accessor.apply(body));
    }
}
