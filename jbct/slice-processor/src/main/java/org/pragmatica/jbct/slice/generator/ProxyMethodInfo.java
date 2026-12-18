// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.jbct.slice.generator;

import java.util.List;

import org.pragmatica.jbct.slice.generator.source.TypeRef;
import org.pragmatica.jbct.slice.model.MethodModel;


/// `requestRecordName` names the factory-level record a multi-parameter payload is encoded as; `receiverRecordName`
/// is the fully-qualified name of the record the callee's factory decodes it as, whose tag that record's codec
/// writes.
record ProxyMethodInfo(String name,
                       TypeRef responseType,
                       List<ProxyParamInfo> params,
                       String requestRecordName,
                       String receiverRecordName) {
    /// #2157: the callee takes a `SecurityContext`, so the call carries its caller's identity beside the payload.
    boolean takesCaller() {
        return takesCaller(params);
    }

    static boolean takesCaller(List<ProxyParamInfo> params) {
        return params.stream()
                     .anyMatch(p -> p.type()
                                     .isSameAs(MethodModel.SECURITY_CONTEXT_TYPE));
    }

    /// The parameters encoded as the payload: all but the security ones of a [#takesCaller] call.
    List<ProxyParamInfo> wireParams() {
        return takesCaller()
               ? params.stream()
                       .filter(p -> !isSecurityType(p.type()))
                       .toList()
               : params;
    }

    /// The payload is a record: two or more parameters remain on the wire.
    boolean hasPayloadRecord() {
        return wireParams().size() > 1;
    }

    private static boolean isSecurityType(TypeRef type) {
        return type.isSameAs(MethodModel.SECURITY_CONTEXT_TYPE) || type.isSameAs(MethodModel.PRINCIPAL_TYPE);
    }

    boolean hasNoParams() {
        return params.isEmpty();
    }

    boolean hasSingleParam() {
        return params.size() == 1;
    }

    boolean hasMultipleParams() {
        return params.size() > 1;
    }

    TypeRef effectiveRequestType() {
        if (hasNoParams()) {
            return TypeRef.of("org.pragmatica.lang.Unit");
        }

        if (hasSingleParam()) {
            return params.getFirst()
                         .type();
        }
        // For multi-param, the request record is not used for proxy — the dep interface defines
        // the method, so we use the dep's generated record name which is resolved by the caller
        throw new IllegalStateException("effectiveRequestType called on multi-param proxy method");
    }
}
