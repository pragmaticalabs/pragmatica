// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.testkit.failedload;

import org.pragmatica.lang.io.AsyncCloseable;


/// A resource type the slice itself defines, so only the slice's own provider can open and close it. Packaged into the
/// throw-away slice jar.
public interface OwnResource extends AsyncCloseable {
}
