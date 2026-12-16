// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.resource.db.jooq.async;

/// PLANTED to show NoR2dbcInPublicSurfaceTest red once (#3927); removed in the next commit.
public class LeakyConnectionFixture {
    public io.r2dbc.spi.Connection connection() {
        return null;
    }
}
