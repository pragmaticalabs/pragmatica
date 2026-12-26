// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli;

import org.pragmatica.lang.Verify;

import picocli.CommandLine.ITypeConverter;
import picocli.CommandLine.TypeConversionException;


/// #2745 — every option that picks the cluster to act on. A blank value, typically an empty shell variable, is not an
/// absent option: read as one it would act on the active cluster context and send that cluster's stored key. It is
/// refused while the arguments are parsed, so nothing is sent. The throw is picocli's converter contract.
public class NonBlankTarget implements ITypeConverter<String> {
    static final String REFUSAL = "a blank value names no cluster; give one or leave the option out (is a shell variable empty?)";

    @Override
    @SuppressWarnings("JBCT-EX-01")
    public String convert(String value) {
        if (Verify.Is.blank(value)) {
            throw new TypeConversionException(REFUSAL);
        }

        return value;
    }
}
