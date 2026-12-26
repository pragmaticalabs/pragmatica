// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import org.pragmatica.config.toml.TomlParser;
import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #3922 -- a section removed as a whole that still has keys with a rule of their own
/// ([LayerBuilder#removedSectionExcept]): a key with its own rule is judged by it, any other key (or an
/// empty section) is refused as part of the removed whole.
class LayerRetiredSectionTest {
    private static final String NOTE = "worker nodes were folded into the node layer";
    private static final ConfigLayer LAYER = retired().build();

    private static LayerBuilder retired() {
        var builder = ConfigLayer.builder("node");

        builder.removedSectionExcept("worker", NOTE)
               .belongsIn("zone", "the AETHER_ZONE environment variable")
               .removed("heartbeat", "no node component reads it");

        return builder;
    }

    private static String refusal(ConfigLayer layer, String toml) {
        return TomlParser.parse(toml)
                         .flatMap(doc -> ConfigLayer.open(layer, doc))
                         .fold(Cause::message, _ -> "OPENED");
    }

    @Test
    void otherKey_isRefusedAsPartOfTheRemovedSection() {
        assertThat(refusal(LAYER, "[worker]\nenabled = true\n")).contains("[worker]: removed in rc6: " + NOTE);
    }

    @Test
    void keyWithItsOwnRule_isRefusedByThatRule_notAsRemovedWhole() {
        var message = refusal(LAYER, "[worker]\nzone = \"a\"\nheartbeat = 1\n");

        assertThat(message).contains("[worker] zone: belongs in the AETHER_ZONE environment variable")
                  .contains("[worker] heartbeat: removed in rc6: no node component reads it")
                  .doesNotContain("[worker]: removed in rc6");
    }

    @Test
    void ruledAndOtherKeys_areBothReported() {
        var message = refusal(LAYER, "[worker]\nzone = \"a\"\nenabled = true\n");

        assertThat(message).contains("[worker] zone: belongs in").contains("[worker]: removed in rc6: " + NOTE);
    }

    @Test
    void emptySection_isRefusedAsRemoved() {
        assertThat(refusal(LAYER, "[worker]\n")).contains("[worker]: removed in rc6: " + NOTE);
    }

    @Test
    void absentSection_opens() {
        assertThat(refusal(LAYER, "")).isEqualTo("OPENED");
    }

    @Test
    void liveRegistrationAfterwards_replacesTheRemovedRule() {
        var builder = ConfigLayer.builder("node");

        builder.removedSectionExcept("worker", NOTE);
        builder.section("worker").integer("port");
        assertThat(refusal(builder.build(), "[worker]\nport = 1\n")).isEqualTo("OPENED");
    }

    @Test
    void removedSectionAfterwards_replacesTheExceptions() {
        var builder = ConfigLayer.builder("node");

        builder.removedSectionExcept("worker", NOTE).belongsIn("zone", "env");
        builder.removedSection("worker", "gone");
        assertThat(refusal(builder.build(),
                           "[worker]\nzone = \"a\"\n")).contains("[worker]: removed in rc6: gone")
                  .doesNotContain("belongs in");
    }
}
