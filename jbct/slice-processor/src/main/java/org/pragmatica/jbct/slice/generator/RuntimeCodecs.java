// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.serialization.FrameworkCodecs;


/// The types the slice runtime already has a codec for, read from [FrameworkCodecs], the registry every slice codec is
/// layered over. The codec sweep generates an entry for a type iff the runtime registers none for it (C-4029-5b). The
/// processor keeps no list of its own, so a codec added to or removed from `FrameworkCodecs` moves the sweep with it.
///
/// Names are canonical (`org.pragmatica.lang.Option.Some`, `byte[]`), the form the sweep names a type in (its element's
/// name, erased), never the binary one (`Option$Some`, `[B`).
final class RuntimeCodecs {
    private static final Set<String> REGISTERED = FrameworkCodecs.frameworkCodecs()
                                                                 .registeredTypes()
                                                                 .keySet()
                                                                 .stream()
                                                                 .map(Class::getCanonicalName)
                                                                 .collect(Collectors.toUnmodifiableSet());

    private RuntimeCodecs() {}

    static Set<String> registered() {
        return REGISTERED;
    }

    static boolean isRegistered(TypeRef type) {
        return REGISTERED.stream().anyMatch(type::isSameAs);
    }
}
