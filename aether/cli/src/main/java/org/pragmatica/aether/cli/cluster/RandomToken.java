// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Consumer;


/// A random URL-safe token: the source of every API key and cluster secret the CLI generates.
///
/// A token never begins with `-`, so that it can stand on a command line (#4734). A draw that does is replaced by a new
/// one, which leaves every other token as likely as before.
sealed interface RandomToken {
    int BYTES = 32;

    static String randomToken() {
        var random = new SecureRandom();

        return randomToken(random::nextBytes);
    }

    static String randomToken(Consumer<byte[]> source) {
        var bytes = new byte[BYTES];

        source.accept(bytes);
        var token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);

        return token.startsWith("-")
               ? randomToken(source)
               : token;
    }

    record unused() implements RandomToken {}
}
