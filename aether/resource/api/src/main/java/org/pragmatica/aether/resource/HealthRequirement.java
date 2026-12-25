// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource;

import java.util.Arrays;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.pragmatica.lang.Result.success;


/// What a slice asks for when one of its resources stops working: the key `health` in the resource's own section.
///
/// The key belongs to the provider, not to a config record, so it means the same for every resource type.
public enum HealthRequirement {
    /// A dead resource is reported. The default.
    WARN("warn"),
    /// A dead resource is reported, and the node says it is not ready until the resource works again.
    REQUIRED("required");
    /// The key in the resource's own section.
    public static final String KEY = "health";
    private final String value;
    HealthRequirement(String value) {
        this.value = value;
    }
    /// Reads the value found under [#KEY] in `section`: absent is [#WARN], anything but the two spellings is refused.
    static Result<HealthRequirement> healthRequirement(String section, Option<String> raw) {
        return raw.fold(() -> success(WARN), text -> parse(section, text));
    }
    /// The full name of the key for `section`.
    static String keyOf(String section) {
        return section + "." + KEY;
    }
    private static Result<HealthRequirement> parse(String section, String text) {
        return Option.from(Arrays.stream(values()).filter(requirement -> requirement.value.equals(text)).findFirst()).toResult(ResourceProvisioningError.InvalidHealthValue.invalidHealthValue(section,
                                                                                                                                                                                               text));
    }
}
