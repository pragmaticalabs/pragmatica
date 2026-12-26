// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.List;

import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Promise;


/// A resource that is open now, as [SpiResourceProvider#provisionedResources] lists it. A pool that several slices share is
/// one resource with several holders.
///
/// `id` is a fresh identity for each provisioning: a resource that is released and provisioned again has another one.
/// `check` asks the factory that built the resource ([ResourceFactory#health]); its promise never fails.
public record ProvisionedResource(Object id,
                                  String type,
                                  List<ResourceHolder> holders,
                                  Fn0<Promise<ResourceHealth>> check) {
    public ProvisionedResource {
        holders = List.copyOf(holders);
    }

    public static ProvisionedResource provisionedResource(Object id,
                                                          String type,
                                                          List<ResourceHolder> holders,
                                                          Fn0<Promise<ResourceHealth>> check) {
        return new ProvisionedResource(id, type, holders, check);
    }

    /// One holder that requires the resource is enough.
    public boolean required() {
        return holders.stream()
                      .anyMatch(ResourceHolder::required);
    }
}
