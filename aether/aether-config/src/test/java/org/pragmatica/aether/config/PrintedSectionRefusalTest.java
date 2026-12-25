// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// A refused node configuration names the sections it refuses by their printed form.
class PrintedSectionRefusalTest {
    private static final String SEGMENT = "planted-segment";

    @Test
    void unknownFieldUnderASecretSection_isRefusedWithTheSegmentMasked() {
        var refusal = refusal("[app-http.api-keys." + SEGMENT + "]\nnme = \"a\"\n");

        assertThat(refusal).contains("nme").contains("api-keys.<redacted>").doesNotContain(SEGMENT);
    }

    private static String refusal(String toml) {
        return ConfigLoader.loadFromString(toml)
                           .fold(Cause::message, _ -> "admitted");
    }
}
