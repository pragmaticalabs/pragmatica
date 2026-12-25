// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package com.example.runtimecodecs;

import java.lang.reflect.Proxy;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import com.example.uuidslice.UuidSliceFactory;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.JsonCodecSettings;
import org.pragmatica.aether.slice.ResourceProviderFacade;
import org.pragmatica.aether.slice.Slice;
import org.pragmatica.aether.slice.SliceCreationContext;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.lang.Promise;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// #4120 over the REAL slice-processor (this module compiles its fixtures through `annotationProcessorPaths`, so a
/// green run also proves the processor reads `FrameworkCodecs` from its own path) and the real registry.
///
/// C-4029-5b: a type the runtime does not register gets a generated codec, so the platform enums round-trip.
/// C-4029-6: a concrete class that is neither a record nor an enum goes to the startup checklist, never an OPAQUE
/// entry. The load check resolves `ArrayList` through the `List` codec and refuses `File`, naming it. An OPAQUE entry
/// for either one would dispatch back to itself and overflow the stack at the first write.
///
/// `UuidSlice` lives in its own package (`com.example.uuidslice`): the processor allows one slice per package.
class GeneratedRuntimeCodecSkipTest {
    @Test
    void codec_platformEnums_roundTripThroughGeneratedEnumCodecs() {
        var codec = loaded(PlatformTypesSliceFactory.platformTypesSliceSlice(context()));

        assertThat((DayOfWeek) codec.decode(codec.encode(DayOfWeek.FRIDAY))).isEqualTo(DayOfWeek.FRIDAY);
        assertThat((ChronoUnit) codec.decode(codec.encode(ChronoUnit.DAYS))).isEqualTo(ChronoUnit.DAYS);
        assertThat((RoundingMode) codec.decode(codec.encode(RoundingMode.HALF_EVEN))).isEqualTo(RoundingMode.HALF_EVEN);
    }

    @Test
    void codec_arrayList_loadsAndRoundTripsThroughTheListCodec() {
        var codec = loaded(PlatformTypesSliceFactory.platformTypesSliceSlice(context()));
        var items = new ArrayList<>(List.of("a", "b"));

        List<String> decoded = codec.decode(codec.encode(items));

        assertThat(decoded).containsExactly("a", "b");
    }

    @Test
    void codec_classWithoutCodec_refusesTheLoadNamingTheType() {
        var slice = UuidSliceFactory.uuidSliceSlice(context())
                                    .await()
                                    .unwrap();

        assertThatThrownBy(() -> slice.codec(FrameworkCodecs.frameworkCodecs())).isInstanceOf(IllegalStateException.class)
                                                                                 .hasMessageContaining("java.io.File");
    }

    private static SliceCodec loaded(Promise<Slice> slice) {
        return slice.await()
                    .unwrap()
                    .codec(FrameworkCodecs.frameworkCodecs());
    }

    private static SliceCreationContext context() {
        return SliceCreationContext.sliceCreationContext(unused(SliceInvokerFacade.class), providingDefaultJsonSettings());
    }

    // The factory may provision the implicit JSON settings; anything else is a test error.
    private static ResourceProviderFacade providingDefaultJsonSettings() {
        return (ResourceProviderFacade) Proxy.newProxyInstance(ResourceProviderFacade.class.getClassLoader(),
                                                               new Class[]{ResourceProviderFacade.class},
                                                               (_, method, args) -> {
                                                                   if (method.getName().equals("provide")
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
                                                    throw new UnsupportedOperationException(type.getSimpleName() + "."
                                                                                            + method.getName());
                                                }));
    }
}
