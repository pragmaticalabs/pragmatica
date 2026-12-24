// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import org.pragmatica.lang.Option;


/// `jarSha256` is the hash the operator expects for the JAR at `jarUrl`; the node refuses a JAR that differs.
public record RuntimeProfile(RuntimeType type,
                             Option<String> image,
                             Option<String> jvmArgs,
                             Option<String> jarUrl,
                             Option<String> jarSha256) {
    public static RuntimeProfile runtimeProfile(RuntimeType type, Option<String> image, Option<String> jvmArgs) {
        return new RuntimeProfile(type, image, jvmArgs, Option.empty(), Option.empty());
    }

    public static RuntimeProfile runtimeProfile(RuntimeType type,
                                                Option<String> image,
                                                Option<String> jvmArgs,
                                                Option<String> jarUrl) {
        return new RuntimeProfile(type, image, jvmArgs, jarUrl, Option.empty());
    }

    public static RuntimeProfile runtimeProfile(RuntimeType type,
                                                Option<String> image,
                                                Option<String> jvmArgs,
                                                Option<String> jarUrl,
                                                Option<String> jarSha256) {
        return new RuntimeProfile(type, image, jvmArgs, jarUrl, jarSha256);
    }

    /// Mirrors the renderer's launch choice: container runtimes (and an absent profile, handled by the caller)
    /// launch `image`, everything else launches `jarUrl`.
    public boolean isContainer() {
        return type == RuntimeType.CONTAINER || type == RuntimeType.DOCKER || type == RuntimeType.MANAGED_CONTAINER;
    }
}
