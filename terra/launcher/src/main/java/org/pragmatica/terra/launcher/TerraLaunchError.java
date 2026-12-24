// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.terra.launcher;

import org.pragmatica.lang.Cause;


public record TerraLaunchError(String message) implements Cause {
    @Override
    public String clientMessage() {
        return "Terra launch configuration is invalid";
    }
}
