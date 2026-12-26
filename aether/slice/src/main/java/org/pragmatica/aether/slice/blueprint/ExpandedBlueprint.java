// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.blueprint;

import java.util.List;

import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// `schemaRequired` is `[deployment] schema_required` of blueprint.toml, resolved once at publish (absent: `true`).
/// It is the one value both readers of the stored record use; `resourcesConfig` is never consulted for it (#4397).
@Codec
public record ExpandedBlueprint(BlueprintId id,
                                List<ResolvedSlice> loadOrder,
                                Option<String> resourcesConfig,
                                SecurityOverrides securityOverrides,
                                boolean schemaRequired) {
    /// Gives the length of the resources document, not its text; the component keeps it.
    @Override
    public String toString() {
        return "ExpandedBlueprint[id=" + id
             + ", loadOrder=" + loadOrder
             + ", resourcesConfig=" + resourcesConfig.map(text -> text.length() + " characters")
             + ", securityOverrides=" + securityOverrides
             + ", schemaRequired=" + schemaRequired
             + "]";
    }

    public static ExpandedBlueprint expandedBlueprint(BlueprintId id, List<ResolvedSlice> loadOrder) {
        return expandedBlueprint(id, loadOrder, Option.none());
    }

    public static ExpandedBlueprint expandedBlueprint(BlueprintId id,
                                                      List<ResolvedSlice> loadOrder,
                                                      Option<String> resourcesConfig) {
        return expandedBlueprint(id, loadOrder, resourcesConfig, SecurityOverrides.EMPTY);
    }

    public static ExpandedBlueprint expandedBlueprint(BlueprintId id,
                                                      List<ResolvedSlice> loadOrder,
                                                      Option<String> resourcesConfig,
                                                      SecurityOverrides securityOverrides) {
        return expandedBlueprint(id, loadOrder, resourcesConfig, securityOverrides, true);
    }

    public static ExpandedBlueprint expandedBlueprint(BlueprintId id,
                                                      List<ResolvedSlice> loadOrder,
                                                      Option<String> resourcesConfig,
                                                      SecurityOverrides securityOverrides,
                                                      boolean schemaRequired) {
        return new ExpandedBlueprint(id, List.copyOf(loadOrder), resourcesConfig, securityOverrides, schemaRequired);
    }

    /// This blueprint with the artifact's resources.toml text attached; every other value is kept.
    public ExpandedBlueprint withResourcesConfig(Option<String> resourcesConfig) {
        return new ExpandedBlueprint(id, loadOrder, resourcesConfig, securityOverrides, schemaRequired);
    }
}
