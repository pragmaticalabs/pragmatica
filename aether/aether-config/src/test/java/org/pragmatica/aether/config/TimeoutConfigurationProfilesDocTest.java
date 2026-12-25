// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// #4685: every TOML block under `Configuration Profiles` of the timeout page is a config an operator can copy, so each
/// is loaded through the real loader, validator included.
class TimeoutConfigurationProfilesDocTest {
    private static final Path PAGE = Path.of("..", "docs", "reference", "timeout-configuration.md");
    private static final Pattern TOML_FENCE = Pattern.compile("```toml\\n(.*?)```", Pattern.DOTALL);

    /// Red when: a documented profile is refused at load, or the page no longer holds three profile blocks.
    @Test
    void configurationProfiles_load() throws IOException {
        assertThat(profiles().stream().map(TimeoutConfigurationProfilesDocTest::load).toList()).containsExactly("loaded",
                                                                                                                "loaded",
                                                                                                                "loaded");
    }

    /// The TOML blocks between the `Configuration Profiles` heading and the next section of the same level.
    private static List<String> profiles() throws IOException {
        var page = Files.readString(PAGE);
        var start = page.indexOf("\n## Configuration Profiles\n");

        assertThat(start).as("the page has a Configuration Profiles section").isNotNegative();
        var section = page.substring(start, page.indexOf("\n## ", start + 1));

        return TOML_FENCE.matcher(section)
                         .results()
                         .map(match -> match.group(1))
                         .toList();
    }

    /// The refusal message, or `loaded` when the document loads.
    private static String load(String document) {
        return ConfigLoader.loadFromString(document).fold(Cause::message, _ -> "loaded");
    }
}
