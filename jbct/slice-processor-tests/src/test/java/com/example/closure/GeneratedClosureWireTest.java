// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.closure;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import org.pragmatica.aether.slice.JsonCodecSettings;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4004: the generated codec covers every type a signature reaches, not only the types it names.
class GeneratedClosureWireTest {
    private static SliceCodec codec;

    @BeforeAll
    static void buildTheGeneratedSliceCodec() {
        var slice = CanvasSliceFactory.canvasSliceSlice(SliceCreationContext.sliceCreationContext(unused(SliceInvokerFacade.class),
                                                                                                  providingDefaultJsonSettings()))
                                      .await()
                                      .unwrap();

        codec = slice.codec(FrameworkCodecs.frameworkCodecs());
    }

    @Test
    void roundTrip_typesReachedOnlyThroughComponents_succeeds() {
        var canvas = Canvas.canvas(Option.some(Shade.DARK),
                                   List.of(Leaf.leaf("a"), Leaf.leaf("b")),
                                   Map.of("c",
                                          new Figure.Circle(Shade.LIGHT),
                                          "s",
                                          new Figure.Square(Depth.depth(3))),
                                   Option.some(Tree.tree("root",
                                                         List.of(Tree.tree("child", List.of())))));

        assertThat((Canvas) codec.decode(codec.encode(canvas))).isEqualTo(canvas);
    }

    // The factory provisions the implicit JSON settings for the route body; anything else is a test error.
    private static ResourceProviderFacade providingDefaultJsonSettings() {
        return (ResourceProviderFacade) Proxy.newProxyInstance(ResourceProviderFacade.class.getClassLoader(),
                                                               new Class[]{ResourceProviderFacade.class},
                                                               (_, method, args) -> {
                                                                   if (method.getName()
                                                                             .equals("provide")
                                                                       && args[0] == JsonCodecSettings.class
                                                                       && "json".equals(args[1])) {
                                                                       return Promise.success(JsonCodecSettings.defaults());
                                                                   }

                                                                   throw new UnsupportedOperationException(method.getName());
                                                               });
    }

    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(),
                                                new Class[]{type},
                                                (_, method, _) -> {
                                                    throw new UnsupportedOperationException(type.getSimpleName()
                                                                                           + "." + method.getName());
                                                }));
    }
}
