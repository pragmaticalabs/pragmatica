// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.Set;


/// The section names of a blueprint, listed once: `BlueprintParser` warns about any other name, and
/// `jbct:generate-blueprint` refuses any other name in an additions file. `""` is the root of the document.
///
/// Here rather than in either user: the plugin is built before the module of the parser, and both depend on this one.
public interface BlueprintSections {
    Set<String> SECTIONS = Set.of("",
                                  "slices",
                                  "security",
                                  "security.overrides",
                                  "resources",
                                  "config",
                                  "deployment",
                                  "deployment.canary");

    Set<String> TABLE_ARRAYS = Set.of("slices", "deployment.canary.stages");
}
