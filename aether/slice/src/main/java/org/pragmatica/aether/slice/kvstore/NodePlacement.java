// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.pragmatica.lang.Option;
import org.pragmatica.serialization.Codec;


/// Where a node was placed: the provider source, the zone the provider reported (when it did) and the provider's own
/// instance id. The part of a [AetherValue.NodeRecordValue] that `AetherValue.NodePlacementValue` carries today; Wave 2
/// folds that key into the record.
@Codec
public record NodePlacement(String sourceName, Option<String> observedZone, String providerInstanceId) {
    public static NodePlacement nodePlacement(String sourceName,
                                              Option<String> observedZone,
                                              String providerInstanceId) {
        return new NodePlacement(sourceName, observedZone, providerInstanceId);
    }
}
