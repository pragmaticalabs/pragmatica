// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

/// One slice's use of a provisioned resource: the slice, the section it names the resource by, and what it asks for.
public record ResourceHolder(String slice, String section, HealthRequirement requirement) {
    public static ResourceHolder resourceHolder(String slice, String section, HealthRequirement requirement) {
        return new ResourceHolder(slice, section, requirement);
    }

    public boolean required() {
        return requirement == HealthRequirement.REQUIRED;
    }
}
