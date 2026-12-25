// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml;

import java.util.regex.Pattern;


/// The printed form of a configuration key: the text logs, refusals and events show. The segment that follows
/// `api-keys` (or another spelling of it: `api_keys`, `api-key`, `apikeys`) is itself a secret and is printed as `<redacted>`; every other key is printed as it is written.
///
/// The printed form is never a lookup key: storing, replicating and reading use the key itself.
public sealed interface PrintedKey {
    record unused() implements PrintedKey {}

    String REDACTED = "<redacted>";

    /// Everything after the section name is taken, because the secret may itself hold dots, spaces or quotes; only a
    /// known field name at the very end is kept.
    Pattern SECRET_SEGMENT = Pattern.compile("(api[-_]?keys?[\"'\\s]*\\.).+?(\\.(?:name|roles|authorization_role))?\\z",
                                             Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /// A section, bare or as a printed `[section]` label, whose keys are the secret segments.
    Pattern SECRET_NAMES_SECTION = Pattern.compile("api[-_]?keys?[\"'\\s\\]]*\\z", Pattern.CASE_INSENSITIVE);

    /// The printed form of a key, a section name, or a text that ends with one.
    static String printedKey(String text) {
        return SECRET_SEGMENT.matcher(text).replaceFirst("$1" + REDACTED + "$2");
    }

    /// The printed form of a key named relative to its section.
    static String printedKey(String section, String key) {
        return holdsSecretNames(section)
               ? REDACTED
               : printedKey(key);
    }

    /// Whether the names of the keys of this section are secret segments.
    static boolean holdsSecretNames(String section) {
        return SECRET_NAMES_SECTION.matcher(section).find();
    }
}
